package app.pulse4.android.ui

import androidx.compose.ui.graphics.Color
import app.pulse4.analytics.PersonalBand
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.ui.StatusTone
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class MetricStatusDisplayTest {
    private val green = toneColor(StatusTone.FAVOURABLE)
    private val neutral = toneColor(StatusTone.NEUTRAL)
    private val today = LocalDate.of(2026, 12, 1)

    private fun ecg(date: String?) = MetricObservation(
        id = "ecg", provider = Provider.WITHINGS_API, accountId = "u1", externalId = "ecg", type = MetricType.ECG_AFIB,
        startUtcMs = 1L, endUtcMs = null, value = 1.0, zoneId = "Europe/Prague", localDate = date ?: "",
    )

    @Test
    fun `value above the band is never green for lower-is-better or clinical metrics`() {
        val band = PersonalBand.Band(low = 400.0, median = 415.0, high = 430.0, count = 30)
        val fallback = Color.Magenta
        for (type in listOf(MetricType.ECG_QTC, MetricType.BODY_FAT, MetricType.VISCERAL_FAT, MetricType.PULSE_WAVE_VELOCITY, MetricType.RESTING_HEART_RATE)) {
            assertNotEquals(green, metricDotColor(type, 480.0, band, fallback), "dot $type")
            assertNotEquals(green, metricDeltaColor(type, 12.0), "delta $type")
        }
        assertEquals(green, metricDotColor(MetricType.ECG_QTC, 415.0, band, fallback))
        assertEquals(fallback, metricDotColor(MetricType.ECG_QTC, 480.0, null, fallback))
    }

    @Test
    fun `weight change is neutral in both directions and higher hrv is favourable`() {
        assertEquals(neutral, metricDeltaColor(MetricType.WEIGHT, 1.2))
        assertEquals(neutral, metricDeltaColor(MetricType.WEIGHT, -1.2))
        assertEquals(green, metricDeltaColor(MetricType.HRV, 5.0))
        assertNotEquals(green, metricDeltaColor(MetricType.HRV, -5.0))
    }

    @Test
    fun `dashboard ecg record older than thirty days is not shown as current`() {
        assertEquals("ecg", DashboardEcg.recent(ecg("2026-11-20"), today)?.id)
        assertEquals("ecg", DashboardEcg.recent(ecg("2026-11-01"), today)?.id)
        assertNull(DashboardEcg.recent(ecg("2026-10-31"), today))
        assertNull(DashboardEcg.recent(ecg("2026-03-02"), today))
        assertNull(DashboardEcg.recent(ecg(null), today))
        assertNull(DashboardEcg.recent(null, today))
    }

    @Test
    fun `metric explanations are short and carry no clinical thresholds or risk statements`() {
        val banned = listOf("350–450", "kardiovaskulární riziko", "riziko úmrtí", "pod 12")
        for (type in MetricType.entries) {
            val info = metricInfo(type)
            val text = "${info.what} ${info.source} ${info.reading}"
            for (part in listOf(info.what, info.source, info.reading)) assertTrue(part.length <= 190 && Regex("[.!?]( |$)").findAll(part).count() <= 2, "$type: $part")
            for (b in banned) assertFalse(text.contains(b, ignoreCase = true), "$type: $b")
        }
        assertEquals(MetricType.entries.size, MetricType.entries.distinctBy { metricInfo(it).what }.size, "every metric has its own text")
    }
}
