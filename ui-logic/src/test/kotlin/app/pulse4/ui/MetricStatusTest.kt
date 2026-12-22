package app.pulse4.ui

import app.pulse4.analytics.PersonalBand
import app.pulse4.analytics.PersonalBand.Position
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import java.time.LocalDate
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricStatusTest {
    private val today = LocalDate.of(2026, 3, 20)

    private fun obs(type: MetricType, date: LocalDate, value: Double) = MetricObservation(
        id = "$type-$date", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, type = type,
        startUtcMs = date.toEpochDay() * 86_400_000L, value = value, zoneId = "Europe/Prague", localDate = date.toString(),
    )

    /** 29 běžných dní a dnešní hodnota. */
    private fun rows(type: MetricType, ordinary: (Int) -> Double, todayValue: Double) =
        (0 until 30).map { back -> obs(type, today.minusDays(back.toLong()), if (back == 0) todayValue else ordinary(back)) }

    @Test
    fun `worsening of lower-is-better metrics is never a favourable status`() {
        val cases = listOf(
            rows(MetricType.BODY_FAT, { 22.0 + (it % 3) * 0.2 }, 25.0),
            rows(MetricType.VISCERAL_FAT, { 2.0 + (it % 2) * 0.1 }, 4.5),
            rows(MetricType.PULSE_WAVE_VELOCITY, { 7.2 + (it % 3) * 0.1 }, 9.5),
            rows(MetricType.VASCULAR_AGE, { 40.0 + (it % 2) }, 52.0),
            rows(MetricType.METABOLIC_AGE, { 38.0 + (it % 2) }, 47.0),
            rows(MetricType.ECG_QTC, { 410.0 + (it % 4) * 3 }, 480.0),
            rows(MetricType.RESTING_HEART_RATE, { 52.0 + (it % 3) }, 66.0),
            rows(MetricType.RESPIRATION, { 14.0 + (it % 2) * 0.5 }, 18.0),
        )
        for (r in cases) {
            val s = assertNotNull(MetricStatuses.dayStatus(r.first().type, r, today))
            assertEquals(Position.ABOVE, s.position, "${r.first().type}")
            assertEquals(StatusTone.UNFAVOURABLE, s.tone, "${r.first().type}")
        }
    }

    @Test
    fun `classification codes get no band and no tone`() {
        // Třída EKG 0 (bez AFib) -> 1 (AFib): dříve zelené „Nadstandardní hodnota“.
        val r = rows(MetricType.ECG_AFIB, { 0.0 }, 1.0)
        val s = assertNotNull(MetricStatuses.dayStatus(MetricType.ECG_AFIB, r, today))
        assertNull(s.position); assertNull(s.band)
        assertEquals(StatusTone.NEUTRAL, s.tone)
        assertEquals(StatusTone.NEUTRAL, MetricStatuses.tone(MetricType.ECG_AFIB, upward = true))
    }

    @Test
    fun `direction decides the tone on each side of the band`() {
        fun tones(t: MetricType) = MetricStatuses.tone(t, upward = true) to MetricStatuses.tone(t, upward = false)
        assertEquals(StatusTone.FAVOURABLE to StatusTone.UNFAVOURABLE, tones(MetricType.HRV))
        assertEquals(StatusTone.FAVOURABLE to StatusTone.UNFAVOURABLE, tones(MetricType.BODY_BATTERY))
        assertEquals(StatusTone.UNFAVOURABLE to StatusTone.FAVOURABLE, tones(MetricType.RESTING_HEART_RATE))
        assertEquals(StatusTone.UNFAVOURABLE to StatusTone.FAVOURABLE, tones(MetricType.PULSE_WAVE_VELOCITY))
        // Pokles podílu tuku nebo zkrácení QTc není samo o sobě „lepší“.
        assertEquals(StatusTone.UNFAVOURABLE to StatusTone.NEUTRAL, tones(MetricType.BODY_FAT))
        assertEquals(StatusTone.UNFAVOURABLE to StatusTone.NEUTRAL, tones(MetricType.ECG_QTC))
        // Hmotnost: přírůstek není zelený a úbytek není varování.
        assertEquals(StatusTone.NEUTRAL to StatusTone.NEUTRAL, tones(MetricType.WEIGHT))
        assertEquals(StatusTone.NEUTRAL to StatusTone.NEUTRAL, tones(MetricType.ECG_HR))
        val weight = assertNotNull(MetricStatuses.dayStatus(MetricType.WEIGHT, rows(MetricType.WEIGHT, { 80.0 + (it % 3) * 0.2 }, 83.0), today))
        assertEquals(Position.ABOVE, weight.position)
        assertEquals(StatusTone.NEUTRAL, weight.tone)
    }

    @Test
    fun `ordinary days of a stable metric are rarely outside the band`() {
        // Stacionární data bez trendu: klidový tep 52 ± 2,5, HRV 55 ± 7; 120 po sobě jdoucích dní.
        val rnd = Random(7)
        val rhr = (0 until 200).map { back -> obs(MetricType.RESTING_HEART_RATE, today.minusDays(back.toLong()), 52.0 + rnd.nextGaussian() * 2.5) }
        val hrv = (0 until 200).map { back -> obs(MetricType.HRV, today.minusDays(back.toLong()), 55.0 + rnd.nextGaussian() * 7.0) }
        val n = 120
        val days = (0 until n).map { today.minusDays(it.toLong()) }
        val rhrHigh = days.count { MetricStatuses.dayStatus(MetricType.RESTING_HEART_RATE, rhr, it)?.tone == StatusTone.UNFAVOURABLE }
        val hrvLow = days.count { MetricStatuses.dayStatus(MetricType.HRV, hrv, it)?.tone == StatusTone.UNFAVOURABLE }
        val anyOutside = days.count { MetricStatuses.dayStatus(MetricType.RESTING_HEART_RATE, rhr, it)?.position != Position.WITHIN }
        // P25–P75 hlásilo 25 % a 27 % dní; očekávání nového pravidla je asi 2,7 % na každou stranu.
        assertTrue(rhrHigh <= n / 10 && hrvLow <= n / 10, "resting HR above: $rhrHigh, HRV below: $hrvLow of $n")
        assertTrue(anyOutside <= n / 8, "resting HR outside: $anyOutside of $n")
    }

    @Test
    fun `band uses the sixty days before the judged day and needs ten values`() {
        val nine = (1..9).map { obs(MetricType.STRESS, today.minusDays(it.toLong()), 30.0 + it) }
        assertNull(MetricStatuses.band(MetricType.STRESS, nine, today))
        assertNull(assertNotNull(MetricStatuses.dayStatus(MetricType.STRESS, nine + obs(MetricType.STRESS, today, 90.0), today)).position)
        // Dnešní extrém ani dny starší než 60 dní pásmo nemění.
        val base = (1..60).map { obs(MetricType.STRESS, today.minusDays(it.toLong()), 30.0 + it % 5) }
        val band = assertNotNull(MetricStatuses.band(MetricType.STRESS, base, today))
        val withExtras = base + obs(MetricType.STRESS, today, 99.0) + (61..90).map { obs(MetricType.STRESS, today.minusDays(it.toLong()), 80.0) }
        assertEquals(band, MetricStatuses.band(MetricType.STRESS, withExtras, today))
        assertEquals(PersonalBand.WINDOW_DAYS, band.count)
        assertNull(MetricStatuses.dayStatus(MetricType.STRESS, base, today), "den bez měření nemá stav")
    }
}
