package cz.antonin.curiefinder

import android.annotation.SuppressLint
import android.app.Activity
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.util.Log
import android.view.Choreographer
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.graphics.Bitmap
import android.graphics.Canvas
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.hoho.android.usbserial.driver.UsbSerialProber
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var _permissionsReady = false
    private var _pageFinished = false

    // ---- PROVIZORNÍ LOG SEKÁNÍ / JANK (paměťový ring buffer, bez souboru, bez PC) ----
    private val jankLog = java.util.Collections.synchronizedList(ArrayList<String>())
    // Zápisy heat oblastí (saveROI/deleteROI) jedním vláknem v pořadí volání — dřív každý zápis
    // vlastní thread{}, takže pozdější zápis mohl doběhnout dřív a starší obsah ho přepsal
    private val roiIo = java.util.concurrent.Executors.newSingleThreadExecutor()
    // Jedna fronta pro všechny zápisy CSV (saveCSV, appendCSV, deleteCSV) — dávky logu se
    // zapisují v pořadí volání a mazání nepředběhne rozpracovaný zápis
    private val csvIo = java.util.concurrent.Executors.newSingleThreadExecutor()

    /** Počká na dokončení zápisů ve frontě CSV (max 10 s) — před čtením velikostí / obsahu. */
    private fun csvBarrier() {
        try { csvIo.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
    }
    private var jankMonitorRunning = false
    private var appStartElapsedMs = 0L
    private var lastFrameNanos = 0L

    companion object {
        const val TAG = "CurieFinder"
        const val ACTION_USB_PERMISSION = "cz.antonin.curiefinder.USB_PERMISSION"
        const val IMPORT_CSV_REQUEST = 42

        const val DIR_LOGS = "logs"
        const val DIR_LAYERS = "layers"
        const val DIR_HEAT = "heat"

        const val JANK_LOG_MAX_ENTRIES = 300
        const val JANK_THRESHOLD_MS = 200L
    }

    private fun addJankLogEntry(entry: String) {
        synchronized(jankLog) {
            jankLog.add(entry)
            while (jankLog.size > JANK_LOG_MAX_ENTRIES) {
                jankLog.removeAt(0)
            }
        }
        Log.d(TAG, "JANK: $entry")
    }

    private fun elapsedSinceStart(): String {
        val ms = SystemClock.elapsedRealtime() - appStartElapsedMs
        return String.format(java.util.Locale.US, "%.1fs", ms / 1000.0)
    }

    private fun startFrameMonitor() {
        if (jankMonitorRunning) return
        jankMonitorRunning = true
        lastFrameNanos = 0L
        val callback = object : Choreographer.FrameCallback {
            override fun doFrame(frameTimeNanos: Long) {
                if (lastFrameNanos != 0L) {
                    val deltaMs = (frameTimeNanos - lastFrameNanos) / 1_000_000L
                    if (deltaMs >= JANK_THRESHOLD_MS) {
                        addJankLogEntry("[+${elapsedSinceStart()}] JANK kotlin/frame: ${deltaMs}ms")
                    }
                }
                lastFrameNanos = frameTimeNanos
                if (jankMonitorRunning) {
                    Choreographer.getInstance().postFrameCallback(this)
                }
            }
        }
        Choreographer.getInstance().postFrameCallback(callback)
    }

    private fun stopFrameMonitor() {
        jankMonitorRunning = false
    }

    /** Bezpečný JS řetězcový literál (uvozovky, apostrofy, zpětná lomítka, konce řádků). */
    private fun jsStr(s: String): String = org.json.JSONObject.quote(s)

    private val serviceReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                CurieService.BROADCAST_DATA -> {
                    val line = intent.getStringExtra(CurieService.EXTRA_DATA) ?: return
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieData(${jsStr(line)})", null)
                    }
                }
                CurieService.BROADCAST_CONNECTED -> {
                    val typ  = intent.getStringExtra(CurieService.EXTRA_TYPE) ?: "BT"
                    val dname = (intent.getStringExtra(CurieService.EXTRA_DEVICE_NAME) ?: "")
                        .replace("\n", " ")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieConnected(${jsStr(typ)},${jsStr(dname)})", null)
                    }
                }
                CurieService.BROADCAST_ERROR -> {
                    val msg = intent.getStringExtra(CurieService.EXTRA_MSG) ?: ""
                    runOnUiThread {
                        when {
                            msg.startsWith("BT_SELECT:") -> {
                                val devices = msg.removePrefix("BT_SELECT:")
                                webView.evaluateJavascript("window.onBtDeviceSelect(${jsStr(devices)})", null)
                            }
                            msg.startsWith("BT_NOTFOUND:") -> {
                                val name = msg.removePrefix("BT_NOTFOUND:")
                                webView.evaluateJavascript("window.onBtDeviceSelect('')", null)
                                webView.evaluateJavascript("window.onCurieError(${jsStr("Zařízení $name nebylo nalezeno mezi spárovanými")})", null)
                            }
                            else -> webView.evaluateJavascript("window.onCurieError(${jsStr(msg)})", null)
                        }
                    }
                }
                CurieService.BROADCAST_GPS -> {
                    val lat = intent.getDoubleExtra(CurieService.EXTRA_LAT, 0.0)
                    val lon = intent.getDoubleExtra(CurieService.EXTRA_LON, 0.0)
                    val acc = intent.getDoubleExtra(CurieService.EXTRA_ACC, 0.0)
                    val alt = intent.getDoubleExtra(CurieService.EXTRA_ALT, 0.0)
                    val bearing = intent.getDoubleExtra(CurieService.EXTRA_BEARING, -1.0)
                    val hasBearing = intent.getBooleanExtra(CurieService.EXTRA_HAS_BEARING, false)
                    val bearingVal = if (hasBearing) bearing else -1.0
                    val speed = intent.getDoubleExtra("speed", -1.0)
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieGPS($lat,$lon,$acc,$alt,$bearingVal,$speed)", null)
                    }
                }
                CurieService.BROADCAST_ROVER_FIX -> {
                    val lat = intent.getDoubleExtra(CurieService.EXTRA_LAT, 0.0)
                    val lon = intent.getDoubleExtra(CurieService.EXTRA_LON, 0.0)
                    val hacc = intent.getDoubleExtra("hacc", -1.0)
                    val q = intent.getIntExtra("q", 0)
                    val valid = intent.getBooleanExtra("valid", false)
                    val speed = intent.getDoubleExtra("speed", -1.0)
                    val course = intent.getDoubleExtra("course", -1.0)
                    val moving = intent.getIntExtra("moving", -1)
                    val tms = intent.getLongExtra("tms", 0L)
                    runOnUiThread {
                        webView.evaluateJavascript("window.onRoverGPS && window.onRoverGPS($lat,$lon,$hacc,$q,$valid,$speed,$course,$moving,$tms)", null)
                    }
                }
                CurieService.BROADCAST_ROVER_STATE -> {
                    val json = intent.getStringExtra(CurieService.EXTRA_JSON) ?: return
                    runOnUiThread {
                        webView.evaluateJavascript("window.onRoverState && window.onRoverState(${jsStr(json)})", null)
                    }
                }
                CurieService.BROADCAST_GPS_ERROR -> {
                    val msg = intent.getStringExtra(CurieService.EXTRA_MSG) ?: ""
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieGPSError(${jsStr(msg)})", null)
                    }
                }
                CurieService.BROADCAST_SAVE_LOG -> {
                    runOnUiThread {
                        webView.evaluateJavascript("if(window.autoSaveLog) window.autoSaveLog();", null)
                    }
                }
                CurieService.BROADCAST_WIZ_SCAN -> {
                    val name = intent.getStringExtra("wiz_name") ?: return
                    val addr = intent.getStringExtra("wiz_addr") ?: ""
                    val rssi = intent.getIntExtra("wiz_rssi", -99)
                    runOnUiThread {
                        webView.evaluateJavascript("if(window._wizOnBleScan) window._wizOnBleScan(${jsStr(name)},${jsStr(addr)},$rssi)", null)
                    }
                }
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    if (granted) {
                        sendToService(CurieService.ACTION_CONNECT_USB)
                    } else {
                        runOnUiThread {
                            webView.evaluateJavascript("window.onCurieError('USB povoleni zamitnuto')", null)
                        }
                    }
                }
            }
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        appStartElapsedMs = SystemClock.elapsedRealtime()
        addJankLogEntry("[+${elapsedSinceStart()}] START onCreate")
        startFrameMonitor()
        WindowCompat.setDecorFitsSystemWindows(window, false)

        webView = WebView(this)
        setContentView(webView)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                    android.view.View.SYSTEM_UI_FLAG_HIDE_NAVIGATION or
                            android.view.View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    )
        }

        getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("killed_by_swipe", false).apply()

        webView.settings.javaScriptEnabled = true
        webView.settings.domStorageEnabled = true
        webView.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
        webView.settings.cacheMode = android.webkit.WebSettings.LOAD_DEFAULT
        // Stránka se načítá z file:///android_asset/ — bez tohoto by JS fetch()
        // na externí https adresy (např. ČGS ArcGIS API) byl blokovaný jako
        // cross-origin z file:// původu.
        webView.settings.allowUniversalAccessFromFileURLs = true
        webView.settings.allowFileAccessFromFileURLs = true
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                _pageFinished = true  // KLÍČOVÉ: nastavit příznak!
                runOnUiThread {
                    val sbh = try {
                        val rid = resources.getIdentifier("status_bar_height", "dimen", "android")
                        if (rid > 0) resources.getDimensionPixelSize(rid) else 0
                    } catch (_: Exception) { 0 }
                    val sbhDp = (sbh / resources.displayMetrics.density).toInt()
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        view?.evaluateJavascript("document.documentElement.style.setProperty('--status-bar-height','${sbhDp}px'); console.log('sbh set: ${sbhDp}dp');", null)
                    }, 300)
                    Log.d(TAG, "Page finished, statusBarHeight=${sbhDp}dp px=${sbh}")
                    if (_permissionsReady) {
                        sendToService(CurieService.ACTION_CONNECT_BT)
                    }
                }
            }
        }
        webView.addJavascriptInterface(AndroidSerial(), "AndroidSerial")

        try {
            val root = getExternalFilesDir("CurieFinder") ?: filesDir
            java.io.File(root, DIR_LOGS).mkdirs()
            java.io.File(root, DIR_LAYERS).mkdirs()
            java.io.File(root, DIR_HEAT).mkdirs()
            Log.d(TAG, "Directories created: ${root.absolutePath}")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to create directories: ${e.message}")
        }

        webView.loadUrl("file:///android_asset/index.html")

        val filter = IntentFilter().apply {
            addAction(CurieService.BROADCAST_DATA)
            addAction(CurieService.BROADCAST_CONNECTED)
            addAction(CurieService.BROADCAST_ERROR)
            addAction(CurieService.BROADCAST_GPS)
            addAction(CurieService.BROADCAST_GPS_ERROR)
            addAction(CurieService.BROADCAST_ROVER_FIX)
            addAction(CurieService.BROADCAST_ROVER_STATE)
            addAction(CurieService.BROADCAST_SAVE_LOG)
            addAction(CurieService.BROADCAST_WIZ_SCAN)
            addAction(ACTION_USB_PERMISSION)
        }
        LocalBroadcastManager.getInstance(this).registerReceiver(serviceReceiver, filter)

        requestAllPermissions()
        // Zpracovat soubor otevřený z externí appky (WhatsApp, email...)
        handleIncomingIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIncomingIntent(intent)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let {
                it.hide(WindowInsets.Type.navigationBars())
                it.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }


    private fun latLonToTile(lat: Double, lon: Double, zoom: Int): Pair<Int, Int> {
        val x = Math.floor((lon + 180.0) / 360.0 * Math.pow(2.0, zoom.toDouble())).toInt()
        val latRad = Math.toRadians(lat)
        val y = Math.floor((1.0 - Math.log(Math.tan(latRad) + 1.0 / Math.cos(latRad)) / Math.PI) / 2.0 * Math.pow(2.0, zoom.toDouble())).toInt()
        return Pair(x, y)
    }

    private fun handleIncomingIntent(intent: Intent?) {
        if (intent == null) return
        val action = intent.action
        if (action != Intent.ACTION_VIEW && action != Intent.ACTION_SEND) return

        val uri: android.net.Uri? = when (action) {
            Intent.ACTION_SEND -> @Suppress("DEPRECATION") intent.getParcelableExtra(Intent.EXTRA_STREAM)
            else -> intent.data
        }
        uri ?: return

        thread {
            try {
                val rootDir = getExternalFilesDir("CurieFinder") ?: filesDir
                rootDir.mkdirs()

                // Zjistit původní název (WhatsApp přejmenuje na DOC-XXX bez přípony)
                var originalName = ""
                contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                    val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                    if (cursor.moveToFirst() && nameIndex >= 0) {
                        originalName = cursor.getString(nameIndex) ?: ""
                    }
                }

                val content = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: byteArrayOf()
                if (content.isEmpty()) {
                    Log.e(TAG, "handleIncomingIntent: prázdný obsah")
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieError && window.onCurieError('Import: prázdný soubor')", null)
                    }
                    return@thread
                }

                // Detekce typu podle prvního řádku obsahu — nezávislá na názvu souboru
                val headerStr = String(content.take(300).toByteArray(), Charsets.UTF_8)
                val firstLine = headerStr.lines().firstOrNull { it.isNotBlank() } ?: ""

                val isHeat  = firstLine.startsWith("# CF_ROI v1") || isHeatFile(originalName)
                val isLayer = (!isHeat && firstLine.startsWith("# name=")) || isLayerFile(originalName)
                val isCsv   = firstLine.startsWith("# CurieFinder")

                // Detekce POI exportu podle první řádky
                val isPoi = firstLine.startsWith("# CurieFinder POI v1")

                // Cílový název — pokud WhatsApp přejmenoval, vygenerujeme správný podle obsahu
                val filename = when {
                    isHeat  && !isHeatFile(originalName)    -> buildRoiImportFilename(headerStr, rootDir)
                    isLayer && !isLayerFile(originalName)   -> buildLayerImportFilename(headerStr, rootDir)
                    isPoi   && !originalName.startsWith("CF_POI_export") -> "CF_POI_export_import_${humanImportTimestamp()}.json"
                    originalName.isNotEmpty() && !originalName.endsWith(".")  -> originalName
                    isHeat                                  -> buildRoiImportFilename(headerStr, rootDir)
                    isPoi                                   -> "CF_POI_export_import_${humanImportTimestamp()}.json"
                    else                                    -> "CF_import_${humanImportTimestamp()}.csv"
                }

                // Cílová složka podle obsahu
                val targetDir = when {
                    isHeat  -> java.io.File(rootDir, DIR_HEAT).also { it.mkdirs() }
                    isLayer -> java.io.File(rootDir, DIR_LAYERS).also { it.mkdirs() }
                    isCsv   -> java.io.File(rootDir, DIR_LOGS).also { it.mkdirs() }
                    else    -> getDirForFile(rootDir, filename)
                }

                java.io.File(targetDir, filename).writeBytes(content)
                Log.d(TAG, "handleIncomingIntent: '$originalName'→'$filename' (${content.size}B) → ${targetDir.path}")
                notifyMediaScanner(java.io.File(targetDir, filename))
                try { backupFile(filename, String(content, Charsets.UTF_8)) } catch (_: Exception) {}

                val deadline = System.currentTimeMillis() + 10000L
                while (!_pageFinished && System.currentTimeMillis() < deadline) { Thread.sleep(200) }
                Thread.sleep(800)
                runOnUiThread {
                    webView.evaluateJavascript("window.onCurieImported && window.onCurieImported(${jsStr(filename)}, true)", null)
                }
            } catch (e: Exception) {
                Log.e(TAG, "handleIncomingIntent error: ${e.message}")
                val msg = e.message ?: "chyba"
                runOnUiThread {
                    webView.evaluateJavascript("window.onCurieError && window.onCurieError(${jsStr("Import: $msg")})", null)
                }
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        @Suppress("DEPRECATION")
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == IMPORT_CSV_REQUEST && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri ->
                thread {
                    try {
                        val rootDir = getExternalFilesDir("CurieFinder") ?: filesDir
                        rootDir.mkdirs()
                        var filename = "import_${System.currentTimeMillis()}.csv"
                        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
                            val nameIndex = cursor.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (cursor.moveToFirst() && nameIndex >= 0) {
                                filename = cursor.getString(nameIndex)
                            }
                        }
                        val content = contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: byteArrayOf()
                        val header = String(content.take(200).toByteArray(), Charsets.UTF_8)

                        val targetDir = when {
                            isHeatFile(filename) -> java.io.File(rootDir, DIR_HEAT).also { it.mkdirs() }
                            header.contains("# CurieFinder CSV v1") -> java.io.File(rootDir, DIR_LOGS).also { it.mkdirs() }
                            header.contains("# CurieFinder") -> java.io.File(rootDir, DIR_LOGS).also { it.mkdirs() }
                            else -> getDirForFile(rootDir, filename)
                        }

                        java.io.File(targetDir, filename).writeBytes(content)
                        Log.d(TAG, "CSV imported: $filename to ${targetDir.path}")
                        notifyMediaScanner(java.io.File(targetDir, filename))
                        backupFile(filename, String(content, Charsets.UTF_8))
                        runOnUiThread {
                            webView.evaluateJavascript("window.onCurieImported(${jsStr(filename)})", null)
                        }
                    } catch (e: Exception) {
                        Log.e(TAG, "importCSV error: ${e.message}")
                        val msg = e.message ?: "Chyba importu"
                        runOnUiThread {
                            webView.evaluateJavascript("window.onCurieError(${jsStr(msg)})", null)
                        }
                    }
                }
            }
        }
    }

    private fun requestAllPermissions() {
        val permissions = mutableListOf(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.ACCESS_COARSE_LOCATION
        )
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            permissions.add(android.Manifest.permission.BLUETOOTH_CONNECT)
            permissions.add(android.Manifest.permission.BLUETOOTH_SCAN)
        } else {
            permissions.add(android.Manifest.permission.BLUETOOTH)
            permissions.add(android.Manifest.permission.BLUETOOTH_ADMIN)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permissions.add(android.Manifest.permission.POST_NOTIFICATIONS)
        }
        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            ActivityCompat.requestPermissions(this, missing.toTypedArray(), 1)
        } else {
            _permissionsReady = true
            requestBackgroundLocation()
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 1) {
            _permissionsReady = true
            requestBackgroundLocation()
            sendToService(CurieService.ACTION_START_GPS)
            runOnUiThread {
                webView.evaluateJavascript("if(window.onCuriePermissionsReady) window.onCuriePermissionsReady()", null)
            }
            if (_pageFinished) {
                sendToService(CurieService.ACTION_CONNECT_BT)
            }
        }
        if (requestCode == 3) {
            sendToService(CurieService.ACTION_START_GPS)
        }
    }

    private fun requestBackgroundLocation() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBg = ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasBg) {
                ActivityCompat.requestPermissions(
                    this,
                    arrayOf(android.Manifest.permission.ACCESS_BACKGROUND_LOCATION),
                    3
                )
            }
        }
    }

    private fun sendToService(action: String) {
        Log.d(TAG, "sendToService: $action")
        try {
            val intent = Intent(this, CurieService::class.java).apply { this.action = action }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        } catch (e: Exception) {
            Log.e(TAG, "sendToService ERROR: ${e.message}")
        }
    }

    fun openLocationSettings() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val hasBg = ContextCompat.checkSelfPermission(
                this, android.Manifest.permission.ACCESS_BACKGROUND_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
            if (!hasBg) {
                val intent = android.content.Intent(
                    android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.fromParts("package", packageName, null)
                )
                startActivity(intent)
                return
            }
        }
        sendToService(CurieService.ACTION_START_GPS)
    }

    private fun getDirForFile(rootDir: java.io.File, filename: String): java.io.File {
        return when {
            isLogFile(filename) -> java.io.File(rootDir, DIR_LOGS).also { it.mkdirs() }
            isLayerFile(filename) -> java.io.File(rootDir, DIR_LAYERS).also { it.mkdirs() }
            isHeatFile(filename) -> java.io.File(rootDir, DIR_HEAT).also { it.mkdirs() }
            else -> rootDir.also { it.mkdirs() }
        }
    }

    private fun isHeatFile(filename: String): Boolean {
        return (filename.startsWith("CF_ROI_") || filename.startsWith("CF_roi_")) &&
                (filename.endsWith(".json") || filename.endsWith(".roi"))
    }

    // Odvodí bezpečnou část názvu souboru z názvu oblasti (diakritika zachována, mezery -> _)
    private fun sanitizeFilenamePart(name: String): String {
        return name.trim()
            .replace(Regex("[^a-zA-Z0-9_\\-áčďéěíňóřšťůúýžÁČĎÉĚÍŇÓŘŠŤŮÚÝŽ ]"), "")
            .replace(Regex("\\s+"), "_")
    }

    // Čitelný časový fallback pro import, když obsah neobsahuje použitelný název (yyyy-MM-dd_HHmmss)
    private fun humanImportTimestamp(): String {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.getDefault())
        return fmt.format(java.util.Date())
    }

    // Vygeneruje název pro importovaný ROI soubor s neznámým/přejmenovaným původním názvem —
    // přednostně použije "# name=" z obsahu (název oblasti), čitelný čas jen jako fallback.
    private fun buildRoiImportFilename(headerStr: String, rootDir: java.io.File): String {
        val nameLine = headerStr.lines().firstOrNull { it.startsWith("# name=") }
        val roiName = nameLine?.substring("# name=".length)?.trim() ?: ""
        val safeName = if (roiName.isNotEmpty()) sanitizeFilenamePart(roiName) else ""
        if (safeName.isEmpty()) return "CF_ROI_import_${humanImportTimestamp()}.json"

        val heatDir = java.io.File(rootDir, DIR_HEAT)
        var candidate = "CF_ROI_${safeName}.json"
        var counter = 2
        while (java.io.File(heatDir, candidate).exists()) {
            candidate = "CF_ROI_${safeName}_${counter}.json"
            counter++
        }
        return candidate
    }

    // Vygeneruje název pro importovanou vrstvu (Důlní díla, gama anomálie...) s neznámým názvem —
    // přednostně použije "# name=" z obsahu (název vrstvy), čitelný čas jen jako fallback.
    private fun buildLayerImportFilename(headerStr: String, rootDir: java.io.File): String {
        val nameLine = headerStr.lines().firstOrNull { it.startsWith("# name=") }
        val layerName = nameLine?.substring("# name=".length)?.trim() ?: ""
        val safeName = if (layerName.isNotEmpty()) sanitizeFilenamePart(layerName) else ""
        if (safeName.isEmpty()) return "CF_LAYER_import_${humanImportTimestamp()}.csv"

        val layersDir = java.io.File(rootDir, DIR_LAYERS)
        var candidate = "CF_LAYER_${safeName}.csv"
        var counter = 2
        while (java.io.File(layersDir, candidate).exists()) {
            candidate = "CF_LAYER_${safeName}_${counter}.csv"
            counter++
        }
        return candidate
    }

    private fun isLogFile(filename: String): Boolean {
        if (!filename.startsWith("CF_")) return false
        if (filename.startsWith("CF_ROI_")) return false
        if (filename.startsWith("CF_roi_")) return false
        if (filename.startsWith("CF_LAYER_")) return false
        // CF_POI.csv (hlavní soubor bodů) jde do root, ne logs
        if (filename == "CF_POI.csv") return false
        // CF_POI_export_*.json — importované body přes sdílení
        if (filename.startsWith("CF_POI_export") && filename.endsWith(".json")) return true
        if (filename.startsWith("CF_POI")) return false
        return filename.endsWith(".csv")
    }

    private fun isLayerFile(filename: String): Boolean {
        if (filename.startsWith("CF_LAYER_")) return true
        // CF_POI.csv a CF_POI_export_* jsou v root nebo logs, ne v layers
        if (filename == "CF_POI.csv") return false
        if (filename.startsWith("CF_POI_export")) return false
        if (filename.startsWith("CF_POI")) return true
        if (filename == "dulni_dila_filtr.csv") return true
        if (filename.endsWith(".geojson")) return true
        return false
    }

    private fun getBackupDir(filename: String): java.io.File? {
        return try {
            val subDir = when {
                isLogFile(filename) -> "logs"
                isHeatFile(filename) -> "heat"
                isLayerFile(filename) && filename.startsWith("CF_POI") -> "poi"
                isLayerFile(filename) -> "layers"
                else -> "logs"
            }
            val docsDir = android.os.Environment.getExternalStoragePublicDirectory(
                android.os.Environment.DIRECTORY_DOCUMENTS
            )
            val backupDir = java.io.File(docsDir, "CurieFinder/backup/$subDir")
            backupDir.mkdirs()
            backupDir
        } catch (e: Exception) {
            Log.e(TAG, "getBackupDir error: ${e.message}")
            null
        }
    }

    private fun backupFile(filename: String, data: String) {
        try {
            val backupDir = getBackupDir(filename) ?: return
            java.io.File(backupDir, filename).writeText(data)
            Log.d(TAG, "Backup saved: $filename to ${backupDir.path}")
            notifyMediaScanner(java.io.File(backupDir, filename))
        } catch (e: Exception) {
            Log.e(TAG, "Backup error: ${e.message}")
        }
    }

    // Zaregistruje nový/změněný soubor do Android MediaStore — bez tohoto ho průzkumník
    // (např. Windows Explorer přes MTP) nemusí vidět, dokud appka/telefon neprojde jiným skenem.
    private fun notifyMediaScanner(file: java.io.File) {
        try {
            android.media.MediaScannerConnection.scanFile(
                applicationContext, arrayOf(file.absolutePath), null, null
            )
        } catch (e: Exception) {
            Log.e(TAG, "notifyMediaScanner error: ${e.message}")
        }
    }

    private fun deleteBackupFile(filename: String) {
        try {
            val backupDir = getBackupDir(filename) ?: return
            java.io.File(backupDir, filename).delete()
            Log.d(TAG, "Backup deleted: $filename")
        } catch (e: Exception) {
            Log.e(TAG, "deleteBackupFile error: ${e.message}")
        }
    }

    inner class AndroidSerial {

        private fun rootDir() = getExternalFilesDir("CurieFinder") ?: filesDir

        @JavascriptInterface
        fun connect() {
            Log.d(TAG, "connect() called from JS")
            Thread {
                try {
                    getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
                        .edit().putBoolean("killed_by_swipe", false).apply()

                    val usbManager = getSystemService(Context.USB_SERVICE) as UsbManager
                    val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)

                    if (drivers.isNotEmpty()) {
                        val device = drivers[0].device
                        if (!usbManager.hasPermission(device)) {
                            val pi = PendingIntent.getBroadcast(
                                this@MainActivity, device.deviceId,
                                Intent(ACTION_USB_PERMISSION),
                                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                            )
                            usbManager.requestPermission(device, pi)
                        } else {
                            sendToService(CurieService.ACTION_CONNECT_USB)
                        }
                    } else {
                        sendToService(CurieService.ACTION_CONNECT_BT)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "connect() background ERROR: ${e.message}")
                }
            }.start()
        }

        @JavascriptInterface
        fun disconnect() {
            sendToService(CurieService.ACTION_DISCONNECT)
        }

        @JavascriptInterface
        fun startGPS() {
            // Foreground služba s typem location stačí i na pozadí — oprávnění "na pozadí"
            // není potřeba, nastavení se už neotevírá. Bez oprávnění k poloze služba pošle GPS chybu.
            sendToService(CurieService.ACTION_START_GPS)
        }

        @JavascriptInterface
        fun stopGPS() {
            sendToService(CurieService.ACTION_STOP_GPS)
        }

        @JavascriptInterface
        fun listCSV(): String {
            csvBarrier()
            return try {
                val root = rootDir()
                val files = mutableListOf<String>()
                java.io.File(root, DIR_LOGS).listFiles()
                    ?.filter { it.name.endsWith(".csv") }
                    ?.map { it.name }?.let { files.addAll(it) }
                java.io.File(root, DIR_LAYERS).listFiles()
                    ?.filter { it.name.endsWith(".csv") || it.name.endsWith(".geojson") || (it.name.endsWith(".json") && it.name.startsWith("CF_LAYER_")) }
                    ?.map { it.name }?.let { files.addAll(it) }
                root.listFiles()
                    ?.filter { it.isFile && (it.name.endsWith(".csv") || it.name.endsWith(".geojson") || (it.name.endsWith(".json") && it.name.startsWith("CF_LAYER_"))) }
                    ?.map { it.name }?.let { files.addAll(it) }
                org.json.JSONArray(files.distinct().sorted()).toString()
            } catch (_: Exception) { "[]" }
        }

        @JavascriptInterface
        fun listCSVWithSizes(): String {
            csvBarrier()
            return try {
                val root = rootDir()
                val allFiles = mutableListOf<java.io.File>()
                java.io.File(root, DIR_LOGS).listFiles()
                    ?.filter { it.name.endsWith(".csv") }?.let { allFiles.addAll(it) }
                val arr = org.json.JSONArray()
                allFiles.sortedByDescending { it.name }.forEach { f ->
                    val obj = org.json.JSONObject()
                    obj.put("name", f.name)
                    obj.put("size", f.length())
                    arr.put(obj)
                }
                arr.toString()
            } catch (_: Exception) { "[]" }
        }

        @JavascriptInterface
        fun readCSV(filename: String): String {
            csvBarrier()
            return try {
                val root = rootDir()
                // Prohledat všechny možné složky — pořadí: root, logs, layers, heat, tmp
                val searchDirs = listOf(
                    root,
                    java.io.File(root, DIR_LOGS),
                    java.io.File(root, DIR_LAYERS),
                    java.io.File(root, DIR_HEAT),
                    java.io.File(root, "tmp")
                )
                for (dir in searchDirs) {
                    val f = java.io.File(dir, filename)
                    if (f.exists()) return f.readText()
                }
                ""
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun deleteCSV(filenamesJson: String) {
            // Ve frontě za rozpracovanými zápisy; volání zůstává synchronní (čeká na dokončení)
            try {
                csvIo.submit { deleteCSVNow(filenamesJson) }.get(10, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) {
                Log.e(TAG, "deleteCSV queue error: ${e.message}")
            }
        }

        private fun deleteCSVNow(filenamesJson: String) {
            try {
                val root = rootDir()
                val filenames = org.json.JSONArray(filenamesJson)
                val searchDirs = listOf(
                    root,
                    java.io.File(root, DIR_LOGS),
                    java.io.File(root, DIR_LAYERS),
                    java.io.File(root, DIR_HEAT),
                    java.io.File(root, "tmp")
                )
                for (i in 0 until filenames.length()) {
                    val name = filenames.getString(i)
                    // Hledat soubor ve všech složkách a smazat kde existuje
                    for (dir in searchDirs) {
                        val f = java.io.File(dir, name)
                        if (f.exists()) { f.delete(); break }
                    }
                    deleteBackupFile(name)
                }
            } catch (e: Exception) {
                Log.e(TAG, "deleteCSV error: ${e.message}")
            }
        }

        @JavascriptInterface
        fun listROI(): String {
            return try {
                val root = rootDir()
                val heatDir = java.io.File(root, DIR_HEAT)
                val files = mutableListOf<java.io.File>()
                heatDir.listFiles()?.filter { isHeatFile(it.name) }?.let { files.addAll(it) }
                root.listFiles()?.filter { it.isFile && isHeatFile(it.name) }
                    ?.filter { f -> files.none { it.name == f.name } }?.let { files.addAll(it) }
                val arr = org.json.JSONArray()
                files.sortedByDescending { it.name }.forEach { f ->
                    val obj = org.json.JSONObject()
                    obj.put("name", f.name)
                    obj.put("size", f.length())
                    arr.put(obj)
                }
                arr.toString()
            } catch (e: Exception) { Log.e(TAG, "listROI error: ${e.message}"); "[]" }
        }

        @JavascriptInterface
        fun readROI(filename: String): String {
            // Počkat na rozpracované zápisy oblastí — čtení musí vidět poslední uložený obsah
            try { roiIo.submit {}.get(10, java.util.concurrent.TimeUnit.SECONDS) } catch (_: Exception) {}
            return try {
                val root = rootDir()
                val heatFile = java.io.File(java.io.File(root, DIR_HEAT), filename)
                val file = if (heatFile.exists()) heatFile else java.io.File(root, filename)
                if (file.exists()) file.readText() else ""
            } catch (e: Exception) { Log.e(TAG, "readROI error: ${e.message}"); "" }
        }

        @JavascriptInterface
        fun saveROI(data: String, filename: String) {
            roiIo.execute {
                try {
                    val root = rootDir()
                    val heatDir = java.io.File(root, DIR_HEAT).also { it.mkdirs() }
                    // Atomicky: zápis do .tmp a přejmenování — přerušený zápis nepoškodí soubor oblasti
                    val target = java.io.File(heatDir, filename)
                    val tmp = java.io.File(heatDir, "$filename.tmp")
                    tmp.writeText(data)
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        if (!tmp.renameTo(target)) throw java.io.IOException("rename $filename.tmp selhal")
                    }
                    Log.d(TAG, "ROI saved: $filename")
                    notifyMediaScanner(java.io.File(heatDir, filename))
                    backupFile(filename, data)
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieSaved && window.onCurieSaved(${jsStr(filename)})", null)
                    }
                } catch (e: Exception) { Log.e(TAG, "saveROI error: ${e.message}") }
            }
        }

        @JavascriptInterface
        fun deleteROI(filename: String) {
            // Přes stejnou frontu jako saveROI — rozpracovaný zápis nesmí soubor po smazání znovu vytvořit
            try {
                roiIo.submit {
                    try {
                        val root = rootDir()
                        java.io.File(java.io.File(root, DIR_HEAT), filename).delete()
                        java.io.File(root, filename).delete()
                        deleteBackupFile(filename)
                        Log.d(TAG, "ROI deleted: $filename")
                    } catch (e: Exception) { Log.e(TAG, "deleteROI error: ${e.message}") }
                }.get(10, java.util.concurrent.TimeUnit.SECONDS)
            } catch (e: Exception) { Log.e(TAG, "deleteROI error: ${e.message}") }
        }

        @JavascriptInterface
        fun shareROI(filenamesJson: String) {
            runOnUiThread {
                try {
                    val filenames = try {
                        org.json.JSONArray(filenamesJson)
                    } catch (_: Exception) {
                        org.json.JSONArray().also { it.put(filenamesJson) }
                    }
                    val root = rootDir()
                    val heatDir = java.io.File(root, DIR_HEAT).also { it.mkdirs() }
                    val tmpDir = java.io.File(root, "tmp").also { it.mkdirs() }
                    val uris = ArrayList<android.net.Uri>()
                    val tmpFiles = ArrayList<java.io.File>()
                    for (i in 0 until filenames.length()) {
                        val name = filenames.getString(i)
                        val file = if (java.io.File(heatDir, name).exists())
                            java.io.File(heatDir, name) else java.io.File(root, name)
                        if (file.exists()) {
                            // Odvodit čitelný název ze skutečné oblasti (# name= v obsahu), ne z (třeba starého) názvu na disku
                            val headerStr = try { file.bufferedReader(Charsets.UTF_8).use { it.readText().take(300) } } catch (_: Exception) { "" }
                            val nameLine = headerStr.lines().firstOrNull { it.startsWith("# name=") }
                            val areaName = nameLine?.substring("# name=".length)?.trim() ?: ""
                            val safeAreaName = if (areaName.isNotEmpty()) sanitizeFilenamePart(areaName) else ""
                            var cfName = if (safeAreaName.isNotEmpty()) "CF_ROI_${safeAreaName}.json"
                            else name.replaceFirst(Regex("\\.[^.]+$"), ".json")
                            var cfFile = java.io.File(tmpDir, cfName)
                            var counter = 2
                            while (cfFile.exists()) {
                                cfName = if (safeAreaName.isNotEmpty()) "CF_ROI_${safeAreaName}_${counter}.json"
                                else name.replaceFirst(Regex("\\.[^.]+$"), "_${counter}.json")
                                cfFile = java.io.File(tmpDir, cfName)
                                counter++
                            }
                            file.copyTo(cfFile, overwrite = true)
                            tmpFiles.add(cfFile)
                            uris.add(androidx.core.content.FileProvider.getUriForFile(
                                this@MainActivity, "$packageName.provider", cfFile))
                        }
                    }
                    if (uris.isEmpty()) return@runOnUiThread
                    val intent = if (uris.size == 1) {
                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "application/octet-stream"
                            putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } else {
                        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                            type = "application/octet-stream"
                            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                    startActivity(android.content.Intent.createChooser(intent, "Sdílet oblasti"))
                    // Smazat dočasné .cf soubory po 60s
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        tmpFiles.forEach { it.delete() }
                    }, 60000)
                } catch (e: Exception) { Log.e(TAG, "shareROI error: ${e.message}") }
            }
        }

        @JavascriptInterface
        fun shareHTML(filenamesJson: String) {
            runOnUiThread {
                try {
                    val filenames = org.json.JSONArray(filenamesJson)
                    val root = rootDir()
                    val uris = ArrayList<android.net.Uri>()
                    for (i in 0 until filenames.length()) {
                        val name = filenames.getString(i)
                        val searchDirs = listOf(
                            root,
                            java.io.File(root, DIR_LOGS),
                            java.io.File(root, DIR_HEAT),
                            java.io.File(root, "tmp")
                        )
                        for (dir in searchDirs) {
                            val file = java.io.File(dir, name)
                            if (file.exists()) {
                                uris.add(androidx.core.content.FileProvider.getUriForFile(
                                    this@MainActivity, "$packageName.provider", file))
                                break
                            }
                        }
                    }
                    if (uris.isEmpty()) return@runOnUiThread
                    val intent = if (uris.size == 1) {
                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "text/html"
                            putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } else {
                        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                            type = "text/html"
                            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                    startActivity(android.content.Intent.createChooser(intent, "Sdílet HTML mapu"))
                } catch (e: Exception) {
                    Log.e(TAG, "shareHTML error: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun shareCSV(filenamesJson: String) {
            runOnUiThread {
                try {
                    val filenames = org.json.JSONArray(filenamesJson)
                    val root = rootDir()
                    val tmpDir = java.io.File(root, "tmp").also { it.mkdirs() }
                    val uris = ArrayList<android.net.Uri>()
                    val tmpFiles = ArrayList<java.io.File>()
                    for (i in 0 until filenames.length()) {
                        val name = filenames.getString(i)
                        val dir = getDirForFile(root, name)
                        val file = java.io.File(dir, name)
                        if (file.exists()) {
                            // Vytvořit dočasnou .cf kopii pro sdílení
                            val cfName = name.replaceFirst(Regex("\\.[^.]+$"), ".json")
                            val cfFile = java.io.File(tmpDir, cfName)
                            file.copyTo(cfFile, overwrite = true)
                            tmpFiles.add(cfFile)
                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                this@MainActivity, "$packageName.provider", cfFile
                            )
                            uris.add(uri)
                        }
                    }
                    if (uris.isEmpty()) return@runOnUiThread
                    val intent = if (uris.size == 1) {
                        android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                            type = "application/json"
                            putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    } else {
                        android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
                            type = "application/json"
                            putParcelableArrayListExtra(android.content.Intent.EXTRA_STREAM, uris)
                            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                    }
                    startActivity(android.content.Intent.createChooser(intent, "Sdílet soubory"))
                    // Smazat dočasné .cf soubory po 60s
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        tmpFiles.forEach { it.delete() }
                    }, 60000)
                } catch (e: Exception) {
                    Log.e(TAG, "shareCSV error: ${e.message}")
                }
            }
        }


        @JavascriptInterface
        fun downloadTiles(providerUrl: String, lat0: Double, lat1: Double, lon0: Double, lon1: Double,
                          minZoom: Int, maxZoom: Int, mapName: String) {
            thread {
                try {
                    val root = rootDir()
                    val safeName = mapName.replace(Regex("[^a-zA-Z0-9_\\-]"), "_")
                    val mapsDir = java.io.File(root, "maps/$safeName").also { it.mkdirs() }

                    // Spočítat celkový počet dlaždic
                    var total = 0
                    for (z in minZoom..maxZoom) {
                        val (x0, y0) = latLonToTile(lat0, lon0, z)
                        val (x1, y1) = latLonToTile(lat1, lon1, z)
                        total += (Math.abs(x1 - x0) + 1) * (Math.abs(y1 - y0) + 1)
                    }

                    var downloaded = 0
                    var failed = 0

                    val client = java.net.HttpURLConnection::class.java

                    for (z in minZoom..maxZoom) {
                        val (xMin, yMin) = latLonToTile(lat1, lon0, z) // NW corner
                        val (xMax, yMax) = latLonToTile(lat0, lon1, z) // SE corner
                        val zDir = java.io.File(mapsDir, z.toString()).also { it.mkdirs() }
                        for (x in xMin..xMax) {
                            val xDir = java.io.File(zDir, x.toString()).also { it.mkdirs() }
                            for (y in yMin..yMax) {
                                val tileFile = java.io.File(xDir, "$y.png")
                                if (!tileFile.exists()) {
                                    try {
                                        val url = providerUrl
                                            .replace("{z}", z.toString())
                                            .replace("{x}", x.toString())
                                            .replace("{y}", y.toString())
                                        val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                                        conn.connectTimeout = 10000
                                        conn.readTimeout = 10000
                                        conn.setRequestProperty("User-Agent", "CurieFinder/1.0")
                                        conn.connect()
                                        if (conn.responseCode == 200) {
                                            conn.inputStream.use { input ->
                                                tileFile.outputStream().use { output ->
                                                    input.copyTo(output)
                                                }
                                            }
                                            downloaded++
                                        } else {
                                            failed++
                                        }
                                        conn.disconnect()
                                    } catch (e: Exception) {
                                        failed++
                                        Log.w(TAG, "Tile $z/$x/$y failed: ${e.message}")
                                    }
                                } else {
                                    downloaded++ // již staženo
                                }

                                val done = downloaded + failed
                                if (done % 20 == 0 || done == total) {
                                    val doneVal = done
                                    val totalVal = total
                                    val dlVal = downloaded
                                    val failVal = failed
                                    runOnUiThread {
                                        webView.evaluateJavascript(
                                            "window.onOfflineProgress && window.onOfflineProgress($doneVal, $totalVal, $dlVal, $failVal)",
                                            null
                                        )
                                    }
                                }
                            }
                        }
                    }

                    // Zjistit reálný min/max zoom podle stažených souborů
                    var realMinZoom = maxZoom
                    var realMaxZoom = minZoom
                    mapsDir.listFiles()?.filter { it.isDirectory }?.forEach { zDir ->
                        val z = zDir.name.toIntOrNull() ?: return@forEach
                        val hasTiles = zDir.walkTopDown().any { it.isFile && it.name.endsWith(".png") }
                        if (hasTiles) {
                            if (z < realMinZoom) realMinZoom = z
                            if (z > realMaxZoom) realMaxZoom = z
                        }
                    }
                    if (realMinZoom > realMaxZoom) { realMinZoom = minZoom; realMaxZoom = maxZoom }

                    // Velikost spočítat JEDNOU teď (při stažení), ne opakovaně při každém listOfflineMaps()
                    val totalSize = try {
                        mapsDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                    } catch (_: Exception) { 0L }

                    // Uložit metadata mapy s reálným zoom rozsahem
                    val meta = org.json.JSONObject()
                    meta.put("name", mapName)
                    meta.put("safeName", safeName)
                    meta.put("providerUrl", providerUrl)
                    meta.put("lat0", lat0); meta.put("lat1", lat1)
                    meta.put("lon0", lon0); meta.put("lon1", lon1)
                    meta.put("minZoom", realMinZoom); meta.put("maxZoom", realMaxZoom)
                    meta.put("requestedMinZoom", minZoom); meta.put("requestedMaxZoom", maxZoom)
                    meta.put("downloaded", downloaded); meta.put("failed", failed)
                    meta.put("size", totalSize)
                    java.io.File(mapsDir, "meta.json").writeText(meta.toString())

                    val dlFinal = downloaded
                    val failFinal = failed
                    val safeNameFinal = safeName
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onOfflineDownloadDone && window.onOfflineDownloadDone(${jsStr(safeNameFinal)}, $dlFinal, $failFinal)",
                            null
                        )
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "downloadTiles error: ${e.message}")
                    val msg = e.message ?: "chyba"
                    runOnUiThread {
                        webView.evaluateJavascript(
                            "window.onCurieError && window.onCurieError(${jsStr("Offline stažení: $msg")})",
                            null
                        )
                    }
                }
            }
        }

        @JavascriptInterface
        fun listOfflineMaps(): String {
            return try {
                val root = rootDir()
                val mapsRoot = java.io.File(root, "maps")
                if (!mapsRoot.exists()) return "[]"
                val arr = org.json.JSONArray()
                mapsRoot.listFiles()?.filter { it.isDirectory }?.forEach { dir ->
                    val metaFile = java.io.File(dir, "meta.json")
                    if (metaFile.exists()) {
                        try {
                            val meta = org.json.JSONObject(metaFile.readText())
                            if (!meta.has("size")) {
                                // Stará mapa bez cachované velikosti — spočítat JEDNOU a uložit natrvalo
                                val size = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                                meta.put("size", size)
                                try { metaFile.writeText(meta.toString()) } catch (_: Exception) {}
                            }
                            arr.put(meta)
                        } catch (_: Exception) { /* přeskočit poškozená metadata */ }
                    }
                }
                arr.toString()
            } catch (_: Exception) { "[]" }
        }

        @JavascriptInterface
        fun deleteOfflineMap(safeName: String) {
            try {
                val root = rootDir()
                java.io.File(root, "maps/$safeName").deleteRecursively()
                Log.d(TAG, "Offline map deleted: $safeName")
            } catch (e: Exception) {
                Log.e(TAG, "deleteOfflineMap error: ${e.message}")
            }
        }

        @JavascriptInterface
        fun renameOfflineMap(safeName: String, newName: String) {
            try {
                val root = rootDir()
                val metaFile = java.io.File(root, "maps/$safeName/meta.json")
                if (metaFile.exists()) {
                    val meta = org.json.JSONObject(metaFile.readText())
                    meta.put("name", newName)
                    metaFile.writeText(meta.toString())
                }
            } catch (e: Exception) {
                Log.e(TAG, "renameOfflineMap error: ${e.message}")
            }
        }

        @JavascriptInterface
        fun getOfflineTileUrl(safeName: String, z: Int, x: Int, y: Int): String {
            return try {
                val root = rootDir()
                val tileFile = java.io.File(root, "maps/$safeName/$z/$x/$y.png")
                if (tileFile.exists()) {
                    androidx.core.content.FileProvider.getUriForFile(
                        this@MainActivity, "$packageName.provider", tileFile
                    ).toString()
                } else ""
            } catch (_: Exception) { "" }
        }

        @JavascriptInterface
        fun saveImage(base64data: String, filename: String) {
            // Uloží PNG do složky heatmap (FileProvider ji pokrývá) a otevře share dialog
            thread {
                try {
                    val root = rootDir()
                    val dir = java.io.File(root, DIR_HEAT).also { it.mkdirs() }
                    val clean = if (base64data.contains(",")) base64data.substringAfter(",") else base64data
                    val bytes = android.util.Base64.decode(clean, android.util.Base64.DEFAULT)
                    val file = java.io.File(dir, filename)
                    file.writeBytes(bytes)
                    Log.d(TAG, "Image saved: $filename → ${file.absolutePath}")
                    notifyMediaScanner(file)
                    runOnUiThread {
                        try {
                            val uri = androidx.core.content.FileProvider.getUriForFile(
                                this@MainActivity, "$packageName.provider", file
                            )
                            val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                type = "image/png"
                                putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(android.content.Intent.createChooser(intent, "Sdílet heatmapu"))
                        } catch (e: Exception) {
                            Log.e(TAG, "shareImage error: ${e.message}")
                        }
                        webView.evaluateJavascript("window.onCurieSaved && window.onCurieSaved(${jsStr(filename)})", null)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "saveImage error: ${e.message}")
                    val msg = e.message ?: "Chyba uložení"
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieError && window.onCurieError(${jsStr(msg)})", null)
                    }
                }
            }
        }

        @JavascriptInterface
        fun captureMap(filename: String) {
            // Nativní zachycení WebView — bez CORS omezení, plné rozlišení
            // Uloží PNG do heatmap/ složky a otevře share dialog
            runOnUiThread {
                try {
                    val bmp = Bitmap.createBitmap(webView.width, webView.height, Bitmap.Config.ARGB_8888)
                    val canvas = Canvas(bmp)
                    webView.draw(canvas)
                    thread {
                        try {
                            val root = rootDir()
                            val dir  = java.io.File(root, DIR_HEAT).also { it.mkdirs() }
                            val file = java.io.File(dir, filename)
                            java.io.FileOutputStream(file).use { out ->
                                bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                            }
                            Log.d(TAG, "captureMap saved: $filename → ${file.absolutePath}")
                            // Záloha do backup/heatmaps/
                            try {
                                val backupDir = getBackupDir("CF_heat_.csv")
                                backupDir?.let { bd ->
                                    val bf = java.io.File(bd, filename)
                                    java.io.FileOutputStream(bf).use { out ->
                                        bmp.compress(Bitmap.CompressFormat.PNG, 100, out)
                                    }
                                    Log.d(TAG, "captureMap backup: ${bf.absolutePath}")
                                }
                            } catch (e: Exception) {
                                Log.w(TAG, "captureMap backup error: ${e.message}")
                            }
                            runOnUiThread {
                                try {
                                    val uri = androidx.core.content.FileProvider.getUriForFile(
                                        this@MainActivity, "$packageName.provider", file
                                    )
                                    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                                        type = "image/png"
                                        putExtra(android.content.Intent.EXTRA_STREAM, uri)
                                        addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                                    }
                                    startActivity(android.content.Intent.createChooser(intent, "Sdílet heatmapu"))
                                } catch (e: Exception) {
                                    Log.e(TAG, "captureMap share error: ${e.message}")
                                }
                                webView.evaluateJavascript(
                                    "window.onCurieSaved && window.onCurieSaved(${jsStr(filename)})", null
                                )
                            }
                        } catch (e: Exception) {
                            Log.e(TAG, "captureMap save error: ${e.message}")
                            val msg = e.message ?: "Chyba uložení"
                            runOnUiThread {
                                webView.evaluateJavascript(
                                    "window.onCurieError && window.onCurieError(${jsStr(msg)})", null
                                )
                            }
                        }
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "captureMap bitmap error: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun saveCSV(data: String, filename: String) {
            csvIo.execute {
                try {
                    val root = rootDir()
                    val dir = getDirForFile(root, filename)
                    // Atomicky: zápis do .tmp a přejmenování — při pádu zůstane starý soubor celý
                    val target = java.io.File(dir, filename)
                    val tmp = java.io.File(dir, ".$filename.tmp")
                    tmp.writeText(data)
                    if (!tmp.renameTo(target)) {
                        target.delete()
                        if (!tmp.renameTo(target)) throw java.io.IOException("rename $filename selhal")
                    }
                    Log.d(TAG, "CSV saved: $filename to ${dir.path}")
                    notifyMediaScanner(java.io.File(dir, filename))
                    backupFile(filename, data)
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieSaved(${jsStr(filename)})", null)
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "CSV save error: ${e.message}")
                    val msg = e.message ?: "Chyba ulozeni"
                    runOnUiThread {
                        webView.evaluateJavascript("window.onCurieError(${jsStr(msg)})", null)
                    }
                }
            }
        }


        @JavascriptInterface
        fun readCSVInBounds(filename: String, lat0: Double, lat1: Double, lon0: Double, lon1: Double): String {
            return try {
                val root = rootDir()
                val searchDirs = listOf(
                    root,
                    java.io.File(root, DIR_LOGS),
                    java.io.File(root, DIR_LAYERS),
                    java.io.File(root, DIR_HEAT),
                    java.io.File(root, "tmp")
                )
                var raw = ""
                for (dir in searchDirs) {
                    val f = java.io.File(dir, filename)
                    if (f.exists()) { raw = f.readText(); break }
                }
                if (raw.isEmpty()) return "[]"

                val lines = raw.replace("\r", "").split("\n")
                var header: List<String>? = null
                var sep = ","
                val result = org.json.JSONArray()

                for (line in lines) {
                    if (line.isBlank() || line.startsWith("#")) continue
                    if (header == null) {
                        sep = when {
                            line.contains(";")  -> ";"
                            line.contains("\t") -> "\t"
                            else -> ","
                        }
                        header = line.split(sep).map { it.trim().lowercase() }
                        continue
                    }
                    val cols = line.split(sep)
                    val get: (String) -> String = { key ->
                        val idx = header!!.indexOf(key)
                        if (idx >= 0 && idx < cols.size) cols[idx].trim() else ""
                    }
                    // Souřadnice — X=lon, Y=lat (gama) nebo lat/lon (ostatní)
                    val latStr = get("y").ifEmpty { get("lat") }
                    val lonStr = get("x").ifEmpty { get("lon") }
                    val lat = latStr.toDoubleOrNull() ?: continue
                    val lon = lonStr.toDoubleOrNull() ?: continue
                    if (lat < lat0 || lat > lat1 || lon < lon0 || lon > lon1) continue

                    val obj = org.json.JSONObject()
                    obj.put("lat", lat)
                    obj.put("lon", lon)
                    // Gama pole
                    if (header!!.contains("doporucuji")) {
                        val urovenRaw = get("doporucuji")
                        if (urovenRaw.equals("P", ignoreCase = true)) {
                            obj.put("uroven", "P")
                        } else {
                            val urovenNum = urovenRaw.toIntOrNull()
                            if (urovenNum != null && urovenNum in 1..5) obj.put("uroven", urovenNum)
                        }
                        obj.put("metoda", get("metoda"))
                        obj.put("relativni_anomalie", get("relativni_anomalie"))
                        obj.put("anomalie", get("anomalie"))
                        // Zachováno kvůli zpětné kompatibilitě — roiSaveLayersToMeta čte malá písmena
                        obj.put("anomalie_usv", get("anomalie_usv"))
                        obj.put("pozadi_usv", get("pozadi_usv"))
                        obj.put("tvar_anomalie", get("tvar_anomalie"))
                        obj.put("mocnost_pokryvu", get("mocnost_pokryvu"))
                        obj.put("propustnost_pokryvu", get("propustnost_pokryvu"))
                        // Doplněná pole — přesné názvy dle cfLayerDraw popup (JS je case-sensitive)
                        obj.put("anomalie_uSv", get("anomalie_usv"))
                        obj.put("pozadi_ur_h", get("pozadi_ur_h"))
                        obj.put("pozadi_uSV", get("pozadi_usv"))
                        obj.put("typpomer_th_u", get("typpomer_th_u"))
                        obj.put("anom_v_hloubce", get("anom_v_hloubce"))
                        obj.put("plocha_anomalie", get("plocha_anomalie"))
                        obj.put("azimut_anomalie", get("azimut_anomalie"))
                    } else {
                        // Důlní díla a ostatní vrstvy
                        val surovina = get("surovina").ifEmpty { get("desc") }
                        obj.put("name", get("name").ifEmpty { get("nazev_dila") })
                        obj.put("druh", get("type").ifEmpty { get("druh_dila") })
                        obj.put("surovina", surovina)
                        obj.put("profil", get("profil_dila"))
                        obj.put("rozmery", get("rozmery_usti"))
                        obj.put("hloubka", get("hloubka_delka_dila"))
                        obj.put("ukonceni", get("ukonceni_provozu"))
                        // Doplněný příznak — potřebný pro filtr "jen radioaktivní" a výběr ikony
                        obj.put("rad", surovina.lowercase().let { it.contains("radioaktivní") || it.contains("uran") })
                    }
                    result.put(obj)
                }
                result.toString()
            } catch (e: Exception) {
                Log.e(TAG, "readCSVInBounds error: ${e.message}")
                "[]"
            }
        }

        // Zjistit typ vrstvy (gama/důlní) jen podle hlavičky — nečte celý soubor do paměti,
        // zastaví se po prvním nekomentářovém řádku (CSV hlavička je vždy na začátku).
        @JavascriptInterface
        fun detectLayerType(filename: String): String {
            return try {
                val root = rootDir()
                val searchDirs = listOf(
                    root,
                    java.io.File(root, DIR_LOGS),
                    java.io.File(root, DIR_LAYERS),
                    java.io.File(root, DIR_HEAT),
                    java.io.File(root, "tmp")
                )
                var found: java.io.File? = null
                for (dir in searchDirs) {
                    val f = java.io.File(dir, filename)
                    if (f.exists()) { found = f; break }
                }
                if (found == null) return "unknown"

                found.bufferedReader().useLines { seq ->
                    for (line in seq) {
                        val trimmed = line.trim()
                        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue
                        val sep = when {
                            trimmed.contains(";")  -> ";"
                            trimmed.contains("\t") -> "\t"
                            else -> ","
                        }
                        val header = trimmed.split(sep).map { it.trim().lowercase() }
                        return if (header.contains("doporucuji")) "gama" else "dulni"
                    }
                }
                "unknown"
            } catch (e: Exception) {
                Log.e(TAG, "detectLayerType error: ${e.message}")
                "unknown"
            }
        }

        @JavascriptInterface
        fun appendCSV(line: String, filename: String) {
            csvIo.execute {
                try {
                    val root = rootDir()
                    val dir = getDirForFile(root, filename)
                    java.io.File(dir, filename).appendText(line)
                } catch (e: Exception) {
                    Log.e(TAG, "appendCSV error: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun shareText(text: String) {
            runOnUiThread {
                try {
                    val intent = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_TEXT, text)
                    }
                    startActivity(android.content.Intent.createChooser(intent, "Sdílet bod"))
                } catch (e: Exception) {
                    Log.e(TAG, "shareText error: ${e.message}")
                }
            }
        }

        @JavascriptInterface
        fun setBtDevice(name: String) {
            Log.d(TAG, "setBtDevice: $name")
            val intent = Intent(this@MainActivity, CurieService::class.java).apply {
                action = CurieService.ACTION_SET_BT_DEVICE
                putExtra(CurieService.EXTRA_BT_NAME, name)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(intent)
            } else {
                startService(intent)
            }
        }

        @JavascriptInterface
        fun getStatusBarHeight(): Int {
            val resourceId = resources.getIdentifier("status_bar_height", "dimen", "android")
            return if (resourceId > 0) resources.getDimensionPixelSize(resourceId) else 0
        }

        @JavascriptInterface
        fun getBondedDevices(): String {
            return try {
                val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
                if (adapter == null) return "[]"

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    if (ContextCompat.checkSelfPermission(
                            this@MainActivity,
                            android.Manifest.permission.BLUETOOTH_CONNECT
                        ) != PackageManager.PERMISSION_GRANTED
                    ) {
                        return "[]"
                    }
                }

                val devices = adapter.bondedDevices
                    ?.filter { it.name != null }
                    // Rover X20 není detektor — v průvodci detektorů se nezobrazuje
                    ?.filter { !it.name.startsWith(RoverSppManager.NAME_PREFIX, ignoreCase = true) }
                    ?.groupBy { it.name }
                    ?.flatMap { (name, list) ->
                        if (list.size == 1) {
                            listOf(name)
                        } else {
                            list.map { "$name (${it.address})" }
                        }
                    }
                    ?: emptyList()

                Log.d(TAG, "getBondedDevices: ${devices.size} devices")
                org.json.JSONArray(devices).toString()
            } catch (e: Exception) {
                Log.e(TAG, "getBondedDevices error: ${e.message}")
                "[]"
            }
        }

        // ── Externí GPS rover X20 ────────────────────────────────────────────

        /** Konfigurace roveru a NTRIP pro dialog (čte se přímo z prefs). */
        @JavascriptInterface
        fun getRoverConfig(): String {
            val p = getSharedPreferences(RoverSppManager.PREFS, Context.MODE_PRIVATE)
            val o = org.json.JSONObject()
            o.put("roverEnabled", p.getBoolean(RoverSppManager.PREF_ENABLED, true))
            o.put("ntripEnabled", p.getBoolean(RoverSppManager.PREF_NTRIP_ENABLED, false))
            o.put("host", p.getString(RoverSppManager.PREF_NTRIP_HOST, "") ?: "")
            o.put("port", p.getInt(RoverSppManager.PREF_NTRIP_PORT, 2101))
            o.put("mount", p.getString(RoverSppManager.PREF_NTRIP_MOUNT, "") ?: "")
            o.put("user", p.getString(RoverSppManager.PREF_NTRIP_USER, "") ?: "")
            o.put("pass", p.getString(RoverSppManager.PREF_NTRIP_PASS, "") ?: "")
            return o.toString()
        }

        /** Přepínač X20 / jen mobil. */
        @JavascriptInterface
        fun setRoverEnabled(enabled: Boolean) {
            Log.d(TAG, "setRoverEnabled($enabled)")
            val intent = Intent(this@MainActivity, CurieService::class.java).apply {
                action = CurieService.ACTION_ROVER_ENABLE
                putExtra(CurieService.EXTRA_ENABLED, enabled)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        }

        /** NTRIP konfigurace (JSON: enabled, host, port, mount, user, pass). */
        @JavascriptInterface
        fun setNtripConfig(json: String) {
            Log.d(TAG, "setNtripConfig")
            val intent = Intent(this@MainActivity, CurieService::class.java).apply {
                action = CurieService.ACTION_NTRIP_CONFIG
                putExtra(CurieService.EXTRA_JSON, json)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(intent) else startService(intent)
        }

        @JavascriptInterface
        fun startBleScan() {
            Log.d(TAG, "startBleScan from JS")
            startService(Intent(this@MainActivity, CurieService::class.java).apply {
                action = CurieService.ACTION_WIZ_SCAN_START
            })
        }

        @JavascriptInterface
        fun stopBleScan() {
            Log.d(TAG, "stopBleScan from JS")
            startService(Intent(this@MainActivity, CurieService::class.java).apply {
                action = CurieService.ACTION_WIZ_SCAN_STOP
            })
        }

        @JavascriptInterface
        fun importCSV() {
            runOnUiThread {
                @Suppress("DEPRECATION")
                val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                    putExtra(Intent.EXTRA_MIME_TYPES, arrayOf(
                        "text/csv",
                        "text/comma-separated-values",
                        "application/octet-stream",
                        "application/json",
                        "text/plain"
                    ))
                }
                @Suppress("DEPRECATION")
                startActivityForResult(intent, IMPORT_CSV_REQUEST)
            }
        }

        @JavascriptInterface
        fun logJank(source: String, durationMs: Int, detail: String) {
            val safeSource = source.replace("\n", " ")
            val safeDetail = if (detail.isNotEmpty()) " (${detail.replace("\n", " ")})" else ""
            addJankLogEntry("[+${elapsedSinceStart()}] JANK $safeSource: ${durationMs}ms$safeDetail")
        }

        @JavascriptInterface
        fun getJankLog(): String {
            synchronized(jankLog) {
                return if (jankLog.isEmpty()) "" else jankLog.joinToString("\n")
            }
        }
    }

    override fun onPause() {
        super.onPause()
        webView.evaluateJavascript(
            "if(window.clickScheduler){clearInterval(window.clickScheduler);window.clickScheduler=null;} " +
                    "if(window.stopTone) window.stopTone(); " +
                    "if(window.audioCtx){ try{ window.audioCtx.close(); }catch(e){} }",
            null
        )
    }

    override fun onStop() {
        super.onStop()
        // Aplikace na pozadí — zapsat buffer logu (log běží dál)
        try { webView.evaluateJavascript("if(window.cfFlushLog) window.cfFlushLog();", null) } catch (_: Exception) {}
    }

    override fun onDestroy() {
        // Zavření / swipe — uložit rozpracovaný log a RAM zálohu trasy, dokud WebView běží
        try { webView.evaluateJavascript("if(window.autoSaveLog) window.autoSaveLog();", null) } catch (_: Exception) {}
        super.onDestroy()
        stopFrameMonitor()
        try { LocalBroadcastManager.getInstance(this).unregisterReceiver(serviceReceiver) } catch (_: Exception) {}
    }
}