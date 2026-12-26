package app.pulse4.android.di

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.work.BoundedWakeLock
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.garmin.ble.FitFileTypes
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.garmin.ble.GarminWatchFiles
import app.pulse4.garmin.ble.SharedLinkListener
import app.pulse4.garmin.ble.TrafficRecorder
import app.pulse4.garmin.ble.tools.BoundedLogWriter
import app.pulse4.garmin.ble.tools.GfdiLogRecorder
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Co čtení vedle Garmin Connect právě dělá. */
enum class WatchListenPhase { OFF, WAITING, CONNECTED }

/** Co už pulse4 vedle Garmin Connect zachytil (přežije restart aplikace). */
data class WatchListenStatus(
    val enabled: Boolean,
    /** Kdy naposledy telefon předal pulse4 zprávu hodinek pro Garmin Connect; `null` = ještě nikdy. */
    val lastHeardMs: Long?,
    val lastFileMs: Long?,
    val files: Int,
    val incomplete: Int,
)

/**
 * Čtení vedle Garmin Connect: pulse4 se připojí ke spojení, které telefon s hodinkami už má, a poslouchá, co
 * hodinky posílají. Hodinkám nic nezapisuje. Skládání souborů je v [SharedLinkListener], tady je Android lepidlo:
 * připojení, opakování po odpojení a uložení stejnou cestou jako soubory z USB.
 *
 * Hostitelem je `BleSessionService` (viz `BleSessions.startListening`).
 */
class GarminWatchListener(private val context: Context, private val sl: ServiceLocator, private val garmin: GarminDirectService) {
    private val _phase = MutableStateFlow(WatchListenPhase.OFF)
    val phase: StateFlow<WatchListenPhase> get() = _phase

    /** Roste s každou změnou [status]; karta podle něj obnoví údaje. */
    private val _changes = MutableStateFlow(0)
    val changes: StateFlow<Int> get() = _changes

    private val wakeLock = BoundedWakeLock("pulse4:garmin-listen")
    private val liveWakeLock = BoundedWakeLock("pulse4:garmin-live")

    /** Kdy (elapsedRealtime) hodinky naposledy něco poslaly pro Garmin Connect. */
    @Volatile private var lastHeardElapsed = 0L

    /** Páry charakteristik, na kterých hodinky mluví s jinou aplikací (vlastní kanály si pulse4 otevře jinde). */
    @Volatile var busySources: Set<UUID> = emptySet()
        private set

    fun status() = WatchListenStatus(
        enabled = garmin.listening,
        lastHeardMs = long(K_HEARD),
        lastFileMs = long(K_FILE),
        files = long(K_FILES)?.toInt() ?: 0,
        incomplete = long(K_INCOMPLETE)?.toInt() ?: 0,
    )

    fun clearStatus() = listOf(K_HEARD, K_FILE, K_FILES, K_INCOMPLETE).forEach { sl.settings.put(it, "") }

    private fun long(key: String): Long? = sl.settings.getRaw(key)?.toLongOrNull()

    private fun add(key: String, count: Int) {
        if (count > 0) sl.settings.put(key, ((long(key) ?: 0L) + count).toString())
    }

    /** Běží, dokud je čtení vedle Garmin Connect zapnuté; hodinky mimo dosah a vypnutý Bluetooth jen čekají. */
    @OptIn(ExperimentalCoroutinesApi::class)
    suspend fun run() = withContext(Dispatchers.IO.limitedParallelism(1)) {
        try {
            var failures = 0
            _phase.value = WatchListenPhase.WAITING
            while (garmin.listening && !runCatchingCancellable { sl.shareService.isAppGatedForGuardian() }.getOrDefault(true)) {
                val startedMs = SystemClock.elapsedRealtime()
                val error = runCatchingCancellable { listenOnce() }.exceptionOrNull()
                failures = if (SystemClock.elapsedRealtime() - startedMs > STABLE_MS) 0 else failures + 1
                _phase.value = WatchListenPhase.WAITING
                PLog.i(TAG) { "watch link ended: ${error?.message ?: "closed"}" }
                // Krátce držet procesor, ať se čekání na návrat hodinek stihne znovu přihlásit, než telefon usne.
                if (failures == 0) wakeLock.hold(context, WAKE_MS)
                delay(RETRY_MS shl failures.coerceAtMost(MAX_BACKOFF_SHIFT))
            }
        } finally {
            _phase.value = WatchListenPhase.OFF
            wakeLock.release()
        }
    }

