package app.pulse4.android.di

import android.bluetooth.BluetoothManager
import android.content.Context
import android.os.SystemClock
import app.pulse4.android.R
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.ble.GarminBleLink
import app.pulse4.android.ble.bluetoothOn
import app.pulse4.android.work.BoundedWakeLock
import app.pulse4.android.work.FindPhone
import app.pulse4.android.work.PhoneNotificationService
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminChannelBusyException
import app.pulse4.garmin.ble.HostCapabilities
import app.pulse4.garmin.ble.LinkKeeper
import app.pulse4.garmin.ble.RadioOffException
import app.pulse4.garmin.ble.UploadJob
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchEvents
import app.pulse4.garmin.ble.WatchNotification
import app.pulse4.garmin.ble.WatchServices
import app.pulse4.garmin.ble.WatchUpload
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/** Co trvalé spojení právě dělá. [BUSY]: hodinky ještě drží spojení pro jinou aplikaci, typicky Garmin Connect. */
enum class WatchLinkPhase { OFF, RADIO_OFF, WAITING, BUSY, CONNECTED }

/**
 * Trvalé spojení s hodinkami bez Garmin Connect: soubory, upozornění z telefonu a hledání telefonu i hodinek.
 * Protokol je v `GarminDirectSync.stay` a [WatchServices], tady je Android lepidlo. Hostitelem je stejně jako
 * u [GarminWatchListener] `BleSessions.startListening`.
 */
class WatchCompanion(private val context: Context, private val sl: ServiceLocator, private val garmin: GarminDirectService) : WatchEvents {
    private val _phase = MutableStateFlow(WatchLinkPhase.OFF)
    val phase: StateFlow<WatchLinkPhase> get() = _phase

    /** Otevřené spojení, na kterém jde měřit síla signálu. */
    @Volatile internal var client: BleGattClient? = null
        private set

    /** Roste s každým dokončeným stažením; karta podle něj obnoví údaje. */
    private val _syncs = MutableStateFlow(0)
    val syncs: StateFlow<Int> get() = _syncs

    val services = WatchServices(this, context.getString(R.string.play_watch_dismiss), object : app.pulse4.garmin.ble.TrafficRecorder {
        override fun note(text: String) = PLog.i(TAG) { text }
    })
    private val wakeLock = BoundedWakeLock("pulse4:garmin-link")
    private val syncAsked = Channel<Unit>(Channel.CONFLATED)
    private val uploads = Channel<UploadJob>(Channel.UNLIMITED)
    @Volatile private var syncResult = CompletableDeferred<String>()

    /** Balíčky aplikací, jejichž upozornění mají chodit na hodinky. Výchozí je žádná. */
    var notifiedApps: Set<String>
        get() = sl.settings.getRaw(K_APPS).orEmpty().split(',').filter { it.isNotBlank() }.toSet()
        set(v) = sl.settings.put(K_APPS, v.sorted().joinToString(","))

    /** Má se teď upozornění z telefonu připravovat pro hodinky? */
    val linkWanted get() = garmin.listening && !garmin.coexistenceMode

    fun notify(n: WatchNotification) {
        wakeLock.hold(context, NOTIFY_WAKE_MS) // jen chvíle na předání; hodinky si pro text přijdou samy
        services.post(n)
    }

    /** Stáhne data přes otevřené spojení a počká na výsledek. */
    suspend fun syncNow(): String {
        if (_phase.value != WatchLinkPhase.CONNECTED) return NOT_CONNECTED
        val waiting = syncResult
        syncAsked.trySend(Unit)
        return withTimeoutOrNull(SYNC_WAIT_MS) { waiting.await() } ?: tr("Stahování z hodinek ještě běží.", "A download from the watch is still running.")
    }

    /** Zapíše soubory do hodinek přes otevřené spojení; počká, až doběhne případné stahování. */
    suspend fun upload(files: suspend () -> List<WatchUpload>) {
        if (_phase.value != WatchLinkPhase.CONNECTED) throw BleException(tr("Hodinky teď nejsou připojené", "The watch is not connected now"))
        val job = UploadJob(files())
        uploads.trySend(job)
        try {
            withTimeout(SYNC_WAIT_MS) { job.done.await() }
        } finally {
            job.done.cancel() // co se nestihlo, se už později samo neodešle
        }
    }

