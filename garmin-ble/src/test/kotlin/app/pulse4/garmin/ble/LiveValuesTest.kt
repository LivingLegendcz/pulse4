package app.pulse4.garmin.ble

import app.pulse4.domain.MetricType
import app.pulse4.garmin.ble.sim.FakeGarminWatch
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
                MlService.REALTIME_CALORIES to LeWriter().u32(2_150).u32(310).toByteArray(),
                MlService.REALTIME_FLOORS to LeWriter().u16(7).u16(5).u16(10).toByteArray(),
                MlService.REALTIME_INTENSITY to ByteArray(6) + LeWriter().u32(95).u32(150).toByteArray(),
            ),
        )
        val s = LiveValueReader(w, clientId = 77) { now }.read()
        assertEquals(List(5) { 62.0 }, s.heartRate.map { it.value })
        assertEquals(8_421L, s.steps)
        assertEquals(71, s.bodyBattery)
        assertEquals(14, s.respiration)
        assertEquals(mapOf(MetricType.CALORIES to 2_150L, MetricType.ACTIVE_CALORIES to 310L, MetricType.FLOORS to 7L, MetricType.INTENSITY_MINUTES to 95L), s.totals)
        assertTrue(w.liveChannels.isEmpty(), "kanály se mají po čtení zavřít")
        assertFalse(w.closedAll, "cizí kanály se nesmí zavírat")
        assertEquals(emptyList(), w.violations)

        val rows = GarminDirectMapper.map(s.toHealth(), "acc", "Europe/Prague", "fenix 7")
        assertEquals(setOf(MetricType.HEART_RATE, MetricType.STEPS, MetricType.BODY_BATTERY, MetricType.RESPIRATION) + s.totals.keys, rows.map { it.type }.toSet())
        assertEquals(8_421.0, rows.single { it.type == MetricType.STEPS }.value)
    }

    @Test fun `refusal by status 3 names the pair to try next`() {
        fun answer(status: Int, low: Int, high: Int) = MlMgmt.RegisterResponse(1, MlService.REALTIME_HR.code, status, low, high).tryOn
        assertEquals(GarminGatt.RX_NOTIFY_V2, answer(MlRegisterStatus.ALREADY_IN_USE, 0x10, 0x28))
        assertEquals(listOf(null, null), listOf(answer(MlRegisterStatus.ALREADY_IN_USE, 0, 0), answer(MlRegisterStatus.SUCCESS, 0x10, 0x28)))
    }

    @Test fun `refused services and unknown values leave the fields empty`() = runTest {
        val w = watch(mapOf(MlService.REALTIME_BODY_BATTERY to byteArrayOf(127), MlService.REALTIME_RESPIRATION to byteArrayOf(-1), MlService.REALTIME_STEPS to byteArrayOf(1)))
        val s = LiveValueReader(w, clientId = 77) { now }.read(collectMs = 1_000)
        assertTrue(s.isEmpty)
        assertEquals(setOf(MlService.REALTIME_HR) + LiveValueReader.TOTALS.keys, s.refused.keys)
        assertTrue(w.liveChannels.isEmpty())
        assertTrue(GarminDirectMapper.map(s.toHealth(), "acc", "Europe/Prague", null).isEmpty())
    }

    @Test fun `beats come from their own channel and the channels are closed afterwards`() = runTest {
        val w = watch(mapOf(MlService.REALTIME_HR to byteArrayOf(0, 58, 48), MlService.REALTIME_HRV to LeWriter().u16(1_034).toByteArray()))
        val beats = ArrayList<Pair<Double, Int?>>()
        var ready = false
        val reading = launch { WatchBeatReader(w, clientId = 77).read(onReady = { ready = true }) { beats += it.rrMs to it.bpm } }
        delay(2_000)
        assertTrue(ready)
        assertEquals(setOf(MlService.REALTIME_HR, MlService.REALTIME_HRV), w.liveChannels.values.toSet())
        reading.cancelAndJoin()
        assertEquals(listOf<Pair<Double, Int?>>(1_034.0 to null), beats)
        assertTrue(w.liveChannels.isEmpty())
        assertFalse(w.closedAll)
        assertEquals(emptyList(), w.violations)
    }

    @Test fun `beats the watch left out are counted from its own clock`() = runTest {
        // Hodiny úderu běží 4096× za sekundu a po 2^32 začnou znovu od nuly.
        fun packet(rrMs: Int, atMs: Long) = LeWriter().u16(rrMs).u32((0xFFFF_F000L + atMs * 4096 / 1000) and 0xFFFF_FFFFL).toByteArray()
        val w = watch(mapOf(MlService.REALTIME_HR to byteArrayOf(0, 58, 48), MlService.REALTIME_HRV to packet(900, 0)))
        val lost = ArrayList<Int?>()
        val reading = launch { WatchBeatReader(w, clientId = 77).read { lost += it.lostBefore } }
        delay(1_000)
        val handle = w.liveChannels.entries.first { it.value == MlService.REALTIME_HRV }.key.toByte()
        // Navazující úder, jeden vynechaný, pět vynechaných, paket bez času.
        for (p in listOf(packet(950, 950), packet(900, 2_750), packet(880, 8_030), LeWriter().u16(900).toByteArray())) w.notifyRaw(byteArrayOf(handle) + p)
        delay(1_000)
        reading.cancelAndJoin()
        assertEquals(listOf(null, 0, 1, 5, null), lost)
    }

    @Test fun `watch that refuses or stays silent says so`() = runTest {
        suspend fun reason(live: Map<MlService, ByteArray>) = watch(live).let { w ->
            assertFailsWith<WatchBeatsUnavailableException> { WatchBeatReader(w, clientId = 77).read { } }.message!!.also { assertTrue(w.liveChannels.isEmpty()) }
        }
        assertTrue("nepovolily" in reason(emptyMap()))
        // Nula není úder.
        assertTrue("žádný úder" in reason(mapOf(MlService.REALTIME_HRV to byteArrayOf(0, 0), MlService.REALTIME_HR to byteArrayOf(0, 58, 48))))
    }
}
