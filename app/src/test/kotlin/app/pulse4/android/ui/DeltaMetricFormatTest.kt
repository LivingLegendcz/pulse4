package app.pulse4.android.ui

import app.pulse4.domain.AppLanguage
import app.pulse4.ui.TextBlocks
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DeltaMetricFormatTest {
    /** Desetinný oddělovač patří k jazyku textů, ne k nastavení telefonu. */
    @BeforeTest fun switchToEnglish() { AppLanguage.english = true }

    @AfterTest fun switchBack() { AppLanguage.english = false }

    @Test
    fun `sub-pound weight change stays in pounds`() {
        // Dříve "+500 g": 0,5 lb je 227 g a gramy do imperiálních jednotek nepatří.
        assertEquals("+0.5 lb", formatDeltaMetric(0.5, "lb"))
        assertEquals("-0.2 lb", formatDeltaMetric(-0.2, "lb"))
        assertEquals("+1.50 lb", formatDeltaMetric(1.5, "lb"))
    }

    @Test
    fun `sub-kilogram weight change is shown in grams`() {
        assertEquals("+500 g", formatDeltaMetric(0.5, "kg"))
        assertEquals("-50 g", formatDeltaMetric(-0.05, "kg"))
        assertEquals("+1.20 kg", formatDeltaMetric(1.2, "kg"))
        AppLanguage.english = false
        assertEquals("+1,20 kg", formatDeltaMetric(1.2, "kg"))
    }

    @Test
    fun `steps are whole numbers without a repeated unit`() {
        assertEquals("+1,713", formatDeltaMetric(1713.0, "steps"))
        assertEquals(0, app.pulse4.ui.ComparisonScale.decimals("steps", 0.5))
    }

    @Test
    fun `telemetry help texts carry no overtraining or recovery claims`() {
        val banned = listOf("přetrénování, doporučuje", "vyžaduje několik dní na zotavení", "dle laktátového prahu", "Suffer", "32.8", "13.5·g", "Nadměrné skákání")
        for (topic in TelemetryTopic.entries) {
            val c = getTelemetryTopicContent(topic)
            val text = listOfNotNull(c.title, c.subtitle, c.description, c.benchmark, c.howToUse).joinToString(" ")
            for (b in banned) assertFalse(text.contains(b), "$topic: $b")
            val long = listOfNotNull(c.description, c.benchmark, c.howToUse).flatMap(TextBlocks::split).filter { it.text.length > TextBlocks.READABLE }
            assertEquals(emptyList(), long, "$topic: split the text")
        }
    }
}
