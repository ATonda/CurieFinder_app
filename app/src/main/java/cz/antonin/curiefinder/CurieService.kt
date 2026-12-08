package cz.antonin.curiefinder

import android.annotation.SuppressLint
import android.app.*
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.Intent
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import android.content.pm.PackageManager
import androidx.localbroadcastmanager.content.LocalBroadcastManager
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.util.SerialInputOutputManager
import kotlin.concurrent.thread

class CurieService : Service(), SerialInputOutputManager.Listener {

    companion object {
        const val TAG = "CurieService"
        const val CHANNEL_ID = "curiefinder_channel"
        const val NOTIF_ID = 1

        const val ACTION_CONNECT_BT    = "cz.antonin.curiefinder.CONNECT_BT"
        const val ACTION_CONNECT_USB   = "cz.antonin.curiefinder.CONNECT_USB"
        const val ACTION_DISCONNECT    = "cz.antonin.curiefinder.DISCONNECT"
        const val ACTION_START_GPS     = "cz.antonin.curiefinder.START_GPS"
        const val ACTION_STOP_GPS      = "cz.antonin.curiefinder.STOP_GPS"
        const val ACTION_STOP_SERVICE  = "cz.antonin.curiefinder.STOP_SERVICE"
        const val ACTION_SET_BT_DEVICE = "cz.antonin.curiefinder.SET_BT_DEVICE"
        const val ACTION_WIZ_SCAN_START = "cz.antonin.curiefinder.WIZ_SCAN_START"
        const val ACTION_WIZ_SCAN_STOP  = "cz.antonin.curiefinder.WIZ_SCAN_STOP"
        const val ACTION_ROVER_ENABLE   = "cz.antonin.curiefinder.ROVER_ENABLE"
        const val ACTION_NTRIP_CONFIG   = "cz.antonin.curiefinder.NTRIP_CONFIG"

        const val BROADCAST_DATA      = "cz.antonin.curiefinder.DATA"
        const val BROADCAST_CONNECTED = "cz.antonin.curiefinder.CONNECTED"
        const val BROADCAST_ERROR     = "cz.antonin.curiefinder.ERROR"
        const val BROADCAST_GPS       = "cz.antonin.curiefinder.GPS"
        const val BROADCAST_GPS_ERROR = "cz.antonin.curiefinder.GPS_ERROR"
        const val BROADCAST_SAVE_LOG  = "cz.antonin.curiefinder.SAVE_LOG"
        const val BROADCAST_WIZ_SCAN  = "cz.antonin.curiefinder.WIZ_SCAN"
        const val BROADCAST_ROVER_FIX   = "cz.antonin.curiefinder.ROVER_FIX"
        const val BROADCAST_ROVER_STATE = "cz.antonin.curiefinder.ROVER_STATE"
        const val EXTRA_ENABLED       = "enabled"
        const val EXTRA_JSON          = "json"

        const val EXTRA_DATA        = "data"
        const val EXTRA_TYPE        = "type"
        const val EXTRA_MSG         = "msg"
        const val EXTRA_LAT         = "lat"
        const val EXTRA_LON         = "lon"
        const val EXTRA_ACC         = "acc"
        const val EXTRA_ALT         = "alt"
        const val EXTRA_BEARING     = "bearing"
        const val EXTRA_HAS_BEARING = "has_bearing"
        const val EXTRA_BT_NAME     = "bt_name"
        const val EXTRA_DEVICE_NAME = "device_name"
        const val PREF_BT_NAME      = "bt_device_name"

        val RAYSID_NAMES = setOf("Raysid", "Dozik", "RN_BLE", "RN487")
        fun isRaysidName(name: String?): Boolean =
            name != null && RAYSID_NAMES.any { name.startsWith(it, ignoreCase = true) }

        val RADIACODE_NAMES = setOf("RadiaCode", "RC-10")
        fun isRadiaCodeName(name: String?): Boolean =
            name != null && RADIACODE_NAMES.any { name.startsWith(it, ignoreCase = true) }

        val RADPRO_HINT_NAMES = setOf("HMSoft", "HM-10", "BT05", "MLT-BT05", "JDY-08", "JDY-09")
        fun isRadProHintName(name: String?): Boolean =
            name != null && RADPRO_HINT_NAMES.any { name.startsWith(it, ignoreCase = true) }

        fun isKC761Name(name: String?): Boolean =
            name != null && name.startsWith("KC761", ignoreCase = true)

        // RadPro USB VIDs (decimal)
        val RADPRO_USB_VIDS = setOf(0x0483, 0x4348, 0x1A86, 0x10C4)  // STM32, WCH, CH340, CP210x
    }

    private var btSocket: BluetoothSocket? = null
    private var readingActive = false
    private var usbPort: UsbSerialPort? = null
    private var usbIoManager: SerialInputOutputManager? = null
    private val sb = StringBuilder()
    private var locationManager: LocationManager? = null
    private var gpsListener: LocationListener? = null
    private var gpsRunning = false
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastRssiUpdate = 0L
    private val RSSI_INTERVAL_MS = 5000L
    private var lastVbatUpdate = 0L
    private val VBAT_INTERVAL_MS = 5500L   // ESP posílá VBAT každých 5s — přijmout každých 5.5s

    private var lastPktMs = 0L
    private var pktCount = 0
    private val MIN_PKT_INTERVAL_MS = 150L

    private var raysidBle: RaysidBleManager? = null
    @Volatile private var isRaysidMode = false
    @Volatile private var isNusMode    = false
    private var nusBleManager: NusBleManager? = null
    private var radProManager: RadProManager? = null
    @Volatile private var isRadProMode = false
    private var radiaCodeManager: RadiaCodeManager? = null
    @Volatile private var isRadiaCodeMode = false
    private var kc761Manager: KC761BleManager? = null
    @Volatile private var isKC761Mode = false
    @Volatile private var btConnecting = false

    // BLE scan
    private var bleScanner: BluetoothLeScanner? = null
    private var bleScanActive = false
    private val BLE_SCAN_TIMEOUT_MS = 15000L
    @Volatile private var isScanning = false
    // Cíl aktuálního scanu — callback ignoruje ostatní typy zařízení
    enum class ScanTarget { RAYSID, RADIACODE, RADPRO, KC761, ALL }
    @Volatile private var bleScanTarget = ScanTarget.ALL
    // Pořadí scanu — timeout starého scanu nesmí zastavit nový
    @Volatile private var bleScanGen = 0

    // ── USB permission receiver (pro RadProManager callback) ──────────────────
    @Volatile private var radProUsbPending = false

    // ── Auto-connect: spustí se jednou při startu service ────────────────────
    @Volatile private var autoConnectDone = false
    // ── Debounce pro setBtDevice — poslední požadované jméno ─────────────────
    @Volatile private var pendingDeviceName = ""
    private val switchLock = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var disconnectRequested = false

    // ── Externí GNSS rover X20 (BT SPP) — běží nezávisle na detektoru ────────
    private var roverManager: RoverSppManager? = null

    // ── Znovupřipojení detektoru (v1.4.1) ────────────────────────────────────
    // Řídí ho služba, ne JS — funguje i se zhasnutým displejem.
    // Po neočekávaném odpojení uloženého zařízení: pokus po 12 s první 2 minuty,
    // pak po 30 s bez omezení. Ukončí ho jen připojení, ruční výběr zařízení,
    // Odpojit nebo ukončení služby.
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    @Volatile private var reconnectActive = false
    @Volatile private var reconnectStartMs = 0L
    private val reconnectAttemptRunning = java.util.concurrent.atomic.AtomicBoolean(false)
    private val RECONNECT_FAST_MS        = 12000L
    private val RECONNECT_SLOW_MS        = 30000L
    private val RECONNECT_FAST_PERIOD_MS = 2 * 60 * 1000L
    // BLE scan při reconnectu filtrovaný podle MAC posledního připojeného zařízení —
    // scan bez filtru Android při zhasnutém displeji nedoručuje
    @Volatile private var scanAddr: String? = null
    private val PREF_BLE_MAC = "ble_last_mac"     // formát "TYP|MAC", TYP = ScanTarget.name

    private val WAKELOCK_TIMEOUT_MS = 12 * 60 * 60 * 1000L
    private val WAKELOCK_RENEW_MS   = 60 * 60 * 1000L
    private val wakeLockRenew = object : Runnable {
        override fun run() {
            try { wakeLock?.acquire(WAKELOCK_TIMEOUT_MS) } catch (_: Exception) {}
            mainHandler.postDelayed(this, WAKELOCK_RENEW_MS)
        }
    }

