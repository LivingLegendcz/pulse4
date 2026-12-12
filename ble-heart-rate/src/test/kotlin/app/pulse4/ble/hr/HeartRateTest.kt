package app.pulse4.ble.hr

import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HeartRateTest {
    private fun b(vararg v: Int) = ByteArray(v.size) { v[it].toByte() }

    @Test fun `uint8 heart rate without extras`() {
        val m = assertNotNull(HeartRateMeasurement.parse(b(0x00, 72)))
        assertEquals(72, m.bpm)
        assertEquals(SensorContact.NOT_SUPPORTED, m.contact)
        assertNull(m.energyKj)
        assertTrue(m.rrMs.isEmpty())
    }

    @Test fun `uint16 heart rate, contact detected, energy and two rr intervals`() {
        // příznaky 0x1F: u16 tep, kontakt podporován + detekován, energie, RR
        val m = assertNotNull(HeartRateMeasurement.parse(b(0x1F, 0x2C, 0x01, 0x10, 0x00, 0x00, 0x04, 0x00, 0x02)))
        assertEquals(300, m.bpm)
        assertEquals(SensorContact.DETECTED, m.contact)
        assertEquals(16, m.energyKj)
        assertEquals(listOf(1000.0, 500.0), m.rrMs)
    }

    @Test fun `contact not detected and rr without energy`() {
        val m = assertNotNull(HeartRateMeasurement.parse(b(0x14, 60, 0x00, 0x04)))
        assertEquals(SensorContact.NOT_DETECTED, m.contact)
        assertEquals(listOf(1000.0), m.rrMs)
    }

    @Test fun `truncated packets never throw`() {
        assertNull(HeartRateMeasurement.parse(ByteArray(0)))
        assertNull(HeartRateMeasurement.parse(b(0x01, 0x40)))
        assertNull(HeartRateMeasurement.parse(b(0x08, 60, 0x01)))
        // Lichý zbytek RR se ignoruje.
        assertEquals(listOf(1000.0), HeartRateMeasurement.parse(b(0x10, 60, 0x00, 0x04, 0x07))?.rrMs)
    }

    @Test fun `body sensor location`() {
        assertEquals(BodySensorLocation.CHEST, BodySensorLocation.parse(b(1)))
        assertEquals(BodySensorLocation.WRIST, BodySensorLocation.parse(b(2)))
        assertNull(BodySensorLocation.parse(b(99)))
    }

    @Test fun `cleaner removes ectopic beat and out of range values`() {
        val rr = MutableList(40) { 1000.0 + (it % 3) * 10 }
        rr[10] = 600.0 // extrasystola
        rr[11] = 1400.0 // kompenzační pauza
        rr[20] = 250.0 // mimo meze
        val c = RrCleaner().clean(rr)
        assertEquals(3, c.artifacts)
        assertEquals(37, c.rrMs.size)
        assertEquals(7.5, c.artifactPct)
    }

    @Test fun `rmssd sdnn and pnn50 match hand computation`() {
        // Střídání 800/860 ms: rozdíly ±60 → RMSSD 60, pNN50 100 %.
        val rr = List(80) { if (it % 2 == 0) 800.0 else 860.0 }
        val r = assertNotNull(HrvCalculator(cleaner = RrCleaner(maxRelativeDeviation = 0.2)).compute(rr))
        assertEquals(60.0, r.rmssdMs, 1e-9)
        assertEquals(100.0, r.pnn50Pct, 1e-9)
        assertEquals(830.0, r.meanRrMs, 1e-9)
        val expectedSdnn = sqrt(80 * 30.0 * 30.0 / 79)
        assertEquals(expectedSdnn, r.sdnnMs, 1e-9)
        assertEquals(60_000.0 / 830.0, r.meanHr, 1e-9)
        assertEquals(0.0, r.artifactPct)
    }

    @Test fun `artifact breaks the successive pair instead of creating a jump`() {
        val rr = MutableList(80) { 1000.0 }
        rr[40] = 1500.0
        val r = assertNotNull(HrvCalculator().compute(rr))
        assertEquals(0.0, r.rmssdMs, 1e-9)
    }

    @Test fun `too short recording yields no result`() {
        assertNull(HrvCalculator().compute(List(20) { 1000.0 }))
        assertNull(HrvCalculator().compute(List(40) { 400.0 })) // 16 s čistého záznamu
    }

    @Test fun `session stops collecting after duration and maps to observations`() {
        val s = HrvSession(durationMs = 60_000)
        var t = 1_797_000_000_000L
        repeat(80) { i ->
            val rr = if (i % 2 == 0) 990.0 else 1010.0
            s.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(rr)), t)
            t += 1000
        }
        val p = s.progress(t)
        assertTrue(p.finished)
        val r = s.result()
        assertEquals(60, r.rrCount) // po 60 s se další RR nepřidávají
        val hrv = assertNotNull(r.hrv)
        assertEquals(20.0, hrv.rmssdMs, 1e-9)
        val obs = HrvSessionMapper.toObservations(r, Provider.MANUAL, "acc", "Europe/Prague", "Polar H10")
        assertEquals(listOf(MetricType.HRV, MetricType.HEART_RATE), obs.map { it.type })
        assertTrue(obs.all { it.quality == Quality.OK && it.origin == "Polar H10" && it.localDate == "2026-12-11" })
        assertEquals(obs.map { it.id }, HrvSessionMapper.toObservations(r, Provider.MANUAL, "acc", "Europe/Prague", "x").map { it.id })
    }

    @Test fun `lost contact pauses rr collection`() {
        val s = HrvSession(durationMs = 60_000)
        val p = s.onMeasurement(HeartRateMeasurement(60, SensorContact.NOT_DETECTED, null, listOf(1000.0)), 0)
        assertTrue(p.contactLost)
        assertEquals(0, p.beats)
    }

    @Test fun `quality thresholds`() {
        assertEquals(Quality.OK, HrvSessionMapper.quality(4.9))
        assertEquals(Quality.ESTIMATED, HrvSessionMapper.quality(5.0))
        assertEquals(Quality.SUSPECT, HrvSessionMapper.quality(15.0))
    }
}
