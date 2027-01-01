package app.pulse4.android.ble

import android.os.SystemClock
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.garmin.ble.WatchBeat
import app.pulse4.physio.HeartRateMeasurement
import app.pulse4.physio.SensorContact
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/** Údery srdce přímo z hodinek, bez vysílání tepu. */
interface WatchBeats {
    /** Jsou to hodinky, ze kterých jde údery zkusit číst? */
    fun supports(address: String): Boolean

    /** Čte, dokud ho volající nezruší; konec spojení nebo odmítnutí hlásí výjimkou. */
    suspend fun read(address: String, onState: (HrConnectionState) -> Unit, onBeat: (WatchBeat) -> Unit)
}

/**
 * Hodinky ve vysílání tepu často neposílají RR intervaly. Proto se u nich nejdřív zkusí přímé čtení ([WatchBeats]) a až
 * když nevyjde, standardní profil tepu ([standard]). Pás a ostatní zařízení jdou rovnou standardní cestou.
 * Volat z hlavního vlákna.
 */
class WatchFirstHrSource(
    private val standard: HrSource,
    private val watch: WatchBeats,
    private val scope: CoroutineScope,
    private val clock: () -> Long = SystemClock::elapsedRealtime,
) : HrSource {
    private val _state = MutableStateFlow<HrConnectionState>(HrConnectionState.Idle)
    override val state: StateFlow<HrConnectionState> get() = _state
    private val _measurements = MutableSharedFlow<HeartRateMeasurement>(extraBufferCapacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
    override val measurements: SharedFlow<HeartRateMeasurement> get() = _measurements

    private val _direct = MutableStateFlow(false)

    /** Běžící (nebo poslední) měření čte údery přímo z hodinek. */
    val direct: StateFlow<Boolean> get() = _direct

    private val _directFailure = MutableStateFlow<String?>(null)

    /** Proč přímé čtení z hodinek nevyšlo a měření přešlo na vysílání tepu. */
    val directFailure: StateFlow<String?> get() = _directFailure

    private var device: PickedHrDevice? = null
    private var reading: Job? = null
    private var forwarding: Job? = null

    override fun connect(device: PickedHrDevice) {
        close()
        this.device = device
        _directFailure.value = null
        _direct.value = watch.supports(device.address)
        if (!_direct.value) return useStandard(device)
        _state.value = HrConnectionState.WaitingForWatch
        var beats = 0
        reading = scope.launch {
            val error = runCatchingCancellable {
                watch.read(
                    device.address,
                    onState = { _state.value = if (it is HrConnectionState.Connected) it.copy(deviceName = device.name) else it },
                ) { beat ->
                    beats++
                    val rate = beat.bpm ?: (MS_PER_MINUTE / beat.rrMs).roundToInt()
                    _measurements.tryEmit(HeartRateMeasurement(rate, SensorContact.NOT_SUPPORTED, null, listOf(beat.rrMs), clock(), beat.lostBefore))
                }
            }.exceptionOrNull()
            // Údery už chodily: přerušené měření se druhou cestou nenavazuje, vyhodnotí se, co je.
            if (beats > 0) _state.value = HrConnectionState.Disconnected(error?.message) else fallBack(error?.message)
        }
    }

    override fun close() {
        stop()
        standard.close()
        _state.value = HrConnectionState.Idle
    }

    override fun failWithReason(reason: String) {
        if (reading?.isActive == true) fallBack(reason) else standard.failWithReason(reason)
    }

    private fun fallBack(reason: String?) {
        PLog.w("HrBle") { "direct beats from the watch not available, using the heart rate broadcast: $reason" }
        val current = device ?: return
        stop()
        _directFailure.value = reason
        _direct.value = false
        useStandard(current)
    }

    private fun useStandard(device: PickedHrDevice) {
        standard.connect(device)
        forwarding = scope.launch {
            launch { standard.measurements.collect { _measurements.tryEmit(it) } }
            standard.state.collect { _state.value = it }
        }
    }

    private fun stop() {
        val jobs = listOfNotNull(reading, forwarding)
        reading = null
        forwarding = null
        jobs.forEach { it.cancel() }
    }

    private companion object {
        const val MS_PER_MINUTE = 60_000.0
    }
}