    private suspend fun listenOnce() = coroutineScope {
        val address = garmin.address ?: throw BleException("Hodinky nejsou vybrané")
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: throw BleException("Bluetooth je vypnutý")
        val writer = if (garmin.recordTraffic) BoundedLogWriter().also { it.write(GfdiLogRecorder.HEADER + "\n") } else null
        val recorder = writer?.let(::GfdiLogRecorder) ?: TrafficRecorder.None
        val startedMs = System.currentTimeMillis()
        val client = BleGattClient(context, adapter.getRemoteDevice(address))
        val listener = SharedLinkListener { recorder.note(it) }
        val files = Channel<ByteArray>(Channel.UNLIMITED)
        val synced = Channel<Unit>(Channel.CONFLATED)
        val saving = launch {
            for (bytes in files) {
                store(bytes)
                synced.trySend(Unit)
            }
        }
        val live = launch { for (sync in synced) readLiveAfterSync() }
        var savedMessages = 0L
        var savedIncomplete = 0
        fun checkpoint() {
            if (listener.messagesHeard == savedMessages && listener.filesIncomplete == savedIncomplete) return
            savedMessages = listener.messagesHeard
            add(K_INCOMPLETE, listener.filesIncomplete - savedIncomplete)
            savedIncomplete = listener.filesIncomplete
            sl.settings.put(K_HEARD, System.currentTimeMillis().toString())
            writer?.let { garmin.saveTrafficLog(startedMs, it) }
            _changes.value++
        }
        val checkpoints = launch { while (true) { delay(CHECKPOINT_MS); checkpoint() } }
        try {
            client.connect(CONNECT_WAIT_MS, requireBond = true, whenAvailable = true)
            client.discoverServices()
            client.requireBonded()
            val sources = GarminGatt.V2_PAIRS.map { it.first }.filter { client.listen(GarminGatt.SERVICE_V2, it) }
            if (sources.isEmpty()) throw BleException("Hodinky nenabízejí službu, kterou pulse4 umí číst")
            recorder.note("Čtení vedle Garmin Connect: ${sources.size} zdrojů, nic se nezapisuje")
            PLog.i(TAG) { "watch link open, listening on ${sources.size} characteristics" }
            _phase.value = WatchListenPhase.CONNECTED
            hear(client, listener, recorder, files)
        } finally {
            client.close()
            listener.onDisconnected().forEach { files.trySend(it) }
            files.close()
            checkpoints.cancel()
            live.cancel()
            checkpoint()
            busySources = emptySet()
            // Celé zachycené soubory se uloží i při odpojení nebo vypnutí: ukládání doběhne a zbytek fronty se vybere tady.
            withContext(NonCancellable) {
                saving.join()
                for (bytes in files) store(bytes)
            }
        }
    }

    private suspend fun hear(client: BleGattClient, listener: SharedLinkListener, recorder: TrafficRecorder, files: SendChannel<ByteArray>) {
        var source: UUID? = null
        var awakeUntil = 0L
        for ((uuid, packet) in client.notifications) {
            if (uuid != source) recorder.note("zdroj %04x".format(shortId(uuid)))
            source = uuid
            recorder.rx(packet)
            val before = listener.messagesHeard
            listener.onPacket(shortId(uuid), packet).forEach { files.send(it) }
            if (listener.messagesHeard == before) continue
            if (uuid !in busySources) busySources = busySources + uuid
            // Přenos běží: nenechat telefon usnout uprostřed souboru.
            val now = SystemClock.elapsedRealtime()
            lastHeardElapsed = now
            if (now > awakeUntil - WAKE_MS / 2) {
                wakeLock.hold(context, WAKE_MS)
                awakeUntil = now + WAKE_MS
            }
        }
    }