    /** Otevřené spojení a jeho ovládání; bez něj chyba. */
    internal fun linked(): Pair<BleGattClient, WatchControl> =
        (client ?: throw BleException(tr("Hodinky teď nejsou připojené", "The watch is not connected now"))) to services.control

    override fun dismissed(id: Long) = PhoneNotificationService.dismiss(id)

    override fun findPhone(seconds: Int?) = if (seconds == null) FindPhone.stop(context) else FindPhone.ring(context, seconds)

    /** Běží, dokud je trvalé spojení zapnuté; hodinky mimo dosah a vypnutý Bluetooth jen čekají. */
    suspend fun run() = withContext(Dispatchers.IO) {
        try {
            _phase.value = WatchLinkPhase.WAITING
            launch {
                runCatchingCancellable {
                    garmin.relabelOldImportsOnce()
                    garmin.rebuildDayCountersOnce()
                }.onFailure { PLog.w(TAG, it) { "old imports not repaired" } }
            }
            LinkKeeper(bluetoothOn(context), { wakeLock.hold(context, it) }, SystemClock::elapsedRealtime).keep(
                wanted = { linkWanted && garmin.listener.allowed() },
                onEnd = { error ->
                    _phase.value = when (error) {
                        is RadioOffException -> WatchLinkPhase.RADIO_OFF
                        is GarminChannelBusyException -> WatchLinkPhase.BUSY
                        else -> WatchLinkPhase.WAITING
                    }
                    PLog.i(TAG) { "watch link ended: ${error?.message ?: "closed"}" }
                },
                attempt = ::stayOnce,
            )
        } finally {
            _phase.value = WatchLinkPhase.OFF
            FindPhone.stop(context)
            wakeLock.release()
        }
    }

    private suspend fun stayOnce(linked: () -> Unit) = coroutineScope {
        val address = garmin.address ?: throw BleException(tr("Hodinky nejsou vybrané", "No watch is selected"))
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val recorder = garmin.trafficLog()
        val client = BleGattClient(context, adapter.getRemoteDevice(address))
        try {
            val link = GarminBleLink.open(client, this) { connect(CONNECT_WAIT_MS, requireBond = true, whenAvailable = true, onLinked = linked) }
            garmin.fileSync(link, recorder, HostCapabilities.COMPANION, nowMs = System::currentTimeMillis).stay(
                services,
                options = {
                    wakeLock.hold(context, SYNC_WAKE_MS)
                    garmin.syncOptions()
                },
                syncAsked,
                uploads,
                onLinked = {
                    this@WatchCompanion.client = client
                    _phase.value = WatchLinkPhase.CONNECTED
                    PLog.i(TAG) { "watch link open" }
                },
                onSync = { result ->
                    val text = garmin.finishSync(result, System.currentTimeMillis())
                    PLog.i(TAG) { "sync over the permanent link: $text" }
                    garmin.saveTrafficLog(recorder)
                    report(text)
                    launch { garmin.readBattery(services.control) }
                    _syncs.update { it + 1 }
                    wakeLock.release()
                },
            )
        } finally {
            this@WatchCompanion.client = null
            client.close()
            garmin.saveTrafficLog(recorder)
            report(NOT_CONNECTED)
        }
    }

    /** Odpoví tomu, kdo čeká v [syncNow]. */
    private fun report(text: String) {
        val done = syncResult
        syncResult = CompletableDeferred()
        done.complete(text)
    }

    internal companion object {
        val NOT_CONNECTED get() = tr(
            "Hodinky teď nejsou připojené. Data si Pulse4 stáhne samo, jakmile se ozvou.",
            "The watch is not connected now. Pulse4 will download the data by itself as soon as the watch is back.",
        )
        private const val TAG = "WatchCompanion"
        private const val K_APPS = "garminBle.notifyApps"
        private const val CONNECT_WAIT_MS = 30L * 60_000L
        private const val SYNC_WAKE_MS = 10L * 60_000L
        private const val SYNC_WAIT_MS = 5L * 60_000L
        private const val NOTIFY_WAKE_MS = 5_000L
    }
}
