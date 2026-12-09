package cz.antonin.curiefinder

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.roundToInt

/**
 * RadiaCode RC-10x přes BLE — surová data gid 1 (GRP_RawData), 2 vzorky/s.
 *
 * Co se v přístroji nenastavuje: nic. gid 1 teče nepřetržitě po 500 ms, nefiltrovaně,
 * jako jediná skupina bez FlgMsk v konfiguraci. Zápisy do přístroje jsou jen
 * SET_EXCHANGE (otevření relace) a SET_TIME. Kadence 2 vzorky/s je strop daný
 * konfigurací přístroje (MinFrmPeriod_ms = 500); rychlejší dotazování ji nezvýší.
 *
 * Historie: po každém připojení přístroj přehraje frontu záznamů (dávky ≈1 KB na čtení).
 * K těm vzorkům není poloha, takže se zahazují — rozhoduje o tom čas vzorku (ts), ne
 * počet čtení: z prvního čtení se vezme čas nejnovějšího živého záznamu a dál se
 * propouští jen vzorky novější. Dokud čtení vrací velké dávky, čte se bez pauzy,
 * aby se fronta dohnala; pak se kadence vrátí na 500 ms.
 *
 * Čas: ts je uptime přístroje v jednotkách 10 ms. Na hodiny telefonu se nekotví tady,
 * posílá se v poli T= (ms) a offset si dopočítá index.html z nejmenšího zpoždění přenosu.
 */