    private val reconnectRunnable = Runnable { runReconnectAttempt() }

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
        startForegroundCompat("Připojování...")
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CurieFinder:WakeLock")
        // Bez počítání referencí — opakované acquire() jen obnoví timeout (obnova každou hodinu),
        // wakelock tak nevyprší, dokud služba běží
        wakeLock?.setReferenceCounted(false)
        wakeLock?.acquire(WAKELOCK_TIMEOUT_MS)
        mainHandler.postDelayed(wakeLockRenew, WAKELOCK_RENEW_MS)
        Log.d(TAG, "Service created, wakelock acquired")
        startRover()
    }

    // ── Foreground služba — typy podle udělených oprávnění ─────────────────
    // Android 14+: typ "location" bez oprávnění k poloze = SecurityException (pád).
    // "connectedDevice" má vždy splněnou podmínku díky CHANGE_NETWORK_STATE v manifestu.
    @Volatile private var fgsHasLocation = false
    @Volatile private var lastNotifStatus = "Připojování..."

    private fun hasLocationPermission(): Boolean =
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
        ContextCompat.checkSelfPermission(this, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED

    private fun startForegroundCompat(status: String) {
        val notif = buildNotification(status)
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            startForeground(NOTIF_ID, notif)
            return
        }
        val device = android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE
        val withLoc = hasLocationPermission()
        val types = if (withLoc) device or android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION else device
        try {
            startForeground(NOTIF_ID, notif, types)
            fgsHasLocation = withLoc
        } catch (e: Exception) {
            // Např. přidání typu location z pozadí — zůstat jen u connectedDevice
            Log.e(TAG, "startForeground(types=$types) selhal: ${e.message}")
            try { startForeground(NOTIF_ID, notif, device); fgsHasLocation = false }
            catch (e2: Exception) { Log.e(TAG, "startForeground(connectedDevice) selhal: ${e2.message}") }
        }
    }

    // ── Znovupřipojení — řízení ──────────────────────────────────────────────

    /** Uložené zařízení, ke kterému se má služba znovu připojovat (prázdné = žádné). */
    private fun savedDeviceName(): String =
        getSharedPreferences("curie_prefs", Context.MODE_PRIVATE).getString(PREF_BT_NAME, "") ?: ""

    /** RadPro jde jen přes USB — na připojení kabelu reaguje USB_DEVICE_ATTACHED, ne smyčka. */
    private fun isReconnectable(name: String): Boolean =
        name.isNotEmpty() && !isRadProHintName(name) && !name.contains("RadPro", ignoreCase = true)

    private fun startReconnect(reason: String) {
        val name = savedDeviceName()
        if (disconnectRequested || !isReconnectable(name)) {
            Log.d(TAG, "startReconnect: přeskočeno ($reason) name='$name' disconnectRequested=$disconnectRequested")
            return
        }
        if (reconnectActive) return
        reconnectActive = true
        reconnectStartMs = System.currentTimeMillis()
        Log.d(TAG, "Reconnect start ($reason) → $name")
        scheduleReconnectAttempt(RECONNECT_FAST_MS)
    }

    private fun stopReconnect(reason: String) {
        if (reconnectActive) Log.d(TAG, "Reconnect stop ($reason)")
        reconnectActive = false
        scanAddr = null
        mainHandler.removeCallbacks(reconnectRunnable)
    }

    private fun scheduleReconnectAttempt(delayMs: Long) {
        mainHandler.removeCallbacks(reconnectRunnable)
        if (reconnectActive) mainHandler.postDelayed(reconnectRunnable, delayMs)
    }

    private fun nextReconnectDelay(): Long =
        if (System.currentTimeMillis() - reconnectStartMs < RECONNECT_FAST_PERIOD_MS) RECONNECT_FAST_MS
        else RECONNECT_SLOW_MS

    private fun runReconnectAttempt() {
        if (!reconnectActive) return
        if (isConnectedAny()) { stopReconnect("už připojeno"); return }
        // Běží jiný pokus o připojení (start appky, ruční výběr) — zkusit později
        if (btConnecting || switchLock.get() || !reconnectAttemptRunning.compareAndSet(false, true)) {
            scheduleReconnectAttempt(nextReconnectDelay())
            return
        }
        val name = savedDeviceName()
        if (!isReconnectable(name)) {
            reconnectAttemptRunning.set(false)
            stopReconnect("žádné uložené zařízení")
            return
        }
        thread {
            btConnecting = true
            try {
                Log.d(TAG, "Reconnect pokus → $name")
                connectSavedDevice(name, reconnect = true)
            } catch (e: Exception) {
                Log.w(TAG, "Reconnect pokus chyba: ${e.message}")
            } finally {
                btConnecting = false
                reconnectAttemptRunning.set(false)
                scanAddr = null
                // Nepřipojeno → další pokus (po připojení onDeviceConnected reconnect ukončil)
                if (reconnectActive && !isConnectedAny()) scheduleReconnectAttempt(nextReconnectDelay())
            }
        }
    }

    /** Volá se ze všech onConnect callbacků detektorů. */
    private fun onDeviceConnected() {
        stopReconnect("připojeno")
    }

    /**
     * Neočekávaná ztráta spojení s detektorem (ne Odpojit, ne přepnutí zařízení).
     * Chybu předá JS (během běžícího reconnectu se další chyby nepředávají — viz broadcast())
     * a spustí znovupřipojení.
     */
    private fun onDeviceLost(reason: String) {
        autoConnectDone = false
        broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, reason) }
        updateNotification("Odpojeno")
        if (!disconnectRequested) startReconnect(reason)
    }

    /** Zapamatuje MAC připojeného BLE detektoru — reconnect pak skenuje s filtrem podle adresy. */
    private fun rememberBleMac(target: ScanTarget, device: BluetoothDevice) {
        try {
            getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
                .edit().putString(PREF_BLE_MAC, target.name + "|" + device.address).apply()
        } catch (_: Exception) {}
    }

    /** MAC uložená pro daný typ, nebo null. */
    private fun savedBleMac(target: ScanTarget): String? {
        val v = getSharedPreferences("curie_prefs", Context.MODE_PRIVATE).getString(PREF_BLE_MAC, "") ?: ""
        val parts = v.split("|")
        return if (parts.size == 2 && parts[0] == target.name && parts[1].isNotEmpty()) parts[1] else null
    }

    /** Spustí BLE scan — při reconnectu s filtrem podle MAC (doručuje i se zhasnutým displejem). */
    @SuppressLint("MissingPermission")
    private fun startScanWithOptionalFilter(target: ScanTarget, reconnect: Boolean) {
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        val mac = if (reconnect) savedBleMac(target) else null
        if (mac != null) {
            scanAddr = mac
            val filter = android.bluetooth.le.ScanFilter.Builder().setDeviceAddress(mac).build()
            Log.d(TAG, "BLE scan $target s filtrem MAC $mac")
            bleScanner?.startScan(listOf(filter), settings, bleScanCallback)
        } else {
            scanAddr = null
            bleScanner?.startScan(null, settings, bleScanCallback)
        }
    }

    private fun startRover() {
        if (roverManager != null) return
        roverManager = RoverSppManager(
            context = this,
            onFix = { f ->
                broadcast(BROADCAST_ROVER_FIX) {
                    putExtra(EXTRA_LAT, f.lat)
                    putExtra(EXTRA_LON, f.lon)
                    putExtra("hacc", f.hAcc)
                    putExtra("q", f.quality)
                    putExtra("valid", f.valid)
                    putExtra("speed", f.speed)
                    putExtra("course", f.course)
                    putExtra("moving", f.moving)
                    putExtra("tms", f.tMs)
                }
            },
            onState = { st ->
                broadcast(BROADCAST_ROVER_STATE) { putExtra(EXTRA_JSON, st.toString()) }
            }
        ).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val prefs = getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
        val killed = prefs.getBoolean("killed_by_swipe", false)
        val isFromApp = intent?.action == ACTION_CONNECT_BT || intent?.action == ACTION_CONNECT_USB

        if (isFromApp) {
            prefs.edit().putBoolean("killed_by_swipe", false).apply()
        } else if (killed) {
            Log.d(TAG, "Service restart prevented after swipe")
            stopSelf()
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_CONNECT_BT -> {
                Log.d(TAG, "ACTION_CONNECT_BT: btConnecting=$btConnecting isRaysidMode=$isRaysidMode isRadProMode=$isRadProMode readingActive=$readingActive isScanning=$isScanning radProUsbPending=$radProUsbPending autoConnectDone=$autoConnectDone reconnectActive=$reconnectActive")
                if (reconnectActive) {
                    // Znovupřipojení už běží — požadavek z appky jen urychlí další pokus
                    scheduleReconnectAttempt(0L)
                } else
                // Přijímáme jen první volání — spustí auto-connect sekvenci jednou za běh service
                if (!autoConnectDone && !btConnecting && !isRaysidMode && !isNusMode && !isRadProMode && !isRadiaCodeMode && !isKC761Mode && !readingActive && !radProUsbPending) {
                    autoConnectDone = true
                    btConnecting = true
                    thread { autoConnect() }
                }
            }
            UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                Log.d(TAG, "USB_DEVICE_ATTACHED — zkouším RadPro USB")
                if (!isRadProMode && !radProUsbPending) {
                    stopBleScan()
                    thread {
                        Thread.sleep(500)
                        if (tryConnectRadProUsb()) {
                            Log.d(TAG, "USB_DEVICE_ATTACHED: RadPro USB připojen")
                        }
                    }
                }
            }
            ACTION_CONNECT_USB  -> thread { connectUSB() }
            ACTION_DISCONNECT   -> thread { disconnect() }
            ACTION_START_GPS    -> startGps()
            ACTION_STOP_GPS     -> stopGps()
            ACTION_SET_BT_DEVICE -> {
                val name = intent.getStringExtra(EXTRA_BT_NAME) ?: return START_NOT_STICKY
                getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
                    .edit().putString(PREF_BT_NAME, name).apply()
                Log.d(TAG, "BT device set to: '$name'")
                // Ruční výběr zařízení ukončí běžící znovupřipojení
                stopReconnect("ruční výběr zařízení")
                if (name.isEmpty()) {
                    stopBleScan()
                    btConnecting = false
                    autoConnectDone = false
                    pendingDeviceName = ""
                    Log.d(TAG, "BT device cleared — going offline")
                } else {
                    // Uložit jako poslední požadavek — debounce zabrání duplicitním vláknům
                    pendingDeviceName = name
                    // Okamžitě zastavit scan + označit autoConnect jako hotový
                    // (aby případný connect() z JS nespustil nový autoConnect)
                    autoConnectDone = true
                    stopBleScan()
                    processPendingSwitch()
                }
            }
            ACTION_WIZ_SCAN_START -> {
                Log.d(TAG, "WIZ_SCAN_START")
                thread { startWizBleScan() }
            }
            ACTION_WIZ_SCAN_STOP -> {
                Log.d(TAG, "WIZ_SCAN_STOP")
                stopWizBleScan()
            }
            ACTION_ROVER_ENABLE -> {
                startRover()
                roverManager?.setEnabled(intent.getBooleanExtra(EXTRA_ENABLED, true))
            }
            ACTION_NTRIP_CONFIG -> {
                startRover()
                roverManager?.setNtripConfig(intent.getStringExtra(EXTRA_JSON) ?: "{}")
            }
            ACTION_STOP_SERVICE -> {
                // Odpojit v notifikaci: appka uloží log, služba skončí až po zápisu
                saveLogIfActive()
                mainHandler.postDelayed({
                    stopEverything()
                    stopSelf()
                }, SAVE_LOG_GRACE_MS)
            }
        }
        return START_NOT_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    // Čas na uložení logu appkou (JS → appendCSV → fronta zápisů) před ukončením služby.
    // Hlavní vlákno se neblokuje — broadcast se doručuje právě přes něj.
    private val SAVE_LOG_GRACE_MS = 1500L

    private fun saveLogIfActive() {
        broadcast(BROADCAST_SAVE_LOG)
    }

    private fun stopEverything() {
        disconnectRequested = true
        stopReconnect("ukončení služby")
        mainHandler.removeCallbacks(wakeLockRenew)
        readingActive = false
        radProUsbPending = false
        stopBleScan()
        raysidBle?.disconnect()
        raysidBle = null
        isRaysidMode = false
        isNusMode    = false
        nusBleManager?.disconnect()
        nusBleManager = null
        radProManager?.disconnect()
        radProManager = null
        isRadProMode = false
        radiaCodeManager?.disconnect()
        radiaCodeManager = null
        isRadiaCodeMode = false
        kc761Manager?.disconnect()
        kc761Manager = null
        isKC761Mode = false
        try { usbIoManager?.stop() } catch (_: Exception) {}
        usbIoManager = null
        try { usbPort?.close() } catch (_: Exception) {}
        usbPort = null
        try { btSocket?.close() } catch (_: Exception) {}
        btSocket = null
        stopGps()
        roverManager?.stop()
        roverManager = null
        try { if (wakeLock?.isHeld == true) wakeLock?.release() } catch (_: Exception) {}
        stopForeground(STOP_FOREGROUND_REMOVE)
        val nm = getSystemService(NotificationManager::class.java)
        nm.cancel(NOTIF_ID)
        // Zrušit všechny notifikace appky — odstraní badge na ikoně
        nm.cancelAll()
        Log.d(TAG, "Service stopped completely")
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        super.onTaskRemoved(rootIntent)
        Log.d(TAG, "Task removed – saving log and stopping")
        getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
            .edit().putBoolean("killed_by_swipe", true).apply()
        // Activity zapisuje log v onDestroy; tady jen čas na dokončení zápisu, pak konec procesu
        saveLogIfActive()
        mainHandler.postDelayed({
            stopEverything()
            stopSelf()
            android.os.Process.killProcess(android.os.Process.myPid())
        }, SAVE_LOG_GRACE_MS)
    }

    override fun onDestroy() {
        super.onDestroy()
        stopReconnect("onDestroy")
        mainHandler.removeCallbacks(wakeLockRenew)
        roverManager?.stop()
        roverManager = null
        Log.d(TAG, "Service destroyed")
    }

    // ── BLE Scan ─────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun stopBleScan() {
        isScanning = false
        if (bleScanActive) {
            bleScanActive = false
            try { bleScanner?.stopScan(bleScanCallback) } catch (_: Exception) {}
            try { bleScanner?.stopScan(radProScanCallback) } catch (_: Exception) {}
            bleScanner = null
            Log.d(TAG, "BLE scan stopped")
        }
    }

    // ── Wizard BLE scan — hledání nových zařízení ────────────────────────────
    @Volatile private var wizScanActive = false
    private var wizScanner: android.bluetooth.le.BluetoothLeScanner? = null
    private val wizSeenAddresses = mutableSetOf<String>()

    @SuppressLint("MissingPermission")
    private fun startWizBleScan() {
        if (wizScanActive) return
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        if (!adapter.isEnabled) return
        wizScanner = adapter.bluetoothLeScanner ?: return
        wizScanActive = true
        wizSeenAddresses.clear()
        Log.d(TAG, "WIZ BLE scan started")
        val settings = android.bluetooth.le.ScanSettings.Builder()
            .setScanMode(android.bluetooth.le.ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()
        wizScanner?.startScan(null, settings, wizScanCallback)
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            stopWizBleScan()
        }, 10000L)
    }

    @SuppressLint("MissingPermission")
    private fun stopWizBleScan() {
        if (!wizScanActive) return
        wizScanActive = false
        try { wizScanner?.stopScan(wizScanCallback) } catch (_: Exception) {}
        wizScanner = null
        Log.d(TAG, "WIZ BLE scan stopped")
    }

    @SuppressLint("MissingPermission")
    private val wizScanCallback = object : android.bluetooth.le.ScanCallback() {
        override fun onScanResult(callbackType: Int, result: android.bluetooth.le.ScanResult) {
            val device = result.device
            val name = device.name ?: result.scanRecord?.deviceName ?: return
            val addr = device.address
            if (addr in wizSeenAddresses) return
            wizSeenAddresses.add(addr)
            Log.d(TAG, "WIZ scan: name=$name addr=$addr rssi=${result.rssi}")
            broadcast(BROADCAST_WIZ_SCAN) {
                putExtra("wiz_name", name)
                putExtra("wiz_addr", addr)
                putExtra("wiz_rssi", result.rssi)
            }
        }
        override fun onScanFailed(errorCode: Int) {
            Log.e(TAG, "WIZ BLE scan failed: $errorCode")
            wizScanActive = false
        }
    }

    @SuppressLint("MissingPermission")
    private val bleScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: result.scanRecord?.deviceName
            Log.d(TAG, "BLE scan result: name=$name addr=${device.address} rssi=${result.rssi}")
            // Výsledky doručené po stopBleScan() (už se připojuje) — jinak druhé připojení
            if (!bleScanActive) return
            if (result.rssi <= -99) return

            // KC761 detekce: primárně podle jména, fallback podle service UUID 0x181A
            val isKC761BySvc = run {
                val target181A = android.os.ParcelUuid.fromString("0000181a-0000-1000-8000-00805f9b34fb")
                result.scanRecord?.serviceUuids?.contains(target181A) == true
            }

            val target = bleScanTarget
            // Reconnect se scanem filtrovaným podle MAC — výsledek nemusí nést jméno
            val byAddr = scanAddr != null && device.address.equals(scanAddr, ignoreCase = true)
            when {
                (isRaysidName(name) || (byAddr && target == ScanTarget.RAYSID)) && (target == ScanTarget.RAYSID || target == ScanTarget.ALL) -> {
                    Log.d(TAG, "Raysid found: $name ${device.address} (byAddr=$byAddr)")
                    stopBleScan()
                    connectRaysid(device, name ?: "Raysid")
                }
                (isRadiaCodeName(name) || (byAddr && target == ScanTarget.RADIACODE)) && (target == ScanTarget.RADIACODE || target == ScanTarget.ALL) -> {
                    Log.d(TAG, "RadiaCode found: $name ${device.address} (byAddr=$byAddr)")
                    stopBleScan()
                    connectRadiaCode(device, name ?: "RadiaCode")
                }
                isRadProHintName(name) && (target == ScanTarget.RADPRO || target == ScanTarget.ALL) -> {
                    Log.d(TAG, "RadPro hint found: $name ${device.address}")
                    stopBleScan()
                    connectRadPro(device, name ?: "RadPro")
                }
                (isKC761Name(name) || isKC761BySvc || (byAddr && target == ScanTarget.KC761)) && (target == ScanTarget.KC761 || target == ScanTarget.ALL) -> {
                    val devName = name ?: "KC761"
                    Log.d(TAG, "KC761 found: $devName ${device.address} (bySvc=$isKC761BySvc)")
                    stopBleScan()
                    connectKC761(device, devName)
                }
            }
        }

        override fun onScanFailed(errorCode: Int) {
            bleScanActive = false
            Log.e(TAG, "BLE scan failed errorCode=$errorCode")
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BLE scan selhal ($errorCode)") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectRaysid(device: BluetoothDevice, name: String) {
        Log.d(TAG, "connectRaysid: $name ${device.address}")
        // Předchozí manager (neúspěšný pokus) uzavřít — jinak zůstává otevřený GATT klient
        try { raysidBle?.disconnect() } catch (_: Exception) {}
        isRaysidMode = true
        raysidBle = RaysidBleManager(
            context      = this,
            onLine       = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect    = {
                onDeviceConnected()
                rememberBleMac(ScanTarget.RAYSID, device)
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "BLE"); putExtra(EXTRA_DEVICE_NAME, name) }
                updateNotification("$name připojen")
                android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
            },
            onDisconnect = { reason ->
                isRaysidMode = false
                raysidBle = null
                onDeviceLost(reason)
            }
        )
        raysidBle!!.connect(device)
    }

    @SuppressLint("MissingPermission")
    private fun connectRadiaCode(device: BluetoothDevice, name: String) {
        Log.d(TAG, "connectRadiaCode: $name ${device.address}")
        try { radiaCodeManager?.disconnect() } catch (_: Exception) {}
        isRadiaCodeMode = true
        radiaCodeManager = RadiaCodeManager(
            context      = this,
            onLine       = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect    = {
                onDeviceConnected()
                rememberBleMac(ScanTarget.RADIACODE, device)
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "BLE"); putExtra(EXTRA_DEVICE_NAME, name) }
                updateNotification("$name připojen")
                android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
            },
            onDisconnect = { reason ->
                isRadiaCodeMode = false
                radiaCodeManager = null
                onDeviceLost(reason)
            }
        )
        radiaCodeManager!!.connect(device)
    }

    // ── RadPro USB připojení ──────────────────────────────────────────────────

    private fun startBleScanForRadPro() {
        if (isRadProMode) { Log.d(TAG, "startBleScanForRadPro: already connected, ignored"); return }

        // RadPro/Bosean jde jen přes USB kabel — BT verze u tohoto zařízení není.
        // Zkusit opakovaně (~5s) — enumerace USB zařízení po zapojení kabelu může chvíli trvat,
        // jeden okamžitý pokus to často mine.
        for (attempt in 1..10) {
            if (tryConnectRadProUsb()) {
                Log.d(TAG, "RadPro USB found (pokus $attempt)")
                return
            }
            if (attempt < 10) Thread.sleep(500)
        }
        Log.d(TAG, "RadPro USB not found after retries")
        broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "RadPro USB nenalezeno") }
    }

    /**
     * Zkusí najít FNIRSI GC-01 na USB.
     * Pokud zařízení nalezeno (i bez permission) → vrátí true a spustí USB flow.
     * Pokud zařízení není → vrátí false → volající spustí BLE scan.
     */
    private fun tryConnectRadProUsb(): Boolean {
        val usbMgr = getSystemService(Context.USB_SERVICE) as UsbManager
        if (usbMgr.deviceList.isEmpty()) {
            Log.d(TAG, "USB diag: system nevidí žádné USB zařízení")
        } else {
            for (d in usbMgr.deviceList.values) {
                val ifaces = (0 until d.interfaceCount).joinToString(",") { i -> d.getInterface(i).interfaceClass.toString() }
                Log.d(TAG, "USB diag: name=${d.deviceName} product=${d.productName} VID=0x${d.vendorId.toString(16)} PID=0x${d.productId.toString(16)} ifaceClasses=[$ifaces]")
            }
        }
        // Použít UsbSerialProber (stejná knihovna jako u obecného USB) — rozpozná CDC-ACM
        // a běžné čipy (CH340, CP210x, FTDI, PL2303) mnohem šíře než ruční seznam VID.
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbMgr)
        val device = drivers.firstOrNull()?.device ?: usbMgr.deviceList.values.firstOrNull { isRadProUsbDevice(it) }
        if (device == null) {
            Log.d(TAG, "tryConnectRadProUsb: no USB device found")
            return false
        }
        Log.d(TAG, "tryConnectRadProUsb: found ${device.productName} VID=${device.vendorId}")
        connectRadProUsb()
        return true
    }

    private fun isRadProUsbDevice(device: UsbDevice): Boolean {
        if (device.vendorId !in RADPRO_USB_VIDS) return false
        for (i in 0 until device.interfaceCount) {
            val iface = device.getInterface(i)
            if (iface.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_CDC_DATA ||
                iface.interfaceClass == android.hardware.usb.UsbConstants.USB_CLASS_COMM) return true
        }
        return false
    }

    @SuppressLint("MissingPermission")
    private val radProScanCallback = object : ScanCallback() {
        override fun onScanResult(callbackType: Int, result: ScanResult) {
            val device = result.device
            val name = device.name ?: result.scanRecord?.deviceName
            Log.d(TAG, "RadPro scan: name=$name addr=${device.address} rssi=${result.rssi}")
            if (!bleScanActive) return
            if (isRadProHintName(name) && result.rssi > -99) {
                Log.d(TAG, "RadPro hint device found: $name")
                stopBleScan()
                connectRadPro(device, name ?: "RadPro")
            }
        }
        override fun onScanFailed(errorCode: Int) {
            bleScanActive = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "RadPro BLE scan selhal ($errorCode)") }
        }
    }

    @SuppressLint("MissingPermission")
    private fun connectRadPro(device: BluetoothDevice, name: String) {
        Log.d(TAG, "connectRadPro BLE: $name ${device.address}")
        // isRadProMode se nastaví true až v onConnect callbacku
        radProManager = RadProManager(
            context      = this,
            onLine       = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect    = { transport ->
                isRadProMode = true
                onDeviceConnected()
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, transport); putExtra(EXTRA_DEVICE_NAME, name) }
                updateNotification("$name připojen ($transport)")
                android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
            },
            onDisconnect = { reason ->
                isRadProMode = false
                radProUsbPending = false
                radProManager = null
                autoConnectDone = false
                broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, reason) }
                updateNotification("Odpojeno")
            }
        )
        radProManager!!.connectBle(device)
    }

    private fun connectRadProUsb() {
        Log.d(TAG, "connectRadProUsb — spouštím RadProManager.connectUsb()")
        radProUsbPending = true
        // isRadProMode se nastaví true až v onConnect callbacku
        radProManager = RadProManager(
            context      = this,
            onLine       = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect    = { transport ->
                radProUsbPending = false
                isRadProMode = true
                onDeviceConnected()
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, transport) }
                updateNotification("FNIRSI připojen ($transport)")
                android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
                Log.d(TAG, "RadPro USB connected OK, transport=$transport")
            },
            onDisconnect = { reason ->
                radProUsbPending = false
                isRadProMode = false
                radProManager = null
                Log.d(TAG, "RadPro USB disconnected: $reason")
                // Po USB timeoutu zkusit znovu připojit
                val isTimeout = reason.contains("Timeout", ignoreCase = true)
                if (isTimeout) {
                    Log.d(TAG, "RadPro USB timeout — auto-reconnect za 2s")
                    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                        if (!isRadProMode && !radProUsbPending) {
                            Log.d(TAG, "RadPro USB auto-reconnect")
                            connectRadProUsb()
                        }
                    }, 2000)
                } else {
                    broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, reason) }
                    updateNotification("Odpojeno")
                }
            }
        )
        radProManager!!.connectUsb()
    }

    // ── SPP (klasický BT) ─────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun connectNusBle(savedName: String) {
        // Formát: "BLE:jméno:MAC" kde MAC = XX:XX:XX:XX:XX:XX
        val withoutPrefix = savedName.removePrefix("BLE:")
        // Najít MAC — posledních 17 znaků pokud odpovídá formátu XX:XX:XX:XX:XX:XX
        val macRegex = Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}$")
        val macMatch = macRegex.find(withoutPrefix)
        val mac  = macMatch?.value ?: ""
        val name = if (mac.isNotEmpty()) withoutPrefix.removeSuffix(":$mac") else withoutPrefix
        Log.d(TAG, "connectNusBle: name=$name mac=$mac")
        val adapter = BluetoothAdapter.getDefaultAdapter() ?: return
        // Najít zařízení podle MAC nebo jména v bonded
        val device = if (mac.isNotEmpty()) {
            try { adapter.getRemoteDevice(mac) } catch (_: Exception) { null }
        } else {
            adapter.bondedDevices?.firstOrNull { it.name == name }
        }
        if (device == null) {
            Log.e(TAG, "NUS device not found: $name $mac")
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "NUS zařízení $name nenalezeno") }
            return
        }
        nusBleManager = NusBleManager(
            context = this,
            onLine = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect = {
                isNusMode = true
                onDeviceConnected()
                Log.d(TAG, "NUS connected: $name")
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "NUS"); putExtra(EXTRA_DEVICE_NAME, name) }
                updateNotification("NUS: $name")
            },
            onDisconnect = { reason ->
                isNusMode = false
                nusBleManager = null
                Log.d(TAG, "NUS disconnected: $reason")
                if (disconnectRequested) {
                    // Záměrné odpojení uživatelem — DISCONNECTED už poslal disconnect()
                    autoConnectDone = false
                    updateNotification("Odpojeno")
                } else {
                    // Krátké výpadky řeší NusBleManager sám; sem se dostane až po vzdání
                    // nebo po čistém odpojení ze strany zařízení → znovupřipojení ve službě
                    onDeviceLost(reason)
                }
            }
        )
        nusBleManager!!.connect(device)
    }

    // ── Nová logika připojení ─────────────────────────────────────────────────

    /**
     * Přepnutí na ručně vybrané zařízení (pendingDeviceName).
     * Jedno přepínací vlákno najednou; výběr, který přijde během připojování, se nezahodí —
     * přerušené připojení (isSwitchRequested) skončí a vlákno pokračuje s novým výběrem.
     * SPP čtení běží ve vlastním vlákně, takže přepínací vlákno po připojení hned končí.
     */
    private fun processPendingSwitch() {
        if (!switchLock.compareAndSet(false, true)) {
            Log.d(TAG, "BT device switch pending — převezme běžící přepínací vlákno: $pendingDeviceName")
            return
        }
        thread {
            try {
                while (true) {
                    Thread.sleep(150)
                    val target = pendingDeviceName
                    if (target.isEmpty()) break
                    // Reset pending ihned po přečtení — uvolní isSwitchRequested pro toto vlákno
                    pendingDeviceName = ""
                    Log.d(TAG, "BT device switch → $target")
                    stopCurrentConnection()
                    btConnecting = true
                    var ok = false
                    try { ok = connectSavedDevice(target) }
                    catch (e: Exception) { Log.w(TAG, "BT device switch chyba: ${e.message}") }
                    finally { btConnecting = false }
                    // Mezitím vybráno jiné zařízení → další kolo
                    if (pendingDeviceName.isNotEmpty()) continue
                    // Vybrané zařízení se nepřipojilo (vypnuté / z dosahu) → zkoušet dál na pozadí
                    if (!ok && !isConnectedAny()) startReconnect("vybrané zařízení nenalezeno")
                    break
                }
            } finally {
                switchLock.set(false)
            }
            // Výběr, který přišel těsně před uvolněním zámku
            if (pendingDeviceName.isNotEmpty()) processPendingSwitch()
        }
    }

    /**
     * Zastaví aktuální BT/BLE spojení bez broadcastu — interní použití před přepnutím zařízení.
     */
    private fun stopCurrentConnection() {
        readingActive = false
        isRaysidMode = false
        isNusMode = false
        isRadProMode = false
        radProUsbPending = false
        try { raysidBle?.disconnect() } catch (_: Exception) {}
        raysidBle = null
        try { nusBleManager?.disconnect() } catch (_: Exception) {}
        nusBleManager = null
        try { radProManager?.disconnect() } catch (_: Exception) {}
        radProManager = null
        try { radiaCodeManager?.disconnect() } catch (_: Exception) {}
        radiaCodeManager = null
        isRadiaCodeMode = false
        try { kc761Manager?.disconnect() } catch (_: Exception) {}
        kc761Manager = null
        isKC761Mode = false
        try { btSocket?.close() } catch (_: Exception) {}
        btSocket = null
    }

    /**
     * Auto-connect při startu aplikace:
     * 1. Zkus poslední uložené zařízení
     * 2. Selže → tiše projdi všechna spárovaná (SPP) + BLE scan paralelně
     * 3. Vše selže → zobraz wizard
     */
    private fun autoConnect() {
        try {
            val prefs = getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
            val savedName = prefs.getString(PREF_BT_NAME, null)
            Log.d(TAG, "autoConnect: savedName=$savedName")

            // 1. Zkus poslední uložené zařízení
            if (!savedName.isNullOrEmpty()) {
                if (isSwitchRequested(savedName)) { Log.d(TAG, "autoConnect: switch before saved device"); return }
                val ok = connectSavedDevice(savedName)
                if (ok) return
                if (isSwitchRequested(savedName)) { Log.d(TAG, "autoConnect: switch after saved device failed"); return }
                Log.d(TAG, "autoConnect: saved device failed")
            }

            if (isConnectedAny()) return

            // 2. Uložené zařízení se nepřipojilo (vypnuté / z dosahu) → zkoušet dál na pozadí,
            //    průvodce se NEotevírá. Průvodce jen když žádné uložené zařízení není.
            if (!savedName.isNullOrEmpty()) {
                if (isReconnectable(savedName)) {
                    Log.d(TAG, "autoConnect: saved device failed → reconnect")
                    startReconnect("start appky, zařízení nenalezeno")
                    return
                }
                // RadPro (USB) — chování beze změny: průvodce
            }
            // NESPOUŠTÍME tiché zkoušení jiných SPP zařízení — uživatel musí vybrat sám
            Log.d(TAG, "autoConnect: no saved device or connect failed → wizard")
            showWizard()
        } finally {
            btConnecting = false
        }
    }

    private fun isConnectedAny(): Boolean =
        isRaysidMode || isNusMode || isRadProMode || isRadiaCodeMode || isKC761Mode || readingActive

    /**
     * Vrátí true pokud uživatel mezitím vybral JINÉ zařízení než currentName.
     * Vždy předávat currentName — nikdy nevolat bez parametru.
     */
    private fun isSwitchRequested(currentName: String): Boolean {
        val pending = pendingDeviceName
        // Přerušit pouze pokud pending není prázdný A liší se od aktuálního cíle
        return pending.isNotEmpty() && pending != currentName
    }

    /**
     * Připojí konkrétně uložené zařízení podle jména.
     * Vrací true pokud připojení proběhlo (nebo bylo zahájeno — BLE).
     */
    @SuppressLint("MissingPermission")
    private fun connectSavedDevice(savedName: String, reconnect: Boolean = false): Boolean {
        Log.d(TAG, "connectSavedDevice: $savedName reconnect=$reconnect")
        disconnectRequested = false

        // Pokud je uloženo jako BLE:jméno:mac (starý formát z WIZ scanu),
        // extrahovat jméno a zkontrolovat zda nejde o naše zařízení se vlastním managerem
        val effectiveName = if (savedName.startsWith("BLE:")) {
            val withoutPrefix = savedName.removePrefix("BLE:")
            // BLE:jméno:MAC — MAC je posledních 17 znaků (xx:xx:xx:xx:xx:xx)
            val mac = if (withoutPrefix.length > 17 && withoutPrefix[withoutPrefix.length - 18] == ':')
                withoutPrefix.takeLast(17) else ""
            if (mac.isNotEmpty()) withoutPrefix.dropLast(18) else withoutPrefix
        } else savedName

        if (savedName.startsWith("BLE:")) {
            // Přesměrovat naše zařízení do správného manageru i když jsou uložena se starým BLE: prefixem
            if (isRaysidName(effectiveName)) {
                Log.d(TAG, "connectSavedDevice: BLE: prefix → Raysid redirect")
                return connectSavedDevice(effectiveName, reconnect)
            }
            if (isRadiaCodeName(effectiveName)) {
                Log.d(TAG, "connectSavedDevice: BLE: prefix → RadiaCode redirect")
                return connectSavedDevice(effectiveName, reconnect)
            }
            if (isKC761Name(effectiveName)) {
                Log.d(TAG, "connectSavedDevice: BLE: prefix → KC761 redirect")
                return connectSavedDevice(effectiveName, reconnect)
            }
            // Ostatní BLE zařízení → NusBleManager
            Log.d(TAG, "connectSavedDevice: BLE NUS → $savedName")
            connectNusBle(savedName)
            val deadline = System.currentTimeMillis() + 12000L
            while (System.currentTimeMillis() < deadline) {
                if (disconnectRequested) { Log.d(TAG, "connectSavedDevice: NUS cancelled by disconnect"); stopBleScan(); return false }
                if (isSwitchRequested(savedName)) { Log.d(TAG, "connectSavedDevice: NUS cancelled by switch"); stopBleScan(); return false }
                if (isNusMode) return true
                Thread.sleep(300)
            }
            Log.d(TAG, "connectSavedDevice: NUS timeout")
            nusBleManager?.disconnect()
            nusBleManager = null
            return false
        }

        if (isRaysidName(savedName) || savedName == "Hledat Raysid BLE" || savedName == "⚡ Hledat Raysid BLE") {
            Log.d(TAG, "connectSavedDevice: Raysid BLE scan")
            startBleScanRaysid(reconnect)
            val deadline = System.currentTimeMillis() + BLE_SCAN_TIMEOUT_MS + 1000L
            while (System.currentTimeMillis() < deadline) {
                if (disconnectRequested) { Log.d(TAG, "connectSavedDevice: Raysid cancelled by disconnect"); stopBleScan(); return false }
                if (isSwitchRequested(savedName)) { Log.d(TAG, "connectSavedDevice: Raysid cancelled by switch"); stopBleScan(); return false }
                if (isRaysidMode) return true
                Thread.sleep(300)
            }
            Log.d(TAG, "connectSavedDevice: Raysid timeout")
            stopBleScan()
            return false
        }

        if (isRadiaCodeName(savedName) || savedName == "⚡ Hledat RadiaCode BLE") {
            Log.d(TAG, "connectSavedDevice: RadiaCode BLE scan")
            startBleScanRadiaCode(reconnect)
            val deadline = System.currentTimeMillis() + BLE_SCAN_TIMEOUT_MS + 1000L
            while (System.currentTimeMillis() < deadline) {
                if (disconnectRequested) { Log.d(TAG, "connectSavedDevice: RadiaCode cancelled by disconnect"); stopBleScan(); return false }
                if (isSwitchRequested(savedName)) { Log.d(TAG, "connectSavedDevice: RadiaCode cancelled by switch"); stopBleScan(); return false }
                if (isRadiaCodeMode) return true
                Thread.sleep(300)
            }
            Log.d(TAG, "connectSavedDevice: RadiaCode timeout")
            stopBleScan()
            return false
        }

        if (isRadProHintName(savedName) || savedName == "Hledat RadPro BLE/USB" || savedName == "Hledat RadPro BLE" || savedName == "⚡ Hledat RadPro BLE/USB" || savedName == "⚡ Hledat RadPro BLE") {
            Log.d(TAG, "connectSavedDevice: RadPro USB")
            startBleScanForRadPro()
            // startBleScanForRadPro() už blokuje ~5s během USB retry smyčky —
            // tady jen čekáme na dokončení USB handshake (RadProManager init sekvence)
            val deadline = System.currentTimeMillis() + 8000L
            while (System.currentTimeMillis() < deadline) {
                if (disconnectRequested) { Log.d(TAG, "connectSavedDevice: RadPro cancelled by disconnect"); return false }
                if (isSwitchRequested(savedName)) { Log.d(TAG, "connectSavedDevice: RadPro cancelled by switch"); return false }
                if (isRadProMode) return true
                Thread.sleep(300)
            }
            Log.d(TAG, "connectSavedDevice: RadPro USB timeout")
            return false
        }

        if (isKC761Name(savedName) || savedName == "Hledat KC761 BLE" || savedName == "⚡ Hledat KC761 BLE") {
            Log.d(TAG, "connectSavedDevice: KC761 BLE scan")
            startBleScanKC761(reconnect)
            val deadline = System.currentTimeMillis() + BLE_SCAN_TIMEOUT_MS + 1000L
            while (System.currentTimeMillis() < deadline) {
                if (disconnectRequested) { Log.d(TAG, "connectSavedDevice: KC761 cancelled by disconnect"); stopBleScan(); return false }
                if (isSwitchRequested(savedName)) { Log.d(TAG, "connectSavedDevice: KC761 cancelled by switch"); stopBleScan(); return false }
                if (isKC761Mode) return true
                Thread.sleep(300)
            }
            Log.d(TAG, "connectSavedDevice: KC761 timeout")
            stopBleScan()
            return false
        }

        // SPP
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
        val device = adapter?.bondedDevices?.firstOrNull { it.name == savedName }
        if (device == null) {
            Log.d(TAG, "connectSavedDevice: SPP device not found: $savedName")
            return false
        }
        val ok = trySppConnect(device)
        if (ok) {
            // Ještě jednou zkontrolovat — přepnutí mohlo přijít během posledního pokusu
            if (isSwitchRequested(savedName)) {
                Log.d(TAG, "connectSavedDevice: switch after connect — closing $savedName")
                try { btSocket?.close() } catch (_: Exception) {}
                btSocket = null
                return false
            }
            onDeviceConnected()
            broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "BT"); putExtra(EXTRA_DEVICE_NAME, savedName) }
            updateNotification("$savedName připojen")
            android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
            // Čtení ve vlastním vlákně — volající (start appky, přepnutí, reconnect) se hned vrátí
            // a nedrží switchLock / btConnecting po celou dobu spojení
            readingActive = true
            thread(name = "CurieSppRead") { startSppReadLoop() }
        }
        return ok
    }

    /**
     * Pokusí se připojit SPP socket — 3 pokusy, vrací true při úspěchu.
     * Nespouští read loop — volající to udělá sám.
     */
    @SuppressLint("MissingPermission")
    private fun trySppConnect(device: android.bluetooth.BluetoothDevice): Boolean {
        try { android.bluetooth.BluetoothAdapter.getDefaultAdapter()?.cancelDiscovery() } catch (_: Exception) {}
        val uuid = java.util.UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        for (attempt in 1..3) {
            // Přerušit pokud uživatel mezitím vybral jiné zařízení, nebo si vyžádal odpojení
            if (isSwitchRequested(device.name ?: "") || disconnectRequested) {
                Log.d(TAG, "trySppConnect: switch/disconnect requested — aborting ${device.name}")
                return false
            }
            var socket: BluetoothSocket? = null
            try {
                socket = if (attempt <= 2)
                    device.createRfcommSocketToServiceRecord(uuid)
                else
                    device.createInsecureRfcommSocketToServiceRecord(uuid)
                socket.connect()
                btSocket = socket
                Log.d(TAG, "SPP connected: ${device.name} attempt $attempt")
                return true
            } catch (e: Exception) {
                Log.w(TAG, "SPP attempt $attempt failed: ${e.message}")
                try { socket?.close() } catch (_: Exception) {}
                if (attempt < 3) Thread.sleep(300)
            }
        }
        return false
    }

    /**
     * Spustí read loop pro aktuální btSocket. Blokuje vlákno dokud je spojení aktivní.
     */
    @SuppressLint("MissingPermission")
    private fun startSppReadLoop() {
        lastRssiUpdate = 0L
        lastPktMs = 0L
        pktCount = 0
        readingActive = true
        var validPktCount = 0   // počet platných paketů od připojení
        var lostReason = "Chyba BT"
        // Socket této smyčky — při přepnutí zařízení může btSocket mezitím ukazovat na nové spojení
        val sock = btSocket ?: run { readingActive = false; return }
        try {
            val input = sock.inputStream
            val btSb = StringBuilder()
            while (readingActive) {
                val b = input.read()
                if (b == -1) break
                if (b == '\n'.code) {
                    val line = btSb.toString().trim()
                    btSb.clear()
                    if (line.isNotEmpty()) Log.d(TAG, "BT RX: $line")
                    if (line.contains("CPS=")) {
                        val now = System.currentTimeMillis()
                        // Každý řádek s CPS= se předá dál — žádné zahazování podle intervalu.
                        // Detektor v2.5 posílá 5× za sekundu; SPP může doručit dva řádky
                        // těsně za sebou (bufferování), oba jsou platné vzorky.
                        run {
                            pktCount++
                            validPktCount++
                            lastPktMs = now
                            // Po 10 platných paketech — zařízení ověřeno, uložit do prefs
                            if (validPktCount == 10) {
                                val devName = btSocket?.remoteDevice?.name ?: ""
                                if (devName.isNotEmpty()) {
                                    getSharedPreferences("curie_prefs", Context.MODE_PRIVATE)
                                        .edit().putString(PREF_BT_NAME, devName).apply()
                                    Log.d(TAG, "SPP device verified and saved: $devName")
                                }
                            }
                            // VBAT posílat max 1× za 5.5s — odfiltrovat z řádku jinak
                            val sendLine = if (now - lastVbatUpdate >= VBAT_INTERVAL_MS) {
                                lastVbatUpdate = now
                                line
                            } else {
                                line.replace(Regex("""\s*VBAT=\d+mV"""), "")
                            }
                            broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, sendLine) }
                            sendRssiIfNeeded()
                        }
                    }
                } else {
                    btSb.append(b.toChar())
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "BT read error: ${e.message}")
            lostReason = e.message?.replace("'", "") ?: "Chyba BT"
        }
        // readingActive je stále true → spojení spadlo samo (výpadek / mimo dosah).
        // false → ukončili jsme ho my (Odpojit, přepnutí zařízení, ukončení služby).
        val current = btSocket === sock
        val lost = readingActive && current
        if (current) {
            readingActive = false
            btSocket = null
        }
        try { sock.close() } catch (_: Exception) {}
        if (!current) return   // mezitím vzniklo nové spojení — nic dalšího nehlásit
        autoConnectDone = false
        if (lost) {
            onDeviceLost(lostReason)
        } else {
            updateNotification("Odpojeno")
        }
    }

    /**
     * Spustí BLE scan jen pro Raysid.
     */
    @SuppressLint("MissingPermission")
    private fun startBleScanRaysid(reconnect: Boolean = false) {
        if (isScanning || isRaysidMode) return
        bleScanTarget = ScanTarget.RAYSID
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT nepodporovan") }; return
        }
        if (!adapter.isEnabled) { broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT vypnuto") }; return }
        bleScanner = adapter.bluetoothLeScanner ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BLE scanner nedostupny") }; return
        }
        isScanning = true
        bleScanActive = true
        updateNotification("Hledám Raysid BLE...")
        Log.d(TAG, "BLE scan Raysid started")
        startScanWithOptionalFilter(ScanTarget.RAYSID, reconnect)
        val gen = ++bleScanGen
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (bleScanActive && gen == bleScanGen) { stopBleScan(); Log.d(TAG, "BLE scan Raysid timeout") }
        }, BLE_SCAN_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanRadiaCode(reconnect: Boolean = false) {
        bleScanTarget = ScanTarget.RADIACODE
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT nepodporovan") }; return
        }
        if (!adapter.isEnabled) { broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT vypnuto") }; return }
        bleScanner = adapter.bluetoothLeScanner ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BLE scanner nedostupny") }; return
        }
        isScanning = true
        bleScanActive = true
        updateNotification("Hledám RadiaCode BLE...")
        Log.d(TAG, "BLE scan RadiaCode started")
        startScanWithOptionalFilter(ScanTarget.RADIACODE, reconnect)
        val gen = ++bleScanGen
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (bleScanActive && gen == bleScanGen) { stopBleScan(); Log.d(TAG, "BLE scan RadiaCode timeout") }
        }, BLE_SCAN_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun startBleScanKC761(reconnect: Boolean = false) {
        if (isScanning || isKC761Mode) return
        bleScanTarget = ScanTarget.KC761
        val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter() ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT nepodporovan") }; return
        }
        if (!adapter.isEnabled) { broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT vypnuto") }; return }
        bleScanner = adapter.bluetoothLeScanner ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BLE scanner nedostupny") }; return
        }
        isScanning = true
        bleScanActive = true
        updateNotification("Hledám KC761 BLE...")
        Log.d(TAG, "BLE scan KC761 started")
        startScanWithOptionalFilter(ScanTarget.KC761, reconnect)
        val gen = ++bleScanGen
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            if (bleScanActive && gen == bleScanGen) {
                stopBleScan()
                Log.d(TAG, "BLE scan KC761 timeout")
                broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "KC761 nenalezeno (timeout)") }
            }
        }, BLE_SCAN_TIMEOUT_MS)
    }

    @SuppressLint("MissingPermission")
    private fun connectKC761(device: android.bluetooth.BluetoothDevice, name: String) {
        Log.d(TAG, "connectKC761: $name ${device.address}")
        try { kc761Manager?.disconnect() } catch (_: Exception) {}
        isKC761Mode = true
        kc761Manager = KC761BleManager(
            context      = this,
            onLine       = { line ->
                broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
            },
            onConnect    = {
                onDeviceConnected()
                rememberBleMac(ScanTarget.KC761, device)
                broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "BLE"); putExtra(EXTRA_DEVICE_NAME, name) }
                updateNotification("$name připojen")
                android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
            },
            onDisconnect = { reason ->
                isKC761Mode = false
                kc761Manager = null
                onDeviceLost(reason)
            }
        )
        kc761Manager!!.connect(device)
    }

    @SuppressLint("MissingPermission")
    private fun showWizard() {
        val bonded = try {
            val adapter = android.bluetooth.BluetoothAdapter.getDefaultAdapter()
            adapter?.bondedDevices?.map { it.name }
                ?.filter { !(it ?: "").startsWith(RoverSppManager.NAME_PREFIX, ignoreCase = true) }
                ?: emptyList()
        } catch (_: Exception) { emptyList() }
        broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "BT_SELECT:" + bonded.joinToString("|")) }
    }

    @SuppressLint("MissingPermission")
    private fun readBtRssi(): Int? {
        val socket = btSocket ?: return null
        return try {
            val method = socket.javaClass.getDeclaredMethod("getRssi")
            method.isAccessible = true
            (method.invoke(socket) as? Int)
        } catch (_: Exception) {
            try {
                val field = socket.javaClass.getDeclaredField("mSocket")
                field.isAccessible = true
                val nativeSocket = field.get(socket)
                val method = nativeSocket?.javaClass?.getDeclaredMethod("getRssi")
                method?.isAccessible = true
                method?.invoke(nativeSocket) as? Int
            } catch (_: Exception) { null }
        }
    }

    private fun sendRssiIfNeeded() {
        val now = System.currentTimeMillis()
        if (now - lastRssiUpdate < RSSI_INTERVAL_MS) return
        lastRssiUpdate = now
        val rssi = readBtRssi()
        if (rssi != null) {
            broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, "RSSI=$rssi") }
        }
    }

    // ── USB (klasický UsbSerial — pro jiná zařízení, ne RadPro) ──────────────

    private fun connectUSB() {
        val usbManager = getSystemService(Context.USB_SERVICE) as android.hardware.usb.UsbManager
        val drivers = UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)
        if (drivers.isEmpty()) {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "USB zarizeni nenalezeno") }
            return
        }
        val connection = usbManager.openDevice(drivers[0].device) ?: run {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "Nelze otevrit USB") }
            return
        }
        val port = drivers[0].ports[0]
        try {
            port.open(connection)
            port.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
        } catch (e: Exception) {
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, e.message?.replace("'", "") ?: "USB chyba") }
            return
        }
        usbPort = port
        sb.clear()
        val ioManager = SerialInputOutputManager(port, this)
        usbIoManager = ioManager
        ioManager.start()
        broadcast(BROADCAST_CONNECTED) { putExtra(EXTRA_TYPE, "USB") }
        updateNotification("USB připojeno")
        android.os.Handler(android.os.Looper.getMainLooper()).post { startGps() }
    }

    override fun onNewData(data: ByteArray) {
        if (isRadProMode) return  // RadProManager zpracovává data sám
        for (b in data) {
            val ch = b.toInt() and 0xFF
            if (ch == '\n'.code) {
                val line = sb.toString().trim()
                sb.clear()
                if (line.contains("CPS=")) {
                    val now = System.currentTimeMillis()
                    pktCount++
                    lastPktMs = now
                    broadcast(BROADCAST_DATA) { putExtra(EXTRA_DATA, line) }
                }
            } else if (ch >= 32) sb.append(ch.toChar())
        }
    }

    override fun onRunError(e: Exception) {
        broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "USB preruseno") }
        updateNotification("USB přerušeno")
    }

    private fun disconnect() {
        disconnectRequested = true
        stopReconnect("Odpojit")
        autoConnectDone = false
        if (isNusMode || nusBleManager != null) {
            // NUS (BLE UART) — dřív se tu neodpojoval, Odpojit nic neudělalo
            stopBleScan()
            try { nusBleManager?.disconnect() } catch (_: Exception) {}
            nusBleManager = null
            isNusMode = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
            updateNotification("Odpojeno")
            return
        }
        if (isRaysidMode) {
            stopBleScan()
            raysidBle?.disconnect()
            raysidBle = null
            isRaysidMode = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
            updateNotification("Odpojeno")
            return
        }
        if (isRadiaCodeMode) {
            stopBleScan()
            radiaCodeManager?.disconnect()
            radiaCodeManager = null
            isRadiaCodeMode = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
            updateNotification("Odpojeno")
            return
        }
        if (isKC761Mode) {
            stopBleScan()
            kc761Manager?.disconnect()
            kc761Manager = null
            isKC761Mode = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
            updateNotification("Odpojeno")
            return
        }
        if (isRadProMode || radProUsbPending) {
            stopBleScan()
            radProManager?.disconnect()
            radProManager = null
            isRadProMode = false
            radProUsbPending = false
            broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
            updateNotification("Odpojeno")
            return
        }
        readingActive = false
        try { usbIoManager?.stop() } catch (_: Exception) {}
        usbIoManager = null
        try { usbPort?.close() } catch (_: Exception) {}
        usbPort = null
        try { btSocket?.close() } catch (_: Exception) {}
        btSocket = null
        broadcast(BROADCAST_ERROR) { putExtra(EXTRA_MSG, "DISCONNECTED") }
        updateNotification("Odpojeno")
    }

    // ── GPS ───────────────────────────────────────────────────────────────────

    @SuppressLint("MissingPermission")
    private fun startGps() {
        if (gpsRunning) return  // už běží
        val hasPermission = ContextCompat.checkSelfPermission(
            this, android.Manifest.permission.ACCESS_FINE_LOCATION
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            broadcast(BROADCAST_GPS_ERROR) { putExtra(EXTRA_MSG, "GPS povoleni chybi") }
            return
        }
        // Oprávnění udělené až po startu služby → doplnit typ location, aby GPS běželo i na pozadí
        if (!fgsHasLocation && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) startForegroundCompat(lastNotifStatus)
        locationManager = getSystemService(Context.LOCATION_SERVICE) as LocationManager
        gpsListener = object : LocationListener {
            override fun onLocationChanged(loc: Location) {
                broadcast(BROADCAST_GPS) {
                    putExtra(EXTRA_LAT, loc.latitude)
                    putExtra(EXTRA_LON, loc.longitude)
                    putExtra(EXTRA_ACC, loc.accuracy.toDouble())
                    putExtra(EXTRA_ALT, loc.altitude)
                    // Bearing: -1 pokud není k dispozici, jinak skutečný úhel
                    putExtra(EXTRA_BEARING, if (loc.hasBearing()) loc.bearing.toDouble() else -1.0)
                    putExtra(EXTRA_HAS_BEARING, loc.hasBearing())
                    // Rychlost v m/s
                    putExtra("speed", if (loc.hasSpeed()) loc.speed.toDouble() else -1.0)
                }
            }
            @Deprecated("Deprecated in Java")
            override fun onStatusChanged(provider: String?, status: Int, extras: android.os.Bundle?) {}
            override fun onProviderEnabled(provider: String) {}
            override fun onProviderDisabled(provider: String) {
                broadcast(BROADCAST_GPS_ERROR) { putExtra(EXTRA_MSG, "GPS vypnuto") }
            }
        }
        try {
            val provider = if (locationManager!!.isProviderEnabled(LocationManager.GPS_PROVIDER))
                LocationManager.GPS_PROVIDER else LocationManager.NETWORK_PROVIDER
            locationManager!!.requestLocationUpdates(provider, 1000L, 0f, gpsListener!!)
            gpsRunning = true
            Log.d(TAG, "GPS started")
        } catch (e: Exception) {
            Log.e(TAG, "GPS error: ${e.message}")
        }
    }

    private fun stopGps() {
        try { gpsListener?.let { locationManager?.removeUpdates(it) } } catch (_: Exception) {}
        gpsListener = null
        gpsRunning = false
        Log.d(TAG, "GPS stopped")
    }

    // ── Notification ──────────────────────────────────────────────────────────

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID, "CurieFinder",
                NotificationManager.IMPORTANCE_LOW
            ).apply { description = "CurieFinder běží na pozadí" }
            getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
        }
    }

    private fun buildNotification(status: String): Notification {
        val stopIntent = Intent(this, CurieService::class.java).apply { action = ACTION_STOP_SERVICE }
        val stopPending = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        } else {
            PendingIntent.getService(this, 0, stopIntent, PendingIntent.FLAG_IMMUTABLE)
        }
        val openIntent = packageManager.getLaunchIntentForPackage(packageName)
            ?: Intent(this, Class.forName("$packageName.MainActivity"))
        val openPending = PendingIntent.getActivity(this, 0, openIntent, PendingIntent.FLAG_IMMUTABLE)
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("CurieFinder")
            .setContentText(status)
            .setSmallIcon(android.R.drawable.ic_menu_compass)
            .setContentIntent(openPending)
            .addAction(android.R.drawable.ic_delete, "Odpojit", stopPending)
            .setOngoing(true)
            .build()
    }

    fun updateNotification(status: String) {
        lastNotifStatus = status
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification(status))
    }

    private fun broadcast(action: String, block: Intent.() -> Unit = {}) {
        val intent = Intent(action).apply { block() }
        // Během znovupřipojování se chyby jednotlivých neúspěšných pokusů do JS nepředávají —
        // jinak by každý pokus znovu přehrál zvuk odpojení a přepnul UI. Ztrátu spojení
        // JS dostal jednou na začátku (onDeviceLost před startReconnect).
        if (action == BROADCAST_ERROR && reconnectActive) {
            Log.d(TAG, "Reconnect: chyba nepředána JS: ${intent.getStringExtra(EXTRA_MSG)}")
            return
        }
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent)
    }
}