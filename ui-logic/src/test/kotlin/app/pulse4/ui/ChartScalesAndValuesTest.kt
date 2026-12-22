package app.pulse4.ui

import app.pulse4.domain.MetricType
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** H1-07, H1-08, H1-10: převody, dny měření a statistiky v grafech Metrik. */
class ChartScalesAndValuesTest {
    private val metric = Fmt(ZoneId.of("Europe/Prague"))
    private val imperial = Fmt(ZoneId.of("Europe/Prague"), units = UnitSystem.IMPERIAL)

    // Port of VerifyUiDataH1Test.normalizedChartDoesNotLabelARawSinglePointAsPercent (H1-08 a).
    @Test
    fun `normalized chart does not label a raw single point as percent`() {
        val dates = (0..3).map { LocalDate.of(2026, 3, 17).plusDays(it.toLong()) }
        val single = MultiMetricChart.convert(
            MetricType.PULSE_WAVE_VELOCITY, dates, listOf(null, null, 7.4, null),
            normalize = true, percentBody = true, weightsByDate = emptyMap(), refWeightKg = null, fmt = metric, nativeUnit = "m/s",
        )
        assertTrue(single.values.all { it == null }, "a single PWV point has no relative course: ${single.values}")
        assertTrue(single.tooFewForRelative)
        val two = MultiMetricChart.convert(
            MetricType.PULSE_WAVE_VELOCITY, dates, listOf(7.0, null, 7.4, null),
            normalize = true, percentBody = true, weightsByDate = emptyMap(), refWeightKg = null, fmt = metric, nativeUnit = "m/s",
        )
        assertEquals(listOf(0.0, null, 100.0, null), two.values.map { it?.let { v -> Math.round(v).toDouble() } })
        assertEquals("%", two.unit)
        assertFalse(two.tooFewForRelative)
    }

    @Test
    fun `muscle percent uses the weight of the same day and never labels kilograms as percent`() {
        val dates = listOf(LocalDate.of(2026, 1, 1), LocalDate.of(2026, 3, 31))
        val muscle = listOf(60.0, 60.0)
        val weights = mapOf("2026-01-01" to 90.0, "2026-03-31" to 80.0)
        val pct = MultiMetricChart.convert(
            MetricType.MUSCLE_MASS, dates, muscle, normalize = false, percentBody = true,
            weightsByDate = weights, refWeightKg = 80.0, fmt = metric, nativeUnit = "kg",
        )
        assertEquals("%", pct.unit)
        assertEquals(66.7, assertNotNull(pct.values[0]), 0.05, "60 kg of 90 kg on day 1, not of today's 80 kg")
        assertEquals(75.0, assertNotNull(pct.values[1]), 0.05)
        val noWeight = MultiMetricChart.convert(
            MetricType.MUSCLE_MASS, dates, muscle, normalize = false, percentBody = true,
            weightsByDate = emptyMap(), refWeightKg = null, fmt = metric, nativeUnit = "kg",
        )
        assertEquals("%", noWeight.unit)
        assertTrue(noWeight.values.all { it == null }, "without any weight the kg values are not shown as %: ${noWeight.values}")
        val kgImperial = MultiMetricChart.convert(
            MetricType.MUSCLE_MASS, dates, muscle, normalize = false, percentBody = false,
            weightsByDate = weights, refWeightKg = 80.0, fmt = imperial, nativeUnit = "kg",
        )
        assertEquals("lb", kgImperial.unit)
        assertEquals(132.3, assertNotNull(kgImperial.values[0]), 0.05)
    }

    @Test
    fun `composition areas belong only to days with weight muscle and fat`() {
        val weight = listOf(80.0, 80.4, null, 80.1, 79.9)
        val muscle = listOf(60.0, null, null, 60.3, null)
        val fat = listOf(20.0, null, 19.0, 19.8, null)
        assertEquals(listOf(0, 3), BodyCompositionDays.compositionDays(weight, muscle, fat))
        val carried = assertNotNull(BodyCompositionDays.onOrBefore(muscle, 4))
        assertEquals(60.3, carried.value)
        assertEquals(3, carried.measuredIdx)
        assertTrue(carried.carriedFor(4))
        assertFalse(assertNotNull(BodyCompositionDays.onOrBefore(muscle, 3)).carriedFor(3))
        assertNull(BodyCompositionDays.onOrBefore(listOf(null, 61.0), 0), "no value from a later day")
    }

    @Test
    fun `whole body timeline carries only earlier measurements and keeps their day`() {
        val days = listOf("2026-03-01", "2026-03-03", "2026-03-05")
        val fat = mapOf("2026-03-03" to 21.0)
        val carried = BodyCompositionDays.carryForward(days, fat)
        assertNull(carried[0], "before the first analysis there is no value (it used to be the latest one of the window)")
        assertEquals(BodyCompositionDays.Dated(21.0, "2026-03-03"), carried[1])
        assertEquals(BodyCompositionDays.Dated(21.0, "2026-03-03"), carried[2])
        assertEquals("3. 3.", metric.dayMonth("2026-03-03"))
    }

    @Test
    fun `a carried component brings the weight of the day it was measured`() {
        val weights = mapOf("2026-03-01" to 84.0, "2026-03-03" to 82.5, "2026-03-05" to 80.0)
        // Fat from 3 March, muscle from 1 March, water measured on the day itself, bone never.
        assertEquals(
            mapOf("2026-03-03" to 82.5, "2026-03-01" to 84.0),
            BodyCompositionDays.carriedWeights("2026-03-05", listOf("2026-03-03", "2026-03-01", "2026-03-05", null), weights),
        )
        // The analysis day without a weigh-in (or with a nonsense weight) has no weight to convert with.
        assertEquals(emptyMap(), BodyCompositionDays.carriedWeights("2026-03-05", listOf("2026-03-04"), weights))
        assertEquals(emptyMap(), BodyCompositionDays.carriedWeights("2026-03-05", listOf("2026-03-03"), mapOf("2026-03-03" to 0.0)))
        assertEquals(emptyMap(), BodyCompositionDays.carriedWeights("2026-03-05", listOf(null, "2026-03-05"), weights))
    }

    @Test
    fun `period statistics show a dash for an empty window`() {
        val empty = PeriodStats.of(listOf(null, null)) { "$it" }
        assertEquals(PeriodStats.NO_DATA, empty.average)
        assertEquals(PeriodStats.NO_DATA, empty.range)
        val some = PeriodStats.of(listOf(3.1, null, 3.4)) { metric.number(it, 2) + " kg" }
        assertEquals("3,25 kg", some.average)
        assertEquals("3,10 kg – 3,40 kg", some.range)
    }

    @Test
    fun `median delta keeps the metric precision and the weight unit`() {
        assertEquals("+0,4 idx vs medián", MetricDelta.vsMedian(MetricType.VISCERAL_FAT, 0.4, "idx", metric))
        assertEquals("+0,9 lb vs medián", MetricDelta.vsMedian(MetricType.MUSCLE_MASS, 0.4, "kg", imperial))
        assertEquals("-0,05 kg vs medián", MetricDelta.vsMedian(MetricType.BONE_MASS, -0.05, "kg", metric))
        assertEquals("+3 bpm vs medián", MetricDelta.vsMedian(MetricType.RESTING_HEART_RATE, 3.0, "bpm", metric))
        assertEquals("-12 min vs medián", MetricDelta.vsMedian(MetricType.SLEEP_DURATION, -720.0, "h", metric))
    }
}
