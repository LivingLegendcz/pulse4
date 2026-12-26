package app.pulse4.garmin.ble

import app.pulse4.domain.MetricType
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class LiveValuesTest {
    private val now = 1_797_100_000_000L

    private fun watch(live: Map<MlService, ByteArray>) = FakeGarminWatch(files = emptyList(), gfdiHeldByOtherClient = true, live = live)

    @Test fun `live values are read while another app holds the file channel`() = runTest {
        val w = watch(
            mapOf(
                MlService.REALTIME_HR to byteArrayOf(0, 62, 48),
                MlService.REALTIME_STEPS to LeWriter().u32(8_421).u32(10_000).toByteArray(),
                MlService.REALTIME_BODY_BATTERY to byteArrayOf(71),
                MlService.REALTIME_RESPIRATION to byteArrayOf(14),
            ),
        )
        val s = LiveValueReader(w, clientId = 77) { now }.read()
        assertEquals(List(5) { 62.0 }, s.heartRate.map { it.value })
        assertEquals(8_421L, s.steps)
        assertEquals(71, s.bodyBattery)
        assertEquals(14, s.respiration)
        assertTrue(w.liveChannels.isEmpty(), "kanály se mají po čtení zavřít")
        assertFalse(w.closedAll, "cizí kanály se nesmí zavírat")
        assertEquals(emptyList(), w.violations)

        val rows = GarminDirectMapper.map(s.toHealth(), "acc", "Europe/Prague", "fenix 7")
        assertEquals(setOf(MetricType.HEART_RATE, MetricType.STEPS, MetricType.BODY_BATTERY, MetricType.RESPIRATION), rows.map { it.type }.toSet())
        assertEquals(8_421.0, rows.single { it.type == MetricType.STEPS }.value)
    }

    @Test fun `refused services and unknown values leave the fields empty`() = runTest {
        val w = watch(mapOf(MlService.REALTIME_BODY_BATTERY to byteArrayOf(127), MlService.REALTIME_RESPIRATION to byteArrayOf(-1), MlService.REALTIME_STEPS to byteArrayOf(1)))
        val s = LiveValueReader(w, clientId = 77) { now }.read(collectMs = 1_000)
        assertTrue(s.isEmpty)
        assertEquals(setOf(MlService.REALTIME_HR), s.refused.keys)
        assertTrue(w.liveChannels.isEmpty())
        assertTrue(GarminDirectMapper.map(s.toHealth(), "acc", "Europe/Prague", null).isEmpty())
    }
}
