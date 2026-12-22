package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H1-06, H1-V05: osa Y srovnávacího grafu patří jedné řadě a stejná veličina začíná na společné ose. */
class ComparisonScaleTest {
    private fun s(id: String, unit: String, vararg v: Double?) = ComparisonScale.Series(id, unit, v.toList())

    // Port of VerifyUiDataH1Test.comparisonAxisTicksCarryTheUnitOfTheSeriesTheyAreScaledBy (H1-06).
    @Test
    fun `comparison axis ticks carry the unit of the series they are scaled by`() {
        val visible = listOf(
            s("HRV", "ms", 48.0, 55.0, 61.0, 52.0),
            s("RESTING_HEART_RATE", "bpm", 51.0, 49.0, 50.0, 52.0),
            s("WEIGHT", "kg", 80.4, 80.9, 80.2, 80.6),
        )
        val plan = ComparisonScale.plan(visible, independent = true)
        assertEquals("WEIGHT", plan.axisSeriesId)
        assertEquals("kg", plan.axisUnit, "ticks are scaled by WEIGHT, so they carry kg")
        assertEquals(plan.scales.getValue("WEIGHT"), plan.axisScale)
        assertEquals(2, plan.axisDecimals)

        val withoutWeight = ComparisonScale.plan(visible.take(2), independent = true)
        assertEquals("HRV", withoutWeight.axisSeriesId)
        assertEquals("ms", withoutWeight.axisUnit)
        assertEquals(withoutWeight.scales.getValue("HRV"), withoutWeight.axisScale)

        val pounds = ComparisonScale.plan(listOf(s("HRV", "ms", 50.0, 60.0), s("WEIGHT", "lb", 176.0, 177.0)), independent = true)
        assertEquals("WEIGHT", pounds.axisSeriesId, "imperial weight is the preferred axis too")
        assertEquals("lb", pounds.axisUnit)

        val sharedMixed = ComparisonScale.plan(visible, independent = false)
        assertNull(sharedMixed.axisSeriesId)
        assertEquals("", sharedMixed.axisUnit, "mixed units on one axis get no unit label")
    }

    // Port of VerifyUiDataH1Test.activityCompareDrawsSameUnitSeriesOnOneScale (H1-V05).
    @Test
    fun `activity compare draws same unit series on one scale`() {
        val easy = s("easy run", "bpm", 120.0, 128.0, 135.0, 140.0)
        val hard = s("race", "bpm", 160.0, 170.0, 176.0, 180.0)
        val independent = ComparisonScale.defaultIndependent(listOf(easy, hard))
        assertFalse(independent, "one unit -> one shared axis by default")
        val plan = ComparisonScale.plan(listOf(easy, hard), independent)
        val easyTop = plan.scales.getValue("easy run").fraction(140.0)
        val hardBottom = plan.scales.getValue("race").fraction(160.0)
        assertTrue(easyTop < hardBottom, "140 bpm of the easy run at ${(easyTop * 100).toInt()} %, 160 bpm of the race at ${(hardBottom * 100).toInt()} %")
        assertEquals("bpm", plan.axisUnit)
        assertTrue(ComparisonScale.defaultIndependent(listOf(easy, s("w", "kg", 80.0))), "different units keep their own scales")
    }
}
