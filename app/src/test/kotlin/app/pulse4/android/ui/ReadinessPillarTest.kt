package app.pulse4.android.ui

import app.pulse4.analytics.Readiness
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.ui.Fmt
import app.pulse4.ui.MetricSeries
import app.pulse4.ui.ReadinessWindow
import java.time.LocalDate
import java.time.ZoneId
import java.util.Random
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Pilíř „Připravenost“ na obrazovce Dnes: stejné vstupy, jaké předává domovská obrazovka. */
class ReadinessPillarTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val today = LocalDate.of(2026, 12, 13)
    private val fmt = Fmt(zone)

    private fun obs(type: MetricType, date: LocalDate, value: Double, minuteOfDay: Int = 0, provider: Provider = Provider.GARMIN_PERSONAL) =
        MetricObservation(
            id = "$type-$date-$minuteOfDay-$provider",
            provider = provider,
            accountId = "acc",
            externalId = null,
            type = type,
            startUtcMs = date.atStartOfDay(zone).toInstant().toEpochMilli() + minuteOfDay * 60_000L,
            value = value,
            zoneId = zone.id,
            localDate = date.toString(),
        )

    /** Řádky jedné metriky: [history] jsou dny před dneškem (poslední = včera), [todayValue] dnešek. */
    private fun rows(type: MetricType, history: List<Double>, todayValue: Double?): List<MetricObservation> =
        history.mapIndexed { i, v -> obs(type, today.minusDays((history.size - i).toLong()), v) } +
            listOfNotNull(todayValue?.let { obs(type, today, it) })

    private fun flat(type: MetricType, value: Double, todayValue: Double? = value) = rows(type, List(29) { value }, todayValue)

    private fun alternating(type: MetricType, mean: Double, sd: Double, todayValue: Double) =
        rows(type, List(29) { if (it % 2 == 0) mean + sd else mean - sd }, todayValue)

    private fun readiness(rows: List<MetricObservation>, chartSeries: Map<MetricType, MetricSeries> = emptyMap()): OuraPillarState =
        OuraScoreCalculator.calculate(chartSeries, null, null, null, fmt, readiness = ReadinessWindow.inputs(rows, today))
            .getValue(OuraPillar.READINESS)

    @Test
    fun `same relative HRV dip gives the same verdict at any absolute HRV level`() {
        // Oba uživatelé jsou dnes přesně 1 SD pod svým běžným HRV: fyziologicky stejný signál.
        val high = readiness(alternating(MetricType.HRV, mean = 100.0, sd = 15.0, todayValue = 85.0))
        val low = readiness(alternating(MetricType.HRV, mean = 25.0, sd = 4.0, todayValue = 21.0))
        assertEquals(low.rating, high.rating, "${high.score} (${high.narrative}) vs ${low.score} (${low.narrative})")
        assertEquals(OuraRating.GOOD, high.rating)
        assertEquals(73, high.score)
        assertEquals(73, low.score)
    }

    @Test
    fun `readiness without a personal baseline shows no score and says what is missing`() {
        // První den po připojení hodinek: jediná hodnota klidového tepu, žádná historie.
        val r = readiness(listOf(obs(MetricType.RESTING_HEART_RATE, today, 58.0)))
        assertNull(r.score)
        assertEquals(OuraRating.NO_DATA, r.rating)
        assertEquals("Základna 0/14", r.ratingLabel)
        assertTrue(r.narrative.contains("0 z 14 dní"), r.narrative)
        assertEquals("Tep 58 bpm", r.deltaLabel)
        assertTrue(r.contributors.isEmpty())
        // Po pěti dnech se počítadlo posune, číslo pořád není.
        val fiveDays = readiness(rows(MetricType.RESTING_HEART_RATE, List(5) { 57.0 }, 58.0))
        assertNull(fiveDays.score)
        assertEquals("Základna 5/14", fiveDays.ratingLabel)
        // Základna je, ale dnešní hodnota ještě nepřišla.
        val noToday = readiness(flat(MetricType.HRV, 60.0, todayValue = null))
        assertNull(noToday.score)
        assertEquals("Čeká na dnešní data", noToday.deltaLabel)
        assertEquals("Zatím chybí dnešní data HRV nebo klidového tepu.", noToday.narrative)
        // Bez jakýchkoli dat.
        val empty = readiness(emptyList())
        assertEquals(OuraRating.NO_DATA, empty.rating)
        assertEquals("Připojte zdroj dat", empty.deltaLabel)
        assertNull(empty.ratingLabel)
    }

    @Test
    fun `calculator without readiness inputs never derives a score from the chart series`() {
        val chart = mapOf(MetricType.HRV to MetricSeries.build(MetricType.HRV, flat(MetricType.HRV, 60.0), today, 30))
        val r = OuraScoreCalculator.calculate(chart, null, null, null, fmt).getValue(OuraPillar.READINESS)
        assertNull(r.score)
        assertEquals(OuraRating.NO_DATA, r.rating)
    }

    @Test
    fun `readiness of today does not depend on the chart window toggle`() {
        // Posledních 10 dní 60 ms, 80 dní předtím 40 ms; dnes 60 ms. Přepínač grafů 7/14/30/90 dní mění jen kreslené řady.
        val all = (0 until 90).map { back -> obs(MetricType.HRV, today.minusDays(back.toLong()), if (back < 10) 60.0 else 40.0) }
        val byWindow = listOf(7, 14, 30, 90).associateWith { days ->
            val chart = mapOf(MetricType.HRV to MetricSeries.build(MetricType.HRV, all, today, days))
            val state = readiness(all, chart)
            "${state.score} (${state.rating}) ${state.narrative}"
        }
        assertEquals(1, byWindow.values.toSet().size, "readiness per chart window: $byWindow")
        // Proti 60denní základně (9 dní 60 ms, 51 dní 40 ms) je dnešek jasně nad průměrem.
        assertEquals(OuraRating.OPTIMAL, readiness(all).rating)
    }

    /** Podíl dní hodnocených hůř než „běžná“ při stacionárním nočním HRV: N(mean, (cv·mean)²), nic se nemění. */
    private fun belowUsualShare(mean: Double, cv: Double): Double {
        val rnd = Random(20261213L)
        val nights = List(430) { (mean + cv * mean * rnd.nextGaussian()).coerceAtLeast(5.0) }
        var below = 0
        var days = 0
        for (end in Readiness.BASELINE_DAYS until nights.size) {
            val inputs = Readiness.Inputs(
                mapOf(Readiness.Signal.HRV to Readiness.Daily(nights[end], nights.subList(end - Readiness.BASELINE_DAYS, end))),
            )
            val r = OuraScoreCalculator.calculate(emptyMap(), null, null, null, fmt, readiness = inputs).getValue(OuraPillar.READINESS)
            days++
            if (r.rating == OuraRating.FAIR || r.rating == OuraRating.ATTENTION) below++
        }
        return below.toDouble() / days
    }

    @Test
    fun `stationary nightly HRV rarely rates a day below usual and the rate does not depend on the HRV level`() {
        // Stejná relativní variabilita noc od noci (CV 10 %) pro oba uživatele; žádný trend, nemoc ani změna tréninku.
        val highHrv = belowUsualShare(mean = 100.0, cv = 0.10)
        val lowHrv = belowUsualShare(mean = 30.0, cv = 0.10)
        // Dříve 31 % (100 ms) proti 4 % (30 ms); simulace nového pravidla dává 4,3 %.
        assertTrue(highHrv <= 0.08, "100 ms user: %.1f %% of ordinary days below usual".format(100 * highHrv))
        assertEquals(highHrv, lowHrv, 1e-9)
    }

    @Test
    fun `body battery of the day does not change the score with the hour of the last sync`() {
        // Stejné HRV i klidový tep (přesně na průměru). Hodinky posílají Body Battery po 15 minutách: ráno 80, večer 15.
        fun watchDay(date: LocalDate, untilMinute: Int) = (7 * 60..untilMinute step 15).map { minute ->
            obs(MetricType.BODY_BATTERY, date, 80.0 - 65.0 * (minute - 7 * 60) / (16.0 * 60), minute, Provider.GARMIN_DIRECT)
        }
        val base = flat(MetricType.HRV, 60.0) + flat(MetricType.RESTING_HEART_RATE, 55.0) +
            (1..29).flatMap { back -> watchDay(today.minusDays(back.toLong()), 23 * 60) }
        val morning = readiness(base + watchDay(today, 8 * 60))
        val evening = readiness(base + watchDay(today, 23 * 60))
        assertEquals(morning.score, evening.score)
        assertEquals(Readiness.NEUTRAL_SCORE, morning.score)
        assertEquals(OuraRating.GOOD, evening.rating)
    }

    @Test
    fun `contributors that pull the score down are not labelled as good and the narrative names the worst one`() {
        // Klidový tep 15 bpm nad osobním průměrem (typické pro začínající infekci) a prázdná Body Battery.
        val r = readiness(
            flat(MetricType.RESTING_HEART_RATE, 55.0, todayValue = 70.0) + flat(MetricType.BODY_BATTERY, 75.0, todayValue = 5.0),
        )
        val rhr = r.contributors.single { it.metricType == MetricType.RESTING_HEART_RATE }
        val bb = r.contributors.single { it.metricType == MetricType.BODY_BATTERY }
        assertEquals(OuraRating.ATTENTION, rhr.rating)
        assertEquals(OuraRating.ATTENTION, bb.rating)
        assertEquals("70 bpm", rhr.value)
        assertEquals("Obvykle 55 bpm · −8 b.", rhr.note)
        // 77 − 8 (tep) − 4 (Body Battery) = 65.
        assertEquals(65, r.score)
        assertEquals(OuraRating.FAIR, r.rating)
        assertEquals("Snížená", r.ratingLabel)
        assertEquals("Připravenost je nižší než obvykle. Nejvíc se liší klidový tep: 70 bpm, obvykle 55 bpm.", r.narrative)
        val why = checkNotNull(r.explanation)
        assertEquals(
            listOf(
                PillarExplanation.Row("Základ", "Obvyklý den", "77 b."),
                PillarExplanation.Row("Klidový tep", "Dnes 70 bpm · obvykle 55 bpm", "−8 b.", -8),
                PillarExplanation.Row("Body Battery", "Dnes 5/100 · obvykle 75/100", "−4 b.", -4),
            ),
            why.rows,
        )
        assertEquals("65 b.", why.total?.value)
        assertEquals("Orientační odhad, ne lékařské ani tréninkové doporučení.", why.note)
    }

    @Test
    fun `shown points add up to the score`() {
        // Zvlášť zaokrouhleno: −2, −4, +1, +1 dá 73, skóre je ale 74.
        val points = listOf(-2.4, -3.6, 1.4, 1.4)
        assertEquals(74, (Readiness.NEUTRAL_SCORE + points.sum()).roundToInt())
        assertEquals(74, Readiness.NEUTRAL_SCORE + ReadinessPillar.shownPoints(points, 74).sum())
        assertEquals(listOf(-8, 0), ReadinessPillar.shownPoints(listOf(-8.0, 0.0), 69))
    }

    @Test
    fun `texts describe the deviation and never give training advice`() {
        val states = listOf(
            readiness(flat(MetricType.HRV, 60.0, todayValue = 90.0) + flat(MetricType.RESTING_HEART_RATE, 55.0, todayValue = 45.0)),
            readiness(flat(MetricType.HRV, 60.0)),
            readiness(flat(MetricType.HRV, 60.0, todayValue = 40.0)),
            readiness(
                flat(MetricType.HRV, 60.0, todayValue = 30.0) + flat(MetricType.RESTING_HEART_RATE, 55.0, todayValue = 75.0) +
                    flat(MetricType.SLEEP_SCORE, 80.0, todayValue = 40.0) + flat(MetricType.BODY_BATTERY, 75.0, todayValue = 20.0),
            ),
        )
        assertEquals(listOf(OuraRating.OPTIMAL, OuraRating.GOOD, OuraRating.FAIR, OuraRating.ATTENTION), states.map { it.rating })
        assertEquals(listOf("Zvýšená", "Běžná", "Snížená", "Nízká"), states.map { it.ratingLabel })
        assertEquals(listOf(93, 77, 69, 53), states.map { it.score })
        for (s in states) {
            val text = "${s.narrative} ${s.ratingLabel}".lowercase()
            for (advice in listOf("odpočin", "zvažte", "trénink", "zátěž", "vhodn", "doporuč")) {
                assertFalse(advice in text, "'$advice' in: $text")
            }
        }
        assertTrue(abs(states[1].contributors.single().progress - 0.5f) < 1e-6f)
    }
}
