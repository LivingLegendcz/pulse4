package app.pulse4.analytics

import app.pulse4.analytics.Readiness.Daily
import app.pulse4.analytics.Readiness.Inputs
import app.pulse4.analytics.Readiness.Signal
import app.pulse4.analytics.Readiness.Verdict
import java.util.Random
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ReadinessTest {
    /** 29 dní střídavě průměr ± SD a dnešní hodnota. */
    private fun alternating(mean: Double, sd: Double, today: Double?) =
        Daily(today, List(29) { if (it % 2 == 0) mean + sd else mean - sd })

    private fun flat(value: Double, today: Double?, days: Int = 29) = Daily(today, List(days) { value })

    private fun inputs(vararg signals: Pair<Signal, Daily>) = Inputs(mapOf(*signals))

    @Test
    fun `the same relative HRV dip gives the same result at any absolute HRV level`() {
        // Oba jsou dnes přesně 1 SD pod svým běžným HRV; liší se jen úroveň (100 ms a 25 ms).
        val high = Readiness.evaluate(inputs(Signal.HRV to alternating(100.0, 15.0, today = 85.0)))
        val low = Readiness.evaluate(inputs(Signal.HRV to alternating(25.0, 4.0, today = 21.0)))
        assertEquals(low.verdict, high.verdict)
        assertEquals(Verdict.USUAL, high.verdict)
        assertTrue(abs(checkNotNull(high.score) - checkNotNull(low.score)) <= 1, "scores ${high.score} / ${low.score}")
        // −1 SD HRV stojí zhruba jednu váhu (4 body) od neutrálních 77.
        assertEquals(73, high.score)
    }

    @Test
    fun `no score without a baseline and no score without today's value`() {
        // První den po připojení hodinek: jedna hodnota klidového tepu, žádná historie.
        val firstDay = Readiness.evaluate(inputs(Signal.RESTING_HR to Daily(58.0, emptyList())))
        assertNull(firstDay.score)
        assertNull(firstDay.verdict)
        assertTrue(firstDay.collectingBaseline)
        assertEquals(0, firstDay.coreBaselineDays)

        // 13 dní je pořád málo, 14 už stačí.
        val thirteen = Readiness.evaluate(inputs(Signal.RESTING_HR to flat(55.0, today = 55.0, days = 13)))
        assertNull(thirteen.score)
        assertEquals(13, thirteen.coreBaselineDays)
        val fourteen = Readiness.evaluate(inputs(Signal.RESTING_HR to flat(55.0, today = 55.0, days = 14)))
        assertEquals(Readiness.NEUTRAL_SCORE, fourteen.score)
        assertEquals(Verdict.USUAL, fourteen.verdict)

        // Základna je, ale dnešní hodnota ještě nepřišla: žádné skóre a nejde o sbírání základny.
        val noToday = Readiness.evaluate(inputs(Signal.HRV to flat(60.0, today = null)))
        assertNull(noToday.score)
        assertFalse(noToday.coreToday)
        assertFalse(noToday.collectingBaseline)

        // Jen spánek a Body Battery bez HRV i tepu skóre nedají.
        val onlyVendorScores = Readiness.evaluate(
            inputs(Signal.SLEEP_SCORE to flat(80.0, today = 80.0), Signal.BODY_BATTERY_PEAK to flat(75.0, today = 75.0)),
        )
        assertNull(onlyVendorScores.score)
        assertEquals(Inputs.NONE.signals.size, 0)
        assertNull(Readiness.evaluate(Inputs.NONE).score)
    }

    @Test
    fun `each input is capped at two standard deviations`() {
        // Klidový tep o 15 bpm výš než obvykle (začínající infekce) při jinak nulovém rozptylu: strop −2 SD = −8 bodů,
        // což samo stačí na „pod běžným stavem“.
        val r = Readiness.evaluate(inputs(Signal.RESTING_HR to flat(55.0, today = 70.0)))
        val term = r.terms.single()
        assertEquals(-Readiness.Z_CAP, term.deviationSd)
        assertEquals(-8.0, term.points)
        assertEquals(Verdict.FAR_BELOW, term.verdict)
        assertEquals(69, r.score)
        assertEquals(Verdict.BELOW, r.verdict)
        // Nižší tep než obvykle je příznivý.
        val lower = Readiness.evaluate(inputs(Signal.RESTING_HR to flat(55.0, today = 40.0)))
        assertEquals(8.0, lower.terms.single().points)
        assertEquals(Verdict.ABOVE, lower.terms.single().verdict)
        assertEquals(85, lower.score)
        assertEquals(Verdict.ABOVE, lower.verdict)
    }

    @Test
    fun `inputs that pull the score down are never rated as usual or better`() {
        val r = Readiness.evaluate(
            inputs(
                Signal.HRV to flat(60.0, today = 60.0),
                Signal.RESTING_HR to flat(55.0, today = 70.0),
                Signal.BODY_BATTERY_PEAK to flat(75.0, today = 5.0),
                Signal.SLEEP_SCORE to alternating(80.0, 6.0, today = 71.0),
            ),
        )
        val bySignal = r.terms.associateBy { it.signal }
        assertEquals(Verdict.USUAL, bySignal.getValue(Signal.HRV).verdict)
        assertEquals(Verdict.FAR_BELOW, bySignal.getValue(Signal.RESTING_HR).verdict)
        assertEquals(Verdict.FAR_BELOW, bySignal.getValue(Signal.BODY_BATTERY_PEAK).verdict)
        assertEquals(Verdict.BELOW, bySignal.getValue(Signal.SLEEP_SCORE).verdict)
        // 77 − 8 (tep) − 4 (Body Battery) − 2 × 1,51 (spánek 1,51 SD pod průměrem) = 62.
        assertEquals(62, r.score)
        assertEquals(Verdict.BELOW, r.verdict)
        for (t in r.terms) {
            assertEquals(t.signal.pointsPerSd * t.deviationSd, t.points)
            if (t.points < -t.signal.pointsPerSd) assertTrue(t.verdict == Verdict.BELOW || t.verdict == Verdict.FAR_BELOW)
            if (t.points >= 0) assertTrue(t.verdict == Verdict.USUAL || t.verdict == Verdict.ABOVE)
        }
    }

    @Test
    fun `far below needs several inputs to agree`() {
        // HRV i tep na stropu samy nestačí (77 − 8 − 8 = 61); až s horším spánkem a Body Battery vyjde nejnižší stupeň.
        val two = Readiness.evaluate(
            inputs(Signal.HRV to alternating(60.0, 6.0, today = 40.0), Signal.RESTING_HR to alternating(55.0, 2.0, today = 62.0)),
        )
        assertEquals(61, two.score)
        assertEquals(Verdict.BELOW, two.verdict)
        val all = Readiness.evaluate(
            inputs(
                Signal.HRV to alternating(60.0, 6.0, today = 40.0),
                Signal.RESTING_HR to alternating(55.0, 2.0, today = 62.0),
                Signal.SLEEP_SCORE to alternating(80.0, 6.0, today = 60.0),
                Signal.BODY_BATTERY_PEAK to alternating(75.0, 10.0, today = 40.0),
            ),
        )
        assertEquals(53, all.score)
        assertEquals(Verdict.FAR_BELOW, all.verdict)
    }

    @Test
    fun `usual value is reported in the units of the input`() {
        val r = Readiness.evaluate(inputs(Signal.HRV to alternating(60.0, 6.0, today = 60.0), Signal.RESTING_HR to flat(55.0, today = 55.0)))
        val hrv = r.terms.first { it.signal == Signal.HRV }
        // Medián 15 × 66 a 14 × 54 ms, stejný jako na kartě „Váš den“.
        assertEquals(66.0, hrv.usual, 0.1)
        assertEquals(29, hrv.baselineDays)
        assertEquals(55.0, r.terms.first { it.signal == Signal.RESTING_HR }.usual)
    }

    @Test
    fun `invalid values are ignored`() {
        val history = List(20) { 60.0 } + listOf(Double.NaN, 0.0, -5.0)
        val r = Readiness.evaluate(inputs(Signal.HRV to Daily(60.0, history)))
        assertEquals(20, r.terms.single().baselineDays)
        assertNull(Readiness.evaluate(inputs(Signal.HRV to Daily(0.0, history))).score)
    }

    /** Podíly stupňů na stacionárních datech: nic se neděje, jen běžný šum (HRV CV 10 %, tep ± 2, spánek ± 8, Body Battery ± 10). */
    private fun shares(hrvMean: Double, signals: Set<Signal>, days: Int = 4000): Map<Verdict, Double> {
        val rnd = Random(20261216L)
        fun series(mean: Double, sd: Double, lo: Double, hi: Double, round: Boolean) = List(days + Readiness.BASELINE_DAYS) {
            val v = (mean + sd * rnd.nextGaussian()).coerceIn(lo, hi)
            if (round) Math.rint(v) else v
        }
        val all = mapOf(
            Signal.HRV to series(hrvMean, 0.10 * hrvMean, 5.0, 400.0, round = false),
            Signal.RESTING_HR to series(55.0, 2.0, 30.0, 120.0, round = true),
            Signal.SLEEP_SCORE to series(78.0, 8.0, 20.0, 100.0, round = true),
            Signal.BODY_BATTERY_PEAK to series(75.0, 10.0, 5.0, 100.0, round = true),
        ).filterKeys { it in signals }
        val counts = HashMap<Verdict, Int>()
        for (day in Readiness.BASELINE_DAYS until days + Readiness.BASELINE_DAYS) {
            val r = Readiness.evaluate(Inputs(all.mapValues { (_, s) -> Daily(s[day], s.subList(day - Readiness.BASELINE_DAYS, day)) }))
            counts.merge(assertNotNull(r.verdict), 1, Int::plus)
        }
        return Verdict.entries.associateWith { (counts[it] ?: 0).toDouble() / days }
    }

    @Test
    fun `ordinary noise rarely gives a below-usual result and the rate does not depend on the HRV level`() {
        val hrvOnlyHigh = shares(100.0, setOf(Signal.HRV))
        val hrvOnlyLow = shares(30.0, setOf(Signal.HRV))
        val hrvAndRhr = shares(60.0, setOf(Signal.HRV, Signal.RESTING_HR))
        val all = shares(60.0, Signal.entries.toSet())
        fun below(m: Map<Verdict, Double>) = m.getValue(Verdict.BELOW) + m.getValue(Verdict.FAR_BELOW)
        // Simulace (numpy, 60 000 dní): 4,3 % jen HRV, 3,4 % jen tep, 9,1 % HRV + tep, 11,3 % všechny čtyři vstupy.
        assertTrue(below(hrvOnlyHigh) <= 0.07, "HRV only, 100 ms: ${below(hrvOnlyHigh)}")
        assertEquals(below(hrvOnlyHigh), below(hrvOnlyLow), 1e-9)
        assertTrue(below(shares(60.0, setOf(Signal.RESTING_HR))) <= 0.06)
        assertTrue(below(hrvAndRhr) <= 0.12, "HRV + resting HR: ${below(hrvAndRhr)}")
        assertTrue(below(all) <= 0.14, "all inputs: ${below(all)}")
        assertTrue(all.getValue(Verdict.FAR_BELOW) <= 0.005, "far below: ${all.getValue(Verdict.FAR_BELOW)}")
        assertTrue(all.getValue(Verdict.USUAL) >= 0.72, "usual: ${all.getValue(Verdict.USUAL)}")
    }
}
