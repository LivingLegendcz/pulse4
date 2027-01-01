package app.pulse4.android.ble

import app.pulse4.garmin.ble.WatchBeat
import app.pulse4.physio.HeartRateMeasurement
import app.pulse4.physio.HrRecoveryOutcome
import app.pulse4.physio.HrRecoverySession
import app.pulse4.physio.MorningHrvConfig
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvRejectReason
import app.pulse4.physio.SensorContact
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

/** Ranní měření nesmí čekat donekonečna: bez tepu, bez RR intervalů, ani když přímé čtení z hodinek nevyjde. */
@OptIn(ExperimentalCoroutinesApi::class)
class MorningHrvControllerTest {
    private val device = PickedHrDevice("AA:01", "hodinky", null, null)

    private class Standard : HrSource {
        override val state = MutableStateFlow<HrConnectionState>(HrConnectionState.Idle)
        override val measurements = MutableSharedFlow<HeartRateMeasurement>(extraBufferCapacity = 64)
        var connects = 0
        override fun connect(device: PickedHrDevice) {
            connects++
            state.value = HrConnectionState.Connecting
        }
        override fun close() { state.value = HrConnectionState.Idle }
        override fun failWithReason(reason: String) { state.value = HrConnectionState.Failed(reason) }
        fun beat(rr: List<Double> = emptyList(), bpm: Int = 78) = measurements.tryEmit(HeartRateMeasurement(bpm, SensorContact.NOT_SUPPORTED, null, rr))
    }

    private class Watch(val supported: Boolean, val block: suspend (ready: () -> Unit, beat: (WatchBeat) -> Unit) -> Unit = { _, _ -> }) : WatchBeats {
        override fun supports(address: String) = supported
        override suspend fun read(address: String, onState: (HrConnectionState) -> Unit, onBeat: (WatchBeat) -> Unit) {
            // Čekání na běžící synchronizaci se do limitu na připojení nepočítá.
            delay(SYNC_MS)
            onState(HrConnectionState.Connecting)
            block({ onState(HrConnectionState.Connected(null)) }, onBeat)
        }
    }

    private class World(test: TestScope, watch: Watch) {
        private val scope = CoroutineScope(test.backgroundScope.coroutineContext + UnconfinedTestDispatcher(test.testScheduler))
        private val now = { test.testScheduler.currentTime }
        val standard = Standard()
        val source = WatchFirstHrSource(standard, watch, scope, now)
        val controller = MorningHrvController(source, scope, now)
        val snapshot get() = controller.snapshot.value!!
        val rejected get() = assertIs<MorningHrvOutcome.Rejected>(snapshot.outcome).reason
    }

    @Test
    fun connectedDeviceWithoutHeartRateEndsAndDisconnects() = runTest {
        val w = World(this, Watch(supported = false))
        w.controller.start(device, MorningHrvConfig())
        delay(5_000)
        w.standard.state.value = HrConnectionState.Connected("hodinky")
        delay(11_000)
        assertTrue(w.snapshot.silent)
        w.standard.state.value = HrConnectionState.Connected("hodinky", batteryPercent = 80)
        delay(78_000)
        assertEquals(MorningHrvPhase.WAITING_FOR_SIGNAL, w.snapshot.phase)
        delay(2_000)
        assertEquals(MorningHrvRejectReason.NO_SIGNAL, w.rejected)
        assertEquals(HrConnectionState.Idle, w.controller.connection.value, "spojení se ukončí")
    }

    @Test
    fun beatsReadFromTheWatchGiveAResultWithoutBroadcasting() = runTest {
        val w = World(this, Watch(supported = true) { ready, beat ->
            ready()
            var k = 0
            while (true) {
                val rr = if (k++ % 2 == 0) 1_000.0 else 1_040.0
                delay(rr.toLong())
                // Jediný vynechaný úder by se z času příchodu nepoznal, hodinky ho ale ohlásí samy.
                beat(WatchBeat(rr, 59, lostBefore = if (k == 100) 1 else 0))
            }
        })
        w.controller.start(device, MorningHrvConfig(measureMs = 120_000))
        delay(SYNC_MS + 10_000)
        assertTrue(w.source.direct.value)
        delay(145_000)
        val metrics = assertIs<MorningHrvOutcome.Accepted>(w.snapshot.outcome).metrics
        assertEquals(40.0, metrics.rmssdMs, 0.01)
        assertEquals(1, metrics.missingBeats)
        assertEquals(0, w.standard.connects)
    }

    @Test
    fun refusedWatchFallsBackToBroadcastAndHeartRateWithoutIntervalsEndsSoon() = runTest {
        val w = World(this, Watch(supported = true) { ready, _ ->
            ready()
            delay(30_000)
            error("hodinky nic neposlaly")
        })
        w.controller.start(device, MorningHrvConfig())
        delay(SYNC_MS + 31_000)
        assertFalse(w.source.direct.value)
        assertEquals("hodinky nic neposlaly", w.source.directFailure.value)
        assertEquals(1, w.standard.connects)
        // Druhá cesta má na připojení a na první tep zase celý limit.
        delay(18_000)
        w.standard.state.value = HrConnectionState.Connected("hodinky")
        delay(80_000)
        assertEquals(MorningHrvPhase.WAITING_FOR_SIGNAL, w.snapshot.phase)
        val beats = backgroundScope.launch { while (true) { w.standard.beat(); delay(1_000) } }
        delay(12_000)
        assertTrue(w.snapshot.noRrWarning)
        delay(10_000)
        assertEquals(MorningHrvRejectReason.NO_RR_INTERVALS, w.rejected)
        beats.cancel()
    }

    @Test
    fun watchThatHangsWhileConnectingIsReplacedByTheStandardWay() = runTest {
        val w = World(this, Watch(supported = true) { _, _ -> awaitCancellation() })
        w.controller.start(device, MorningHrvConfig())
        delay(SYNC_MS + 19_000)
        assertEquals(0, w.standard.connects)
        delay(2_000)
        assertEquals(1, w.standard.connects)
        delay(21_000)
        assertIs<HrConnectionState.Failed>(w.controller.connection.value)
        assertEquals(MorningHrvRejectReason.DISCONNECTED, w.rejected)
    }

    private companion object {
        const val SYNC_MS = 25_000L
    }

    @Test
    fun recoveryAfterTheButtonNeedsNoBeatTimesAndDisconnectsAtTheEnd() = runTest {
        val scope = CoroutineScope(backgroundScope.coroutineContext + UnconfinedTestDispatcher(testScheduler))
        val standard = Standard()
        val controller = HrRecoveryController(standard, scope) { testScheduler.currentTime }
        controller.start(device, HrRecoverySession())
        standard.state.value = HrConnectionState.Connected("pás")
        repeat(60) { delay(1_000); standard.beat(bpm = minOf(150, 90 + 2 * it)) }
        controller.markStop()
        repeat(130) { delay(1_000); standard.beat(bpm = 150 - it / 2) }
        val result = assertIs<HrRecoveryOutcome.Accepted>(controller.snapshot.value!!.outcome).recovery
        assertEquals(29, result.drop, "$result")
        assertEquals(HrConnectionState.Idle, standard.state.value)
    }
}