@SuppressLint("MissingPermission")
class RadiaCodeManager(
    private val context: Context,
    private val onLine: (String) -> Unit,
    private val onConnect: () -> Unit = {},
    private val onDisconnect: (String) -> Unit = {}
) {
    companion object {
        const val TAG = "RadiaCode"

        val SERVICE_UUID = UUID.fromString("e63215e5-7003-49d8-96b0-b024798fb901")
        val TX_UUID      = UUID.fromString("e63215e6-7003-49d8-96b0-b024798fb901")
        val RX_UUID      = UUID.fromString("e63215e7-7003-49d8-96b0-b024798fb901")
        val CCCD_UUID    = UUID.fromString("00002902-0000-1000-8000-00805F9B34FB")

        const val CONNECTION_TIMEOUT_MS = 30_000L

        /**
         * Kadence dotazu na DATA_BUF. Kratší než okno gid 1 (500 ms) záměrně: okno se
         * zavře kdykoli mezi dvěma dotazy, takže při 500 ms se čeká průměrně 250 ms
         * a fáze dotazu se s fází okna navíc rozchází (jedno čtení prázdné, další dva
         * vzorky). Na nadbytečný dotaz přístroj vrátí prázdno nebo týž záznam a
         * duplicitu zahodí filtr podle ts — kadence vzorků se tím nemění.
         */
        const val DATA_INTERVAL_MS    = 250L
        /** Dohánění fronty: čtení větší než CATCHUP_BYTES → další dotaz hned. */
        const val CATCHUP_INTERVAL_MS = 30L
        const val CATCHUP_BYTES       = 300
        /** Odpověď nedošla celá → dotaz se zopakuje. Velké čtení se může zaseknout. */
        const val RESPONSE_TIMEOUT_MS = 2_500L
        /**
         * Fázové zamčení dotazu. Z času nejnovějšího vzorku a nejmenšího pozorovaného
         * zpoždění přenosu se předpovídá, kdy bude hotové příští okno; dotaz jde
         * POLL_LEAD_MS po něm. Příchody se tím srovnají na pravidelných 500 ms
         * s latencí ~100 ms místo nepravidelných 250/750 ms při slepém dotazování.
         */
        const val POLL_LEAD_MS        = 80L
        const val POLL_MIN_GAP_MS     = 60L
        const val PHASE_WINDOW        = 20
        const val PHASE_MIN_SAMPLES   = 4
        const val PHASE_MISS_LIMIT    = 4
        const val STEP_TICKS_DEFAULT  = 50L

        /** Příkazy jdou striktně po jednom — mezera mezi inicializačními příkazy. */
        const val INIT_GAP_MS         = 120L
        const val WRITE_RETRY_MS      = 50L
        const val MTU_WATCHDOG_MS     = 1_500L
        const val RSSI_INTERVAL_MS    = 2_000L
        const val CHUNK_SIZE          = 18
        /** Větší MTU zkrátí velké čtení z ~51 notifikací na ~5. Přístroj může odmítnout. */
        const val MTU_REQUEST         = 247

        const val CMD_SET_EXCHANGE   = 0x0007
        const val CMD_SET_TIME       = 0x0A04
        const val CMD_RD_VIRT_STRING = 0x0826
        const val VS_DATA_BUF        = 0x0100

        val SET_EXCHANGE_DATA = byteArrayOf(0x01, 0xFF.toByte(), 0x12, 0xFF.toByte())

        /**
         * Velikost jednoho vzorku podle skupiny (RC-103, firmware 4.15).
         * gid 5 (GRP_MeasData) chybí záměrně — nikdy nepřišla a délka není známá,
         * při jejím výskytu se zbytek čtení nerozebírá.
         */
        val SAMPLE_SIZES = mapOf(
            0 to 16,   // GRP_RealTimeData  <ffHHHBB>
            1 to 8,    // GRP_RawData       <ff>
            2 to 16,   // GRP_DoseRateDB    <IffHH>
            3 to 14,   // GRP_RareData      <IfHHH>
            4 to 6,    // GRP_DoseCounter   <IH>
            6 to 6,    // GRP_AccelData     <HHH>
            8 to 6,    // GRP_RawCountRate  <fH>
            9 to 6     // GRP_RawDoseRate   <fH>
        )

        /** gid 7 GRP_Event: běžná událost 4 B <BBH>, alarm 10 B <BBHfH>. */
        val ALARM_EVENT_IDS = setOf(6, 9, 10, 11, 12, 13, 14, 20, 21, 22)

        /** 1 tick = 10 ms. Skok časové základny zpět o víc → filtr se nastaví znovu. */
        const val TS_RESYNC_TICKS = 6_000L

        /** Dohánění fronty nemůže běžet bez konce — po tomhle čase se začne vzorkovat tak jako tak. */
        const val DRAIN_MAX_MS = 15_000L

        /** Není-li gid 1 tak dlouho, použije se záložně filtrovaná gid 0 (1 Hz). */
        const val GID0_FALLBACK_MS = 5_000L

        /** rem/h → µSv/h */
        const val REMH_TO_USVH = 10_000.0
    }

    /** Jeden vzorek gid 1: čas v ticích, cps a dávkový příkon v rem/h. */
    private class RawSample(val tTicks: Long, val cps: Double, val remH: Double)

    private var gatt: BluetoothGatt? = null
    private var txChar: BluetoothGattCharacteristic? = null
    private var rxChar: BluetoothGattCharacteristic? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val isReady = AtomicBoolean(false)
    private var cmdSeq = 0

    private var pendingChunks = mutableListOf<ByteArray>()
    private var chunkIndex = 0
    private val isWriting = AtomicBoolean(false)

    private val initQueue = ArrayDeque<Pair<String, ByteArray>>()
    private var initInProgress = false

    private var connectedAddress: String = ""
    private var dataRunnable: Runnable? = null
    private var rssiRunnable: Runnable? = null
    private var connTimeoutRunnable: Runnable? = null
    private var respTimeoutRunnable: Runnable? = null
    private var mtuWatchdogRunnable: Runnable? = null

    private val notifyStarted = AtomicBoolean(false)
    private val requestPending = AtomicBoolean(false)
    private var lastRequestMs = 0L

    private val dataQueue = ConcurrentLinkedQueue<ByteArray>()
    private var rxBuffer = ByteArray(0)
    private var procGen = 0

    /** Čas posledního propuštěného vzorku v ticích; null = ještě nic nepřišlo. */
    private var tsAccepted: Long? = null
    /** true = přehrává se fronta po připojení, nic se nepropouští. */
    private var draining = true
    private var drainStartMs = 0L
    private var drainedSamples = 0
    private var lastGid1EmitMs = 0L

    /** Odhad fáze okna přístroje: příchod minus čas vzorku, bere se minimum z okna. */
    private val phaseOffsets = ArrayDeque<Long>()
    private var stepTicks = STEP_TICKS_DEFAULT
    private var lastSampleTicks = -1L
    private var missedReads = 0

    // Surová data — žádné filtry, žádné průměrování
    private var lastBattery = 0
    private var lastTemperature = 0.0
    private var lastRssi = -99

    fun connect(device: BluetoothDevice) {
        Log.d(TAG, "connect → ${device.name} ${device.address}")
        disconnect()
        connectedAddress = device.address
        connTimeoutRunnable = Runnable {
            Log.e(TAG, "connection timeout")
            disconnect()
            onDisconnect("RadiaCode: timeout připojení")
        }
        mainHandler.postDelayed(connTimeoutRunnable!!, CONNECTION_TIMEOUT_MS)
        gatt = device.connectGatt(context, false, gattCallback, BluetoothDevice.TRANSPORT_LE)
        startPacketProcessing()
    }

    fun disconnect() {
        connTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        dataRunnable?.let { mainHandler.removeCallbacks(it) }
        rssiRunnable?.let { mainHandler.removeCallbacks(it) }
        respTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        mtuWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
        connTimeoutRunnable = null
        dataRunnable = null
        rssiRunnable = null
        respTimeoutRunnable = null
        mtuWatchdogRunnable = null

        isReady.set(false)
        isWriting.set(false)
        notifyStarted.set(false)
        requestPending.set(false)
        initInProgress = false
        pendingChunks.clear()
        chunkIndex = 0
        initQueue.clear()
        dataQueue.clear()
        rxBuffer = ByteArray(0)
        procGen++

        // Po obnovení spojení přístroj přehraje frontu znovu — historie se musí zahodit znovu.
        tsAccepted = null
        draining = true
        drainStartMs = 0L
        drainedSamples = 0
        lastGid1EmitMs = 0L
        phaseOffsets.clear()
        stepTicks = STEP_TICKS_DEFAULT
        lastSampleTicks = -1L
        missedReads = 0

        try { gatt?.disconnect() } catch (_: Exception) {}
        try { gatt?.close() } catch (_: Exception) {}
        gatt = null
        txChar = null
        rxChar = null
        connectedAddress = ""
    }

    fun isConnected() = isReady.get()

    private fun startPacketProcessing() {
        procGen++
        val gen = procGen
        mainHandler.post(object : Runnable {
            override fun run() {
                if (gen != procGen) return
                if (!isReady.get() && gatt == null) return
                dataQueue.poll()?.let { parsePacket(it) }
                mainHandler.postDelayed(this, 5)
            }
        })
    }

    private val gattCallback = object : BluetoothGattCallback() {

        override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    Log.d(TAG, "GATT connected")
                    connTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
                    mainHandler.postDelayed({ gatt.discoverServices() }, 100)
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    Log.d(TAG, "GATT disconnected, status=$status")
                    isReady.set(false)
                    try { gatt.close() } catch (_: Exception) {}
                    this@RadiaCodeManager.gatt = null
                    onDisconnect("RadiaCode odpojen (status $status)")
                }
            }
        }

        override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onDisconnect("RadiaCode: service discovery chyba ($status)")
                return
            }
            // HIGH priority — zkrátí connection interval z ~50 ms na ~7,5 ms
            gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)

            val svc = gatt.getService(SERVICE_UUID) ?: run {
                onDisconnect("RadiaCode: service nenalezen")
                return
            }
            txChar = svc.getCharacteristic(TX_UUID)
            rxChar = svc.getCharacteristic(RX_UUID)
            if (txChar == null || rxChar == null) {
                onDisconnect("RadiaCode: charakteristiky nenalezeny")
                return
            }

            // Větší MTU — velké čtení při dohánění fronty se pak vejde do méně notifikací.
            // Když přístroj nebo stack nevyhoví, pokračuje se s výchozími 23 B.
            mtuWatchdogRunnable = Runnable {
                Log.w(TAG, "MTU bez odpovědi — pokračuji s výchozím")
                enableNotifications(gatt)
            }
            mainHandler.postDelayed(mtuWatchdogRunnable!!, MTU_WATCHDOG_MS)
            if (!gatt.requestMtu(MTU_REQUEST)) {
                Log.w(TAG, "requestMtu odmítnut")
                mtuWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
                mtuWatchdogRunnable = null
                enableNotifications(gatt)
            }
        }

        override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
            Log.d(TAG, "onMtuChanged: mtu=$mtu status=$status")
            mtuWatchdogRunnable?.let { mainHandler.removeCallbacks(it) }
            mtuWatchdogRunnable = null
            enableNotifications(gatt)
        }

        override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
            Log.d(TAG, "onDescriptorWrite: status=$status")
            if (status == BluetoothGatt.GATT_SUCCESS) onReady()
            else onDisconnect("RadiaCode: CCCD zápis selhal ($status)")
        }

        override fun onCharacteristicWrite(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) {
            if (status != BluetoothGatt.GATT_SUCCESS) {
                Log.e(TAG, "write failed: $status")
                isWriting.set(false)
                pendingChunks.clear()
                chunkIndex = 0
                if (initInProgress) {
                    mainHandler.postDelayed({ sendNextInitCommand() }, INIT_GAP_MS)
                } else if (requestPending.get()) {
                    // Dotaz neodešel — nečekat na timeout odpovědi, zkusit znovu.
                    requestPending.set(false)
                    scheduleNextRead(WRITE_RETRY_MS)
                }
                return
            }
            if (chunkIndex < pendingChunks.size) {
                writeNextChunk()
            } else {
                isWriting.set(false)
                pendingChunks.clear()
                chunkIndex = 0
                if (initInProgress) mainHandler.postDelayed({ sendNextInitCommand() }, INIT_GAP_MS)
            }
        }

        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            value: ByteArray
        ) {
            if (gatt.device.address != connectedAddress) return
            if (characteristic.uuid == RX_UUID) dataQueue.add(value.copyOf())
        }

        @Suppress("DEPRECATION")
        @Deprecated("Deprecated in Java")
        override fun onCharacteristicChanged(
            gatt: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic
        ) {
            if (gatt.device.address != connectedAddress) return
            if (characteristic.uuid == RX_UUID)
                dataQueue.add(characteristic.value?.copyOf() ?: return)
        }

        override fun onReadRemoteRssi(gatt: BluetoothGatt, rssi: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) lastRssi = rssi
        }
    }

    private fun enableNotifications(g: BluetoothGatt) {
        if (!notifyStarted.compareAndSet(false, true)) return
        val rx = rxChar ?: run {
            onDisconnect("RadiaCode: charakteristiky nenalezeny")
            return
        }
        g.setCharacteristicNotification(rx, true)
        val cccd = rx.getDescriptor(CCCD_UUID)
        if (cccd != null) {
            if (Build.VERSION.SDK_INT >= 33) {
                g.writeDescriptor(cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            } else {
                @Suppress("DEPRECATION")
                cccd.value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                @Suppress("DEPRECATION")
                g.writeDescriptor(cccd)
            }
        } else {
            onReady()
        }
    }

    /**
     * Inicializace: SET_EXCHANGE musí být první příkaz po každém spojení, pak SET_TIME.
     * Nic dalšího se do přístroje nezapisuje — DEVICE_TIME = 0 není potřeba (ts se pak
     * čte jako uptime přístroje) a filtr CPS se netýká gid 1, která je nefiltrovaná.
     */
    private fun onReady() {
        Log.d(TAG, "onReady — sestavuji init frontu")

        val cal = Calendar.getInstance()
        val timeData = byteArrayOf(
            cal.get(Calendar.DAY_OF_MONTH).toByte(),
            (cal.get(Calendar.MONTH) + 1).toByte(),
            (cal.get(Calendar.YEAR) - 2000).toByte(),
            0,
            cal.get(Calendar.SECOND).toByte(),
            cal.get(Calendar.MINUTE).toByte(),
            cal.get(Calendar.HOUR_OF_DAY).toByte(),
            0
        )

        initQueue.clear()
        initQueue.addLast("SET_EXCHANGE" to buildCommand(CMD_SET_EXCHANGE, SET_EXCHANGE_DATA))
        initQueue.addLast("SET_TIME" to buildCommand(CMD_SET_TIME, timeData))

        initInProgress = true
        sendNextInitCommand()
    }

    private fun sendNextInitCommand() {
        val (name, data) = initQueue.removeFirstOrNull() ?: run {
            initInProgress = false
            isReady.set(true)
            Log.d(TAG, "init complete — spouštím čtení")
            draining = true
            drainStartMs = System.currentTimeMillis()
            drainedSamples = 0
            onConnect()
            startRssiTimer()
            scheduleNextRead(0L)
            return
        }
        Log.d(TAG, "init: $name")
        if (!enqueueWrite(data)) {
            // Předchozí zápis ještě běží — příkaz vrátit zpět a zkusit znovu,
            // jinak by inicializace zůstala stát a čtení by se nikdy nerozjelo.
            initQueue.addFirst(name to data)
            mainHandler.postDelayed({ sendNextInitCommand() }, WRITE_RETRY_MS)
        }
    }

    private fun enqueueWrite(data: ByteArray): Boolean {
        if (isWriting.get()) {
            Log.w(TAG, "enqueueWrite: předchozí zápis ještě běží")
            return false
        }
        val chunks = mutableListOf<ByteArray>()
        var pos = 0
        while (pos < data.size) {
            val end = minOf(pos + CHUNK_SIZE, data.size)
            chunks.add(data.sliceArray(pos until end))
            pos = end
        }
        pendingChunks = chunks
        chunkIndex = 0
        isWriting.set(true)
        writeNextChunk()
        return true
    }

    @Suppress("DEPRECATION")
    private fun writeNextChunk() {
        if (chunkIndex >= pendingChunks.size) { isWriting.set(false); return }
        val chunk = pendingChunks[chunkIndex++]
        val g = gatt ?: run { isWriting.set(false); return }
        val ch = txChar ?: run { isWriting.set(false); return }

        if (Build.VERSION.SDK_INT >= 33) {
            g.writeCharacteristic(ch, chunk, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT)
        } else {
            ch.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
            ch.value = chunk
            g.writeCharacteristic(ch)
        }
    }

    private fun buildCommand(cmdId: Int, args: ByteArray): ByteArray {
        val seqNo = (0x80 + cmdSeq).toByte()
        cmdSeq = (cmdSeq + 1) % 32

        val header = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(cmdId.toShort())
            .put(0)
            .put(seqNo)
            .array()

        val body = header + args
        return ByteBuffer.allocate(4 + body.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(body.size)
            .put(body)
            .array()
    }

    // ── Dotazování řízené dokončenou odpovědí ────────────────────────────────
    // Nový dotaz jde až po celé předchozí odpovědi, ne na pevný časovač. Velké čtení
    // při dohánění fronty může trvat déle než 500 ms a dva dotazy zároveň přístroj
    // nepřijímá (příkazy striktně po jednom).

    private fun scheduleNextRead(delayMs: Long) {
        dataRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { requestDataBuf() }
        dataRunnable = r
        mainHandler.postDelayed(r, delayMs.coerceAtLeast(0L))
    }

    private fun requestDataBuf() {
        if (!isReady.get() || initInProgress) return
        if (requestPending.get()) return
        if (isWriting.get()) { scheduleNextRead(WRITE_RETRY_MS); return }

        val payload = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(VS_DATA_BUF).array()
        requestPending.set(true)
        lastRequestMs = System.currentTimeMillis()
        if (!enqueueWrite(buildCommand(CMD_RD_VIRT_STRING, payload))) {
            requestPending.set(false)
            scheduleNextRead(WRITE_RETRY_MS)
            return
        }
        respTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        val t = Runnable {
            if (requestPending.getAndSet(false)) {
                Log.w(TAG, "odpověď nedošla celá — opakuji dotaz")
                // Předchozí zápis se už nedokončí — uvolnit ho, jinak by se další
                // dotaz odkládal po WRITE_RETRY_MS donekonečna.
                isWriting.set(false)
                pendingChunks.clear()
                chunkIndex = 0
                rxBuffer = ByteArray(0)
                scheduleNextRead(0L)
            }
        }
        respTimeoutRunnable = t
        mainHandler.postDelayed(t, RESPONSE_TIMEOUT_MS)
    }

    /** Odpověď na dotaz je celá — naplánovat další. */
    private fun onReadComplete(dataLen: Int) {
        respTimeoutRunnable?.let { mainHandler.removeCallbacks(it) }
        respTimeoutRunnable = null
        requestPending.set(false)
        scheduleNextRead(nextReadDelayMs(dataLen))
    }

    /**
     * Kdy se ptát znovu. Při dohánění fronty hned, při zamčené fázi na předpokládaný
     * konec příštího okna, jinak slepě po DATA_INTERVAL_MS (dokud se fáze nenajde).
     */
    private fun nextReadDelayMs(dataLen: Int): Long {
        if (dataLen >= CATCHUP_BYTES) return CATCHUP_INTERVAL_MS
        val now = System.currentTimeMillis()
        val off = if (phaseOffsets.size >= PHASE_MIN_SAMPLES) phaseOffsets.minOrNull() else null
        if (off != null && lastSampleTicks >= 0L) {
            val stepMs = stepTicks * 10L
            var target = off + (lastSampleTicks + stepTicks) * 10L + POLL_LEAD_MS
            // Jsme pozdě (dohánění, zdržený přenos) → posunout na další okno.
            while (target <= now + POLL_MIN_GAP_MS) target += stepMs
            return (target - now).coerceAtMost(stepMs + POLL_LEAD_MS)
        }
        return (DATA_INTERVAL_MS - (now - lastRequestMs)).coerceAtLeast(0L)
    }

    private fun startRssiTimer() {
        rssiRunnable = Runnable {
            if (isReady.get()) try { gatt?.readRemoteRssi() } catch (_: Exception) {}
            if (isReady.get()) mainHandler.postDelayed(rssiRunnable!!, RSSI_INTERVAL_MS)
        }
        mainHandler.postDelayed(rssiRunnable!!, RSSI_INTERVAL_MS)
    }

    // ── Rámec ───────────────────────────────────────────────────────────────

    private fun parsePacket(chunk: ByteArray) {
        try {
            rxBuffer += chunk
            while (rxBuffer.size >= 4) {
                val pktLen = ByteBuffer.wrap(rxBuffer, 0, 4).order(ByteOrder.LITTLE_ENDIAN).int
                if (pktLen < 0 || pktLen > 65535) {
                    Log.e(TAG, "nesmyslná délka rámce $pktLen — zahazuji buffer")
                    rxBuffer = ByteArray(0)
                    return
                }
                val total = 4 + pktLen
                if (rxBuffer.size < total) break

                val pkt = rxBuffer.sliceArray(0 until total)
                rxBuffer = rxBuffer.sliceArray(total until rxBuffer.size)

                val body = pkt.sliceArray(4 until total)
                if (body.size < 4) continue

                val cmdId = (body[0].toInt() and 0xFF) or ((body[1].toInt() and 0xFF) shl 8)
                if (cmdId == CMD_RD_VIRT_STRING) {
                    parseDataBufResponse(body.sliceArray(4 until body.size))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "parsePacket chyba: ${e.message}")
            rxBuffer = ByteArray(0)
        }
    }

    private fun parseDataBufResponse(payload: ByteArray) {
        if (payload.size < 8) { onReadComplete(0); return }
        val bb = ByteBuffer.wrap(payload).order(ByteOrder.LITTLE_ENDIAN)
        val retcode = bb.int
        val dataLen = bb.int
        if (retcode != 1 || dataLen < 0 || payload.size < 8 + dataLen) {
            Log.w(TAG, "DATA_BUF retcode=$retcode len=$dataLen payload=${payload.size}")
            onReadComplete(0)
            return
        }
        try {
            parseDataBufData(payload.sliceArray(8 until 8 + dataLen), dataLen)
        } catch (e: Exception) {
            Log.e(TAG, "parseDataBufData chyba: ${e.message}")
        }
        onReadComplete(dataLen)
    }

    private fun u16(d: ByteArray, p: Int): Int =
        (d[p].toInt() and 0xFF) or ((d[p + 1].toInt() and 0xFF) shl 8)

    private fun u32(d: ByteArray, p: Int): Long =
        ((d[p].toInt() and 0xFF).toLong()) or
        ((d[p + 1].toInt() and 0xFF).toLong() shl 8) or
        ((d[p + 2].toInt() and 0xFF).toLong() shl 16) or
        ((d[p + 3].toInt() and 0xFF).toLong() shl 24)

    /** Délka záznamu gid 7 — podle event_id, pevné 4 B nestačí. */
    private fun eventLen(d: ByteArray, p: Int): Int? {
        if (p >= d.size) return null
        val eventId = d[p].toInt() and 0xFF
        return if (ALARM_EVENT_IDS.contains(eventId)) 10 else 4
    }

    /**
     * Sekvenční průchod obsahem DATA_BUF. Záznamy mají proměnnou délku, hledání podle
     * vzoru je nebezpečné. Při neznámé skupině se zbytek čtení nerozebírá — parser
     * nesmí spadnout ani zahodit už přečtené vzorky.
     */
    private fun parseDataBufData(data: ByteArray, dataLen: Int) {
        var pos = 0
        var newestLiveTs = -1L
        val samples = ArrayList<RawSample>()
        var gid0Cps = -1.0
        var gid0RemH = -1.0
        var gid0Ts = -1L

        while (pos + 7 <= data.size) {
            val eid = data[pos + 1].toInt() and 0xFF
            val gid = data[pos + 2].toInt() and 0xFF
            val ts  = u32(data, pos + 3)
            var p = pos + 7

            if (eid == 0) {
                val len = if (gid == 7) eventLen(data, p) else SAMPLE_SIZES[gid]
                if (len == null) {
                    Log.w(TAG, "neznámá skupina gid=$gid eid=0 — zbytek čtení přeskočen")
                    break
                }
                if (p + len > data.size) break

                if (gid == 0 || gid == 1) { if (ts > newestLiveTs) newestLiveTs = ts }

                if (gid == 1) {
                    val bb = ByteBuffer.wrap(data, p, 8).order(ByteOrder.LITTLE_ENDIAN)
                    samples.add(RawSample(ts, bb.float.toDouble(), bb.float.toDouble()))
                } else if (gid == 0) {
                    val bb = ByteBuffer.wrap(data, p, 8).order(ByteOrder.LITTLE_ENDIAN)
                    gid0Cps  = bb.float.toDouble()
                    gid0RemH = bb.float.toDouble()
                    gid0Ts   = ts
                } else if (gid == 3) {
                    // GRP_RareData: u32 duration | f32 dose | u16 teplota | u16 baterie | u16 flags
                    val tempRaw   = u16(data, p + 8)
                    val chargeRaw = u16(data, p + 10)
                    lastTemperature = (tempRaw - 2000) / 100.0
                    lastBattery     = (chargeRaw / 100.0).roundToInt().coerceIn(0, 100)
                }
                pos = p + len

            } else if (eid == 1) {
                // Dávka vzorků: u16 n | u32 step, hlavička tedy 13 B. Čas vzorku i = ts + i × step.
                if (p + 6 > data.size) break
                val n    = u16(data, p)
                val step = u32(data, p + 2)
                p += 6

                val size = SAMPLE_SIZES[gid]
                if (size == null) {
                    Log.w(TAG, "neznámá skupina gid=$gid eid=1 — zbytek čtení přeskočen")
                    break
                }
                val blockSize = n * size
                if (blockSize < 0 || p + blockSize > data.size) break

                if (gid == 0 || gid == 1) {
                    val lastTs = ts + (n - 1).coerceAtLeast(0) * step
                    if (lastTs > newestLiveTs) newestLiveTs = lastTs
                }
                if (gid == 1) {
                    for (i in 0 until n) {
                        val off = p + i * size
                        val bb = ByteBuffer.wrap(data, off, 8).order(ByteOrder.LITTLE_ENDIAN)
                        samples.add(RawSample(ts + i * step, bb.float.toDouble(), bb.float.toDouble()))
                    }
                }
                pos = p + blockSize

            } else {
                Log.w(TAG, "neznámý eid=$eid — zbytek čtení přeskočen")
                break
            }
        }

        // ── Zahození historie ────────────────────────────────────────────────
        // Po připojení přístroj přehrává frontu po dávkách ≈1 KB. Jedno čtení ji
        // nevyprázdní, takže se nepropouští nic, dokud čtení nespadnou na běžnou
        // velikost — to je okamžik, kdy jsme na aktuálních datech. K přehraným
        // vzorkům není poloha (GPS ani rover tehdy neběžely), proto se zahazují.
        val acceptedBefore = tsAccepted

        // Časová základna skočila zpět (restart přístroje) → začít znovu od dohánění.
        if (newestLiveTs >= 0L && acceptedBefore != null && newestLiveTs < acceptedBefore - TS_RESYNC_TICKS) {
            Log.w(TAG, "ts skočilo zpět ($newestLiveTs < $acceptedBefore) — začínám znovu")
            tsAccepted = newestLiveTs
            draining = true
            drainStartMs = System.currentTimeMillis()
            drainedSamples = 0
            phaseOffsets.clear()
            lastSampleTicks = -1L
            missedReads = 0
            return
        }
        if (newestLiveTs >= 0L && (acceptedBefore == null || newestLiveTs > acceptedBefore)) {
            tsAccepted = newestLiveTs
        }

        if (draining) {
            drainedSamples += samples.size
            val tooLong = drainStartMs > 0L && System.currentTimeMillis() - drainStartMs > DRAIN_MAX_MS
            if (dataLen < CATCHUP_BYTES || tooLong) {
                draining = false
                Log.d(TAG, "fronta dohnána (čtení $dataLen B, strop=$tooLong), " +
                           "zahozeno $drainedSamples vzorků historie, tsAccepted=$tsAccepted")
            }
            return
        }
        if (acceptedBefore == null) return

        var maxTs: Long = tsAccepted ?: acceptedBefore
        var emitted = 0
        for (s in samples) {
            if (s.tTicks <= acceptedBefore) continue
            emitSample(s)
            emitted++
            if (s.tTicks > maxTs) maxTs = s.tTicks
        }
        tsAccepted = maxTs

        // Fáze okna. Offset se měří jako příchod minus čas vzorku, takže v sobě nese
        // i to, jestli ts značí začátek nebo konec okna — na té semantice nezávisí.
        if (emitted > 0) {
            if (lastSampleTicks >= 0L) {
                val d = maxTs - lastSampleTicks
                if (d in 25L..200L) stepTicks = d
            }
            lastSampleTicks = maxTs
            phaseOffsets.addLast(System.currentTimeMillis() - maxTs * 10L)
            while (phaseOffsets.size > PHASE_WINDOW) phaseOffsets.removeFirst()
            missedReads = 0
        } else {
            missedReads++
            if (missedReads >= PHASE_MISS_LIMIT) {
                Log.d(TAG, "fáze okna ztracena — hledám znovu")
                phaseOffsets.clear()
                lastSampleTicks = -1L
                missedReads = 0
            }
        }

        // Záloha pro kusy, které gid 1 neposílají: filtrovaná gid 0 po 1 s.
        if (emitted == 0 && gid0Ts > acceptedBefore && gid0Cps >= 0.0) {
            val now = System.currentTimeMillis()
            if (lastGid1EmitMs > 0L && now - lastGid1EmitMs < GID0_FALLBACK_MS) return
            if (lastGid1EmitMs == 0L && drainedSamples > 0) return
            emitLine(gid0Cps, gid0RemH, gid0Cps.roundToInt(), gid0Ts * 10L)
            tsAccepted = gid0Ts
        }
    }

    private fun emitSample(s: RawSample) {
        lastGid1EmitMs = System.currentTimeMillis()
        // count_rate je vždy dvojnásobek celého čísla: počet impulzů v okně 500 ms × 2.
        val counts = (s.cps / 2.0).roundToInt()
        emitLine(s.cps, s.remH, counts, s.tTicks * 10L)
    }

    /**
     * Jeden řádek na jeden vzorek. N= je přesný počet impulzů v okně, T= čas vzorku
     * v ms podle hodin přístroje — z toho si index.html dopočítá offset na hodiny
     * telefonu a délku okna, takže se tady nic neprůměruje ani nekotví.
     */
    private fun emitLine(cps: Double, remH: Double, counts: Int, tMs: Long) {
        if (cps < 0.0 || cps >= 1_000_000.0) return

        val usv = remH * REMH_TO_USVH
        val voltage = if (lastBattery > 0) (3000 + lastBattery * 12).coerceIn(3000, 4200) else 0

        val locale = Locale.US
        // CPS formát: do 20 CPS → 2 desetinná místa, nad 20 → celé číslo
        // Locale.US povinné — CZ locale produkuje čárku místo tečky → parseLine selže
        val cpsStr = if (cps < 20.0) String.format(locale, "%.2f", cps)
                     else            String.format(locale, "%.0f", cps)

        val doseStr = when {
            usv < 0.0     -> "0.0000"
            usv < 0.01    -> String.format(locale, "%.4f", usv)
            usv < 0.1     -> String.format(locale, "%.3f", usv)
            usv <= 20.0   -> String.format(locale, "%.2f", usv)
            else          -> String.format(locale, "%.1f", usv)
        }

        // RATE_USV= prefix jednoznačně označuje µSv/h z RadiaCode
        // (na rozdíl od RATE= které CurieFinder HW používá pro CPM)
        val line = String.format(
            locale,
            "CPS=%s RATE_USV=%s N=%d T=%d VBAT=%dmV RSSI=%d TEMP=%.1f",
            cpsStr, doseStr, counts.coerceAtLeast(0), tMs, voltage, lastRssi, lastTemperature
        )
        onLine(line)
    }
}