    /**
     * Stejný rytmus jako Garmin Connect: když si dotáhne soubory, pulse4 si k nim přečte i živé hodnoty. Čeká, až přenos
     * utichne, aby Connectu nebral spojení, a kvůli baterii nečte častěji než po [LIVE_GAP_MS].
     */
    private suspend fun readLiveAfterSync() {
        if (!liveReadDue(System.currentTimeMillis(), garmin.status().lastAttemptMs)) return
        liveWakeLock.hold(context, LIVE_WAKE_MS)
        try {
            withTimeoutOrNull(QUIET_LIMIT_MS) {
                while (SystemClock.elapsedRealtime() - lastHeardElapsed < QUIET_MS) delay(QUIET_STEP_MS)
            }
            runCatchingCancellable { garmin.sync(interactive = false) }.onFailure { PLog.w(TAG, it) { "live values after sync not read" } }
            _changes.value++
        } finally {
            liveWakeLock.release()
        }
    }

    /** Uloží zachycený soubor stejně jako soubor z USB; obsah, který už přišel jinou cestou, se přeskočí. */
    private suspend fun store(bytes: ByteArray) = withContext(NonCancellable + Dispatchers.IO) {
        val nowMs = System.currentTimeMillis()
        val ref = GarminWatchFiles.WatchFileRef("connect", "$nowMs.fit", bytes.size.toLong(), nowMs, FitFileTypes.Kind.OTHER)
        runCatchingCancellable {
            val report = GarminWatchFiles.importSelected(listOf(ref), { bytes }, garmin.ledger(), nowMs) { r, content ->
                GarminWatchFiles.ingestFit(
                    r, content, sl.settings.accountId, sl.settings.zoneId, garmin.deviceName ?: "Garmin", garmin.sink(nowMs),
                    watchZoneId = ZoneId.systemDefault().id,
                )
            }
            sl.settings.put(K_FILE, nowMs.toString())
            add(K_FILES, report.imported)
            PLog.i(TAG) { "heard file ${bytes.size} B: ${report.observations} měření, aktivity ${report.activities}, známý obsah ${report.sameContent}, chyby ${report.failed}" }
            _changes.value++
        }.onFailure { PLog.w(TAG, it) { "heard file not stored" } }
    }

    internal companion object {
        /** Čas posunutý dozadu (změna hodin telefonu) čtení nezablokuje. */
        fun liveReadDue(nowMs: Long, lastAttemptMs: Long?): Boolean = lastAttemptMs == null || nowMs - lastAttemptMs !in 0 until LIVE_GAP_MS

        const val LIVE_GAP_MS = 10L * 60_000L
        private const val QUIET_MS = 10_000L
        private const val QUIET_STEP_MS = 1_000L
        private const val QUIET_LIMIT_MS = 60_000L
        private const val LIVE_WAKE_MS = 120_000L
        private const val TAG = "GarminListen"
        private const val K_HEARD = "garminBle.listen.heardMs"
        private const val K_FILE = "garminBle.listen.fileMs"
        private const val K_FILES = "garminBle.listen.files"
        private const val K_INCOMPLETE = "garminBle.listen.incomplete"
        private const val CONNECT_WAIT_MS = 30L * 60_000L
        private const val CHECKPOINT_MS = 15_000L
        private const val STABLE_MS = 60_000L
        private const val RETRY_MS = 5_000L

        /** Nejdelší odstup pokusů: 5 s × 2^4 = 80 s (např. vypnutý Bluetooth). */
        private const val MAX_BACKOFF_SHIFT = 4
        private const val WAKE_MS = 20_000L

        /** Čtyři číslice, kterými se charakteristiky Garminu liší (0x2810 až 0x2814). */
        private fun shortId(uuid: UUID): Int = (uuid.mostSignificantBits ushr Int.SIZE_BITS).toInt() and 0xFFFF
    }
}
