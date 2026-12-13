package app.pulse4.physio

import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MorningHrvSessionTest {
    private val cfg = MorningHrvConfig(settleMs = 30_000, measureMs = 120_000, minPairs = 60, minMeasureMs = 60_000)

    /** Simuluje pás, který každou sekundu pošle tep a RR intervaly odpovídající uplynulému času. */
    private class FakeStrap(
        val session: MorningHrvSession,
        var nowMs: Long,
        val rrPattern: List<Double> = listOf(1000.0, 1040.0, 980.0, 1020.0),
        val contact: SensorContact = SensorContact.DETECTED,
        val sendRr: Boolean = true,
    ) {
        private var beat = 0
        private var carryMs = 0.0

        fun runFor(ms: Long, artifactEvery: Int = 0) {
            val end = nowMs + ms
            while (nowMs < end) {
                nowMs += 1000
                carryMs += 1000.0
                val rr = ArrayList<Double>()
                while (true) {
                    val next = rrPattern[beat % rrPattern.size]
                    if (carryMs < next) break
                    carryMs -= next
                    beat++
                    rr += if (artifactEvery > 0 && beat % artifactEvery == 0) next * 2 else next
                }
                session.onMeasurement(HeartRateMeasurement(60, contact, null, if (sendRr) rr else emptyList()), nowMs)
            }
        }
    }

    @Test fun `full protocol settles then measures and accepts a clean recording`() {
        val s = MorningHrvSession(cfg)
        s.start(0)
        assertEquals(MorningHrvPhase.WAITING_FOR_SIGNAL, s.currentPhase)
        val strap = FakeStrap(s, 5_000)
        strap.runFor(1_000)
        assertEquals(MorningHrvPhase.SETTLING, s.currentPhase)
        strap.runFor(30_000)
        assertEquals(MorningHrvPhase.MEASURING, s.currentPhase)
        val mid = s.snapshot(strap.nowMs + 500)
        assertEquals(120_000, mid.phaseTotalMs)
        strap.runFor(121_000)
        assertEquals(MorningHrvPhase.FINISHED, s.currentPhase)
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertEquals(Quality.OK, out.quality)
        assertTrue(out.warnings.isEmpty())
        assertEquals(36_000, out.startUtcMs)
        assertEquals(156_000, out.endUtcMs)
        // RR vzor 1000, 1040, 980, 1020 → rozdíly 40, 60, 40, 20 dokola.
        assertTrue(out.metrics.rmssdMs in 38.0..46.0, "RMSSD ${out.metrics.rmssdMs}")
        assertTrue(out.metrics.pairCount >= 110)
        // Data z ustálení se nepočítají: ~120 úderů za 2 minuty, ne 150.
        assertTrue(s.measuredRrMs.size in 115..122)
    }

    @Test fun `no rr intervals is rejected with a dedicated reason and warns early`() {
        val s = MorningHrvSession(cfg)
        s.start(0)
        val strap = FakeStrap(s, 0, sendRr = false)
        strap.runFor(31_000 + 16_000)
        assertTrue(s.snapshot(strap.nowMs).noRrWarning)
        strap.runFor(120_000)
        val out = assertIs<MorningHrvOutcome.Rejected>(s.result)
        assertEquals(MorningHrvRejectReason.NO_RR_INTERVALS, out.reason)
    }

    @Test fun `heavy artifacts are rejected, moderate ones estimated, elevated ones suspect`() {
        val heavy = MorningHrvSession(cfg).also { it.start(0) }
        FakeStrap(heavy, 0).apply { runFor(31_000); runFor(121_000, artifactEvery = 3) }
        assertEquals(MorningHrvRejectReason.TOO_MANY_ARTIFACTS, assertIs<MorningHrvOutcome.Rejected>(heavy.result).reason)

        val moderate = MorningHrvSession(cfg).also { it.start(0) }
        FakeStrap(moderate, 0).apply { runFor(31_000); runFor(121_000, artifactEvery = 12) }
        val out = assertIs<MorningHrvOutcome.Accepted>(moderate.result)
        assertEquals(Quality.ESTIMATED, out.quality)
        assertTrue(MorningHrvWarning.ELEVATED_ARTIFACTS in out.warnings)
        // Vyřazené dvojnásobné intervaly RMSSD nezkreslí.
        assertTrue(out.metrics.rmssdMs in 38.0..48.0, "RMSSD ${out.metrics.rmssdMs}")

        val elevated = MorningHrvSession(cfg.copy(measureMs = 180_000)).also { it.start(0) }
        FakeStrap(elevated, 0).apply { runFor(31_000); runFor(181_000, artifactEvery = 6) }
        val e = assertIs<MorningHrvOutcome.Accepted>(elevated.result)
        assertTrue(e.metrics.artifactRatio in 0.15..0.20, "artefakty ${e.metrics.artifactRatio}")
        assertEquals(Quality.SUSPECT, e.quality)
    }

    @Test fun `lost skin contact drops rr and rejects`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        FakeStrap(s, 0, contact = SensorContact.NOT_DETECTED).runFor(160_000)
        assertEquals(MorningHrvRejectReason.NO_RR_INTERVALS, assertIs<MorningHrvOutcome.Rejected>(s.result).reason)
    }

    @Test fun `brief contact loss does not pair intervals across the gap`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        // Ustálení + první polovina stabilní na 900 ms (RMSSD = 0).
        FakeStrap(s, 0, rrPattern = listOf(900.0)).runFor(31_000 + 60_000)
        // Krátký výpadek kontaktu (3 s, pod prahem 10 % zpráv).
        FakeStrap(s, 91_000, rrPattern = listOf(900.0), contact = SensorContact.NOT_DETECTED).runFor(3_000)
        // Druhá polovina stabilní na 1050 ms (RMSSD uvnitř segmentu = 0; přes mezeru by byl skok 150 ms!).
        FakeStrap(s, 94_000, rrPattern = listOf(1050.0)).runFor(60_000)
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertEquals(0.0, out.metrics.rmssdMs, 1e-9, "Rozdíl přes mezeru kontaktu se nesmí započítat")
    }

    @Test fun `early finish evaluates when long enough, otherwise rejects`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        val strap = FakeStrap(s, 0)
        strap.runFor(31_000 + 90_000)
        s.finishEarly(strap.nowMs)
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertTrue(MorningHrvWarning.SHORTENED in out.warnings)
        assertEquals(Quality.OK, out.quality)

        val short = MorningHrvSession(cfg).also { it.start(0) }
        val strap2 = FakeStrap(short, 0)
        strap2.runFor(31_000 + 20_000)
        short.finishEarly(strap2.nowMs)
        assertEquals(MorningHrvRejectReason.TOO_FEW_BEATS, assertIs<MorningHrvOutcome.Rejected>(short.result).reason)
    }

    @Test fun `disconnect keeps a long enough recording`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        val strap = FakeStrap(s, 0)
        strap.runFor(31_000 + 70_000)
        s.onDisconnected(strap.nowMs)
        assertIs<MorningHrvOutcome.Accepted>(s.result)

        val early = MorningHrvSession(cfg).also { it.start(0) }
        FakeStrap(early, 0).runFor(10_000)
        early.onDisconnected(10_000)
        assertEquals(MorningHrvRejectReason.DISCONNECTED, assertIs<MorningHrvOutcome.Rejected>(early.result).reason)
    }

    @Test fun `tick finishes measuring even when notifications stop`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        val strap = FakeStrap(s, 0)
        strap.runFor(31_000 + 100_000)
        assertEquals(MorningHrvPhase.MEASURING, s.currentPhase)
        s.tick(strap.nowMs + 30_000)
        assertEquals(MorningHrvPhase.FINISHED, s.currentPhase)
        assertIs<MorningHrvOutcome.Accepted>(s.result)
    }

    @Test fun `cancel and measurements after finish are ignored`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        s.cancel(1)
        assertEquals(MorningHrvRejectReason.CANCELLED, assertIs<MorningHrvOutcome.Rejected>(s.result).reason)
        s.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(1000.0)), 2)
        assertEquals(MorningHrvPhase.FINISHED, s.currentPhase)
    }

    @Test fun `observation round trip keeps details and uses morning metric`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        FakeStrap(s, 0).runFor(160_000)
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        val obs = MorningHrvRecord.observation(out, "Polar H10; A=B", "Europe/Prague", "2026-12-12")
        assertEquals(MetricType.HRV_MORNING, obs.type)
        assertEquals(Provider.BLE_HEART_RATE, obs.provider)
        assertEquals("2026-12-12", obs.localDate)
        assertEquals(out.startUtcMs, obs.startUtcMs)
        assertEquals(obs.id, MorningHrvRecord.observation(out, "x", "UTC", "2026-12-12").id, "ID je deterministické podle začátku")
        val d = assertNotNull(MorningHrvRecord.parseOrigin(obs.origin))
        assertEquals("Polar H10  A B", d.device)
        assertEquals(120L, d.durationS)
        assertEquals(out.metrics.acceptedBeats, d.beats)
        assertNotNull(d.meanHrBpm)
        assertEquals(out.metrics.pnn50, d.pnn50!!, 0.001)
        assertNull(MorningHrvRecord.parseOrigin("garmin"))
        assertNull(MorningHrvRecord.parseOrigin(null))
    }

    @Test fun `trend band needs a week of history`() {
        val today = LocalDate.of(2026, 12, 12)
        val few = (1..5).associate { today.minusDays(it.toLong()) to 50.0 } + (today to 30.0)
        val e1 = MorningHrvTrend.evaluate(few, today)
        assertEquals(MorningHrvTrend.Status.NOT_ENOUGH_DATA, e1.status)
        assertNotNull(e1.baseline7Ms)

        val hist = (1..20).associate { today.minusDays(it.toLong()) to if (it % 2 == 0) 48.0 else 52.0 }
        assertEquals(MorningHrvTrend.Status.BELOW, MorningHrvTrend.evaluate(hist + (today to 35.0), today).status)
        assertEquals(MorningHrvTrend.Status.WITHIN, MorningHrvTrend.evaluate(hist + (today to 50.0), today).status)
        val above = MorningHrvTrend.evaluate(hist + (today to 70.0), today)
        assertEquals(MorningHrvTrend.Status.ABOVE, above.status)
        assertTrue(above.normalLowMs!! < 50.0 && above.normalHighMs!! > 50.0)
        assertFalse(above.historyCount < MorningHrvTrend.MIN_HISTORY)
    }
}
