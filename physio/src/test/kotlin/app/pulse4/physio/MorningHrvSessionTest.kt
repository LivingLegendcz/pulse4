package app.pulse4.physio

import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import java.util.Random
import kotlin.math.PI
import kotlin.math.sin
import kotlin.math.sqrt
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

    /** Hodinky: jeden úder za sekundu; [lostAt] = sekunda → kolik úderů před ní hodinky vynechaly (a mlčely). */
    private fun watchRun(lostAt: Map<Int, Int>, untilS: Int): MorningHrvSession {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        val silent = lostAt.flatMap { (at, lost) -> (at - lost until at).toList() }.toSet()
        for (t in 1..untilS) {
            val now = t * 1_000L
            if (t in silent) s.tick(now) else s.onMeasurement(HeartRateMeasurement(60, SensorContact.NOT_SUPPORTED, null, listOf(1_000.0 + t % 2 * 40), now, lostAt[t] ?: 0), now)
        }
        return s
    }

    @Test fun `measuring starts only once the watch stops leaving out beats`() {
        // Jako fenix 7 2027-01-01: výpadek přes konec plánovaného ustálení, další ve 39. a 51. sekundě.
        val lost = mapOf(10 to 2, 32 to 13, 39 to 2, 51 to 1)
        val settling = watchRun(lost, 60)
        assertEquals(MorningHrvPhase.SETTLING, settling.currentPhase)
        assertTrue(settling.snapshot(60_000).settlingLonger)
        val out = assertIs<MorningHrvOutcome.Accepted>(watchRun(lost, 190).result)
        assertEquals(66_000, out.startUtcMs)
        assertEquals(186_000, out.endUtcMs, "měří se plná délka")
        assertEquals(0, out.metrics.missingBeats)
        assertEquals(Quality.OK, out.quality)
    }

    @Test fun `dropouts that never stop or come later stay in the result`() {
        val late = assertIs<MorningHrvOutcome.Accepted>(watchRun(mapOf(90 to 3), 160).result)
        assertEquals(31_000, late.startUtcMs)
        assertEquals(3, late.metrics.missingBeats)
        // Čekání má strop: 30 s ustálení a nejvýš minuta navíc.
        val constant = assertIs<MorningHrvOutcome.Accepted>(watchRun((10..220 step 10).associateWith { 1 }, 215).result)
        assertEquals(91_000, constant.startUtcMs)
        assertTrue(constant.metrics.missingBeats >= 11)
        assertEquals(Quality.ESTIMATED, constant.quality)
    }

    @Test fun `no rr intervals is rejected with a dedicated reason and warns early`() {
        val s = MorningHrvSession(cfg)
        s.start(0)
        val strap = FakeStrap(s, 0, sendRr = false)
        strap.runFor(12_000)
        assertTrue(s.snapshot(strap.nowMs).noRrWarning)
        strap.runFor(8_000)
        assertEquals(MorningHrvPhase.SETTLING, s.currentPhase)
        strap.runFor(1_000)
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

    /** Sinusová dechová arytmie: 60 bpm, 4,5 úderu na dech, ±6 % (žádný artefakt). */
    private fun breathingBeat(k: Int): Double = 1000.0 + 60.0 * sin(2.0 * PI * k / 4.5)

    /** Ustálení: 31 zpráv po sekundě s jedním intervalem 1000 ms; vrací čas další zprávy. */
    private fun settle(s: MorningHrvSession): Long {
        s.start(0)
        var now = 1_000L
        repeat(31) {
            s.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(1000.0)), now)
            now += 1_000
        }
        assertEquals(MorningHrvPhase.MEASURING, s.currentPhase)
        return now
    }

    private fun rmssdOfAdjacent(values: List<Double>, beatIndex: List<Int>): Pair<Double, Int> {
        var sumSq = 0.0
        var pairs = 0
        for (i in 1 until values.size) {
            if (beatIndex[i] == beatIndex[i - 1] + 1) {
                val d = values[i] - values[i - 1]
                sumSq += d * d
                pairs++
            }
        }
        return sqrt(sumSq / pairs) to pairs
    }

    @Test fun `beats dropped for lost contact are not paired across the gap and lower the quality`() {
        val s = MorningHrvSession(MorningHrvConfig(measureMs = 180_000))
        var now = settle(s)
        // Jeden úder na zprávu; každá 11. zpráva hlásí ztrátu kontaktu (9 % zpráv, pod prahem CONTACT_LOST).
        val keptValue = ArrayList(s.measuredRrMs)
        val keptIndex = ArrayList((-keptValue.size until 0).toList())
        var k = 0
        var dropped = 0
        while (s.currentPhase == MorningHrvPhase.MEASURING) {
            val rr = breathingBeat(k)
            val contact = if (k % 11 == 7) SensorContact.NOT_DETECTED else SensorContact.DETECTED
            val before = s.measuredRrMs.size
            s.onMeasurement(HeartRateMeasurement(60, contact, null, listOf(rr)), now)
            if (s.measuredRrMs.size > before) { keptIndex += k; keptValue += rr } else if (s.currentPhase == MorningHrvPhase.MEASURING) dropped++
            k++
            now += 1_000
        }
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertEquals(keptValue, s.measuredRrMs)
        val (expected, pairs) = rmssdOfAdjacent(keptValue, keptIndex)
        // Přes mezeru se nepočítá žádný rozdíl: 54,4 ms ze 147 skutečně sousedních dvojic (spojená řada dávala 58,0 ms ze 163).
        assertEquals(147, pairs)
        assertEquals(pairs, out.metrics.pairCount)
        assertEquals(expected, out.metrics.rmssdMs, 1e-9)
        assertEquals(54.4, out.metrics.rmssdMs, 0.05)
        // Zahozené údery se počítají do kvality: 16 ze 179 je 8,9 %, tedy už ne OK.
        assertEquals(16, dropped)
        assertEquals(dropped, out.metrics.missingBeats)
        assertEquals(dropped.toDouble() / (keptValue.size + dropped), out.metrics.artifactRatio, 1e-9)
        assertEquals(Quality.ESTIMATED, out.quality)
        assertTrue(MorningHrvWarning.ELEVATED_ARTIFACTS in out.warnings)
    }

    @Test fun `beats that never arrived are found from elapsed time`() {
        val s = MorningHrvSession(MorningHrvConfig(measureMs = 180_000))
        var now = settle(s)
        val keptValue = ArrayList(s.measuredRrMs)
        val keptIndex = ArrayList((-keptValue.size until 0).toList())
        var k = 0
        while (s.currentPhase == MorningHrvPhase.MEASURING) {
            // Tři zprávy (tři údery) se ztratí cestou: aplikace je nikdy neuvidí, kontakt je pořád v pořádku.
            val lost = k in 60..62
            if (!lost) {
                val rr = breathingBeat(k)
                val before = s.measuredRrMs.size
                s.onMeasurement(HeartRateMeasurement(60, SensorContact.DETECTED, null, listOf(rr)), now)
                if (s.measuredRrMs.size > before) { keptIndex += k; keptValue += rr }
            } else {
                s.tick(now)
            }
            k++
            now += 1_000
        }
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        val (expected, pairs) = rmssdOfAdjacent(keptValue, keptIndex)
        assertEquals(pairs, out.metrics.pairCount)
        assertEquals(expected, out.metrics.rmssdMs, 1e-9)
        assertEquals(3, out.metrics.missingBeats)
        assertEquals(Quality.OK, out.quality, "tři chybějící údery ze 180 kvalitu nesnižují")
    }

    @Test fun `irregular delivery of notifications does not create gaps`() {
        val s = MorningHrvSession(MorningHrvConfig(measureMs = 180_000))
        settle(s)
        // Údery 1150 ± 80 ms; zprávy chodí po sekundě s kolísáním ±120 ms a nesou údery dokončené před odesláním.
        val jitter = Random(8)
        var beatTime = 31_000.0
        var k = 0
        var notification = 31_000L
        while (s.currentPhase == MorningHrvPhase.MEASURING) {
            notification += 1_000
            val delivered = ArrayList<Double>()
            while (true) {
                val rr = 1150.0 + 80.0 * sin(2.0 * PI * k / 6.0)
                if (beatTime + rr > notification) break
                beatTime += rr
                delivered += rr
                k++
            }
            val arrival = notification + (jitter.nextInt(241) - 120)
            s.onMeasurement(HeartRateMeasurement(52, SensorContact.DETECTED, null, delivered), arrival)
        }
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertEquals(0, out.metrics.missingBeats)
        assertEquals(out.metrics.totalBeats - 1, out.metrics.pairCount)
        assertEquals(Quality.OK, out.quality)
    }

    @Test fun `clean slow breathing recording of a high HRV athlete is accepted as reliable`() {
        // 44–59 bpm během jednoho dechu (8 úderů na dech, ±15 %), RMSSD 98 ms. Původní filtr označil 25 % úderů
        // za artefakty a měření odmítl.
        val s = MorningHrvSession(MorningHrvConfig(measureMs = 180_000))
        s.start(0)
        var now = 1_000L
        var k = 0
        while (s.currentPhase != MorningHrvPhase.FINISHED) {
            val rr = 1200.0 * (1.0 + 0.15 * sin(2.0 * PI * k++ / 8.0))
            now += rr.toLong()
            s.onMeasurement(HeartRateMeasurement((60_000 / rr).toInt(), SensorContact.DETECTED, null, listOf(rr)), now)
            check(k < 1_000) { "měření neskončilo" }
        }
        val out = assertIs<MorningHrvOutcome.Accepted>(s.result)
        assertEquals(Quality.OK, out.quality)
        assertEquals(0.0, out.metrics.artifactRatio)
        val measured = s.measuredRrMs
        val plain = sqrt((1 until measured.size).sumOf { (measured[it] - measured[it - 1]) * (measured[it] - measured[it - 1]) } / (measured.size - 1))
        assertEquals(plain, out.metrics.rmssdMs, 1e-9)
        assertTrue(out.metrics.rmssdMs in 96.0..99.0, "RMSSD ${out.metrics.rmssdMs}")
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

    @Test fun `connected device that sends no heartbeat gets a hint and then ends the waiting`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        // Připojování má vlastní limit v aplikaci, čekání na tep běží až od připojení.
        s.tick(99_000)
        assertFalse(s.snapshot(99_000).silent)
        s.signal.onConnected(100_000)
        s.signal.onConnecting()
        s.signal.onConnected(200_000)
        s.signal.onConnected(205_000)
        assertFalse(s.snapshot(209_999).silent)
        assertTrue(s.snapshot(210_000).silent)
        // Nulový tep bez intervalů není první tep.
        s.onMeasurement(HeartRateMeasurement(0, SensorContact.NOT_DETECTED, null, emptyList()), 250_000)
        s.tick(289_999)
        assertEquals(MorningHrvPhase.WAITING_FOR_SIGNAL, s.currentPhase)
        s.tick(290_000)
        assertEquals(MorningHrvRejectReason.NO_SIGNAL, assertIs<MorningHrvOutcome.Rejected>(s.result).reason)
        assertFalse(s.snapshot(290_000).silent)
    }

    @Test fun `late first heartbeat still starts the measurement`() {
        val s = MorningHrvSession(cfg).also { it.start(0) }
        s.signal.onConnected(0)
        s.tick(80_000)
        FakeStrap(s, 80_000).runFor(160_000)
        assertEquals(Quality.OK, assertIs<MorningHrvOutcome.Accepted>(s.result).quality)
    }

    @Test fun `heartbeat that stops while connected ends early with what was measured`() {
        fun silentAfter(ms: Long) = MorningHrvSession(cfg).also {
            it.start(0)
            it.signal.onConnected(0)
            val last = FakeStrap(it, 0).apply { runFor(ms) }.nowMs
            assertTrue(it.snapshot(last + 10_000).silent)
            it.tick(last + 29_999)
            assertNull(it.result)
            it.tick(last + 30_000)
        }
        assertEquals(MorningHrvRejectReason.SIGNAL_LOST, assertIs<MorningHrvOutcome.Rejected>(silentAfter(20_000).result).reason)
        val out = assertIs<MorningHrvOutcome.Accepted>(silentAfter(31_000 + 70_000).result)
        assertEquals(101_000, out.endUtcMs, "ticho na konci se do měření nepočítá")
        assertTrue(MorningHrvWarning.SHORTENED in out.warnings)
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
}
