package app.pulse4.android.ble

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.pulse4.android.data.toRow
import app.pulse4.android.di.GarminWatchBeats
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.physio.MorningHrvSession
import app.pulse4.physio.MorningHrvSnapshot
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Drží [HeartRateBleClient] a [MorningHrvController] přes změnu konfigurace (otočení displeje),
 * aby rozběhnuté ranní měření nespadlo. Při odchodu z obrazovky [onCleared] spojení ukončí.
 * Přijatý výsledek uloží [result] hned po vyhodnocení (H2-V02), takže ho odchod z obrazovky nezahodí.
 */
class MorningHrvViewModel(application: Application) : AndroidViewModel(application) {
    val client = HeartRateBleClient(application)
    val source = WatchFirstHrSource(client, GarminWatchBeats { services().garminDirect }, viewModelScope)
    val controller = MorningHrvController(source, viewModelScope)

    /** Název zařízení posledního spuštěného měření (do původu uloženého záznamu). */
    private var deviceName: String? = null

    private fun services() = (getApplication<Application>() as app.pulse4.android.Pulse4App).services

    val result = MorningHrvResultKeeper(
        record = { accepted: MorningHrvOutcome.Accepted ->
            val zone = runCatchingCancellable { ZoneId.of(services().settings.zoneId) }.getOrDefault(ZoneId.systemDefault())
            val localDate = Instant.ofEpochMilli(accepted.startUtcMs).atZone(zone).toLocalDate().toString()
            MorningHrvRecord.observation(accepted, deviceName, zone.id, localDate)
        },
        save = { obs -> withContext(Dispatchers.IO) { services().db.observations().upsert(listOf(obs.toRow())) } },
        delete = { id -> withContext(Dispatchers.IO) { services().db.observations().markDeleted(listOf(id)) } },
    )

    fun start(device: PickedHrDevice, config: MorningHrvConfig) {
        deviceName = device.name
        controller.start(device, config)
    }

    fun deleteResult() {
        viewModelScope.launch { result.deleteSaved() }
    }

    fun saveResultAgain() {
        viewModelScope.launch { result.saveAgain() }
    }

    init {
        viewModelScope.launch { controller.snapshot.collect { result.onSnapshot(it) } }
        // Po dobu měření běží služba v popředí (connectedDevice), aby měření doběhlo i se zhasnutým displejem
        // (revize I-04). Měření spouští uživatel na obrazovce, takže start služby je vždy z popředí.
        viewModelScope.launch {
            controller.snapshot
                .map { it != null && it.phase != MorningHrvPhase.IDLE && it.phase != MorningHrvPhase.FINISHED }
                .distinctUntilChanged()
                .collect { measuring ->
                    if (measuring) {
                        BleSessions.begin(application, BleSessions.Kind.MORNING_HRV) { controller.cancel() }
                    } else {
                        BleSessions.end(BleSessions.Kind.MORNING_HRV)
                    }
                }
        }
    }

    override fun onCleared() {
        BleSessions.end(BleSessions.Kind.MORNING_HRV)
        controller.dispose()
    }
}

/**
 * Propojuje [HrSource] s čistým stavovým automatem [MorningHrvSession]: přeposílá měření,
 * každých 500 ms posouvá čas a publikuje [MorningHrvSnapshot] pro UI. Po skončení měření se spojení
 * samo ukončí (šetří baterii pásu i telefonu).
 */
class MorningHrvController(
    private val client: HrSource,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
    private val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
) {
    private val _snapshot = MutableStateFlow<MorningHrvSnapshot?>(null)
    val snapshot: StateFlow<MorningHrvSnapshot?> get() = _snapshot
    val connection: StateFlow<HrConnectionState> get() = client.state

    private var session: MorningHrvSession? = null
    private var jobs: List<Job> = emptyList()
    private var connectStartedAtMs: Long = 0L

    fun start(device: PickedHrDevice, config: MorningHrvConfig) {
        stopJobs()
        client.close()
        val s = MorningHrvSession(config)
        session = s
        val now = clock()
        connectStartedAtMs = now
        s.start(now)
        publish()
        jobs = listOf(
            scope.launch {
                client.measurements.collect { m ->
                    s.onMeasurement(m, clock())
                    publish()
                }
            },
            scope.launch {
                client.state.collect { st ->
                    if (st is HrConnectionState.Connecting) {
                        // I druhý pokus jinou cestou má na připojení celý limit.
                        connectStartedAtMs = clock()
                        s.signal.onConnecting()
                    }
                    if (st is HrConnectionState.Connected) s.signal.onConnected(clock())
                    if (st is HrConnectionState.Disconnected || st is HrConnectionState.Failed) {
                        if (s.currentPhase != MorningHrvPhase.FINISHED) {
                            s.onDisconnected(clock())
                            publish()
                        }
                    }
                }
            },
            scope.launch {
                while (isActive) {
                    val tickNow = clock()
                    val st = client.state.value
                    if ((st is HrConnectionState.Connecting || st is HrConnectionState.DiscoveringServices) &&
                        tickNow - connectStartedAtMs >= connectTimeoutMs
                    ) {
                        client.failWithReason(
                            tr(
                                "Zařízení neodpovídá (${connectTimeoutMs / MS_PER_S} s). Zkontrolujte, že je pás nasazený a aktivní.",
                                "The device is not responding (${connectTimeoutMs / MS_PER_S} s). Check that the strap is on and active.",
                            ),
                        )
                    }
                    s.tick(tickNow)
                    publish()
                    delay(TICK_MS)
                }
            },
        )
        client.connect(device)
    }

    fun finishEarly() {
        session?.finishEarly(clock())
        publish()
    }

    fun cancel() {
        session?.cancel(clock())
        publish()
    }

    /** Smaže výsledek (po uložení nebo zahození). */
    fun reset() {
        stopJobs()
        client.close()
        session = null
        _snapshot.value = null
    }

    fun dispose() = reset()

    private fun publish() {
        val s = session ?: return
        val snap = s.snapshot(clock())
        _snapshot.value = snap
        if (snap.phase == MorningHrvPhase.FINISHED) {
            stopJobs()
            (snap.outcome as? MorningHrvOutcome.Rejected)?.let { PLog.i("HrBle") { "morning HRV ended without a result: ${it.reason}" } }
            // Při chybě spojení nechat stav Failed/Disconnected viditelný (důvod se ukazuje v UI).
            val st = client.state.value
            if (st !is HrConnectionState.Failed && st !is HrConnectionState.Disconnected) client.close()
        }
    }

    private fun stopJobs() {
        val current = jobs
        jobs = emptyList()
        current.forEach { it.cancel() }
    }

    private companion object {
        const val TICK_MS = 500L
        const val DEFAULT_CONNECT_TIMEOUT_MS = 20_000L
        const val MS_PER_S = 1000L
    }
}
