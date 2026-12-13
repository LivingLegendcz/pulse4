package app.pulse4.android.ble

import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvSession
import app.pulse4.physio.MorningHrvSnapshot
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Propojuje [HeartRateBleClient] s čistým stavovým automatem [MorningHrvSession]: přeposílá měření,
 * každých 500 ms posouvá čas a publikuje [MorningHrvSnapshot] pro UI. Po skončení měření se spojení
 * samo ukončí (šetří baterii pásu i telefonu).
 */
class MorningHrvController(
    private val client: HeartRateBleClient,
    private val scope: CoroutineScope,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private val _snapshot = MutableStateFlow<MorningHrvSnapshot?>(null)
    val snapshot: StateFlow<MorningHrvSnapshot?> get() = _snapshot
    val connection: StateFlow<HrConnectionState> get() = client.state

    private var session: MorningHrvSession? = null
    private var jobs: List<Job> = emptyList()

    val isRunning: Boolean
        get() = session?.currentPhase.let { it != null && it != MorningHrvPhase.IDLE && it != MorningHrvPhase.FINISHED }

    fun start(device: PickedHrDevice, config: MorningHrvConfig) {
        stopJobs()
        client.close()
        val s = MorningHrvSession(config)
        session = s
        s.start(clock())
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
                    s.tick(clock())
                    publish()
                    delay(TICK_MS)
                }
            },
        )
        if (device.device != null) client.connect(device.device, device.name) else client.connect(device.address, device.name)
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
    }
}
