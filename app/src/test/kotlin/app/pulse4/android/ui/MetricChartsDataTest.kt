package app.pulse4.android.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.ui.MetricSeries
import app.pulse4.ui.PeriodStats
import app.pulse4.withings.Measure
import app.pulse4.withings.MeasureGroup
import app.pulse4.withings.WithingsWebMapper
import app.pulse4.withings.WithingsWebTypes
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** H1-07, H1-10, H1-V02: data a texty grafů Metrik a 3D postavy přes skutečné funkce aplikace. */
class MetricChartsDataTest {
    private fun obs(type: MetricType, date: LocalDate, v: Double) = MetricObservation(
        id = "${type.name}-$date",
        provider = Provider.GARMIN_PERSONAL,
        accountId = "acc",
        externalId = null,
        type = type,
        startUtcMs = date.atTime(7, 0).atZone(ZoneId.of("Europe/Prague")).toInstant().toEpochMilli(),
        value = v,
        zoneId = "Europe/Prague",
        localDate = date.toString(),
    )

    /**
     * Port of VerifyUiDataH1Test.periodStatisticsKeepTheMetricPrecisionAndShowNoDataAsDash (H1-10). The statistics use the
     * same formatter as the hero value of the metric (formatMetricValue): bone mass has two decimals there ("3,10 kg"),
     * so the period statistics do too; PWV keeps one decimal; an empty window shows a dash, never 0.
     */
    @Test
    fun periodStatisticsKeepTheMetricPrecisionAndShowNoDataAsDash() {
        val today = LocalDate.of(2026, 3, 20)
        fun stats(type: MetricType, rows: List<MetricObservation>): String {
            val series = MetricSeries.build(type, rows, today, 30)
            val s = PeriodStats.of(series.values) { formatMetricValue(type, it) }
            return "${s.average} | ${s.range}"
        }
        val bone = stats(MetricType.BONE_MASS, listOf(3.1, 3.2, 3.4).mapIndexed { i, v -> obs(MetricType.BONE_MASS, today.minusDays(i * 3L), v) })
        val pwv = stats(MetricType.PULSE_WAVE_VELOCITY, listOf(7.4, 7.6, 8.4).mapIndexed { i, v -> obs(MetricType.PULSE_WAVE_VELOCITY, today.minusDays(i * 3L), v) })
        val empty = stats(MetricType.BONE_MASS, listOf(obs(MetricType.BONE_MASS, today.minusDays(200), 3.1)))
        assertEquals(
            listOf("3,23 kg | 3,10 kg – 3,40 kg", "7,8 m/s | 7,4 m/s – 8,4 m/s", "— | —"),
            listOf(bone, pwv, empty),
        )
    }

    /** Port of VerifyUiDataH1Test.wholeBodyWaterPillShowsTheMeasuredKilogramsAndPercent (H1-V02). */
    @Test
    fun wholeBodyWaterPillShowsTheMeasuredKilogramsAndPercent() {
        val g = MeasureGroup(
            grpId = 5L, date = 1_770_000_000L, modified = 1_770_000_000L, attrib = 0, category = 1, deviceId = "scale",
            timezone = "Europe/Prague",
            measures = listOf(Measure(WithingsWebTypes.WEIGHT, 80.0), Measure(WithingsWebTypes.HYDRATION, 44.0)),
        )
        val water = WithingsWebMapper.map(listOf(g), 1001L, "Europe/Prague").items.single { it.type == MetricType.BODY_WATER }
        assertEquals("%", MetricType.BODY_WATER.unit)
        assertEquals(55.0, water.value, 1e-9, "precondition: BODY_WATER is stored as a percentage of body weight")

        val snap = WholeBody3DSnapshot(dateLabel = water.localDate ?: "", weightKg = 80.0, waterPct = water.value)
        val pill = wholeBodyRightPills(snap, BodyUnitMode.KG).single { it.label == "Voda" }
        assertEquals("44,0 kg · 55,0 %", "${pill.primary} · ${pill.secondary}", "80 kg body with 44 kg (55 %) of water")
        val pctPill = wholeBodyRightPills(snap, BodyUnitMode.PERCENT).single { it.label == "Voda" }
        assertEquals("55,0 % · 44,0 kg", "${pctPill.primary} · ${pctPill.secondary}")
    }

    /** H1-07: a value taken over from an earlier analysis says when it was measured instead of posing as today's. */
    @Test
    fun carriedBodyCompositionPillNamesTheDayOfMeasurement() {
        val snap = WholeBody3DSnapshot(
            dateLabel = "2026-03-05", weightKg = 80.0, fatPct = 20.0, muscleKg = 60.0,
            fatOn = "2026-03-03", muscleOn = "2026-03-05",
        )
        val fat = wholeBodyRightPills(snap, BodyUnitMode.KG).single { it.label == "Tělesný tuk" }
        assertEquals("naposledy ${fmt.date("2026-03-03")}", fat.secondary)
        val muscle = wholeBodyLeftPills(snap, snap, 1, BodyUnitMode.KG).single { it.label == "Svaly" }
        assertEquals("75,0 % těla", muscle.secondary)
        // A measurement from another year carries the year, otherwise "3. 3." could be read as this spring.
        val old = snap.copy(dateLabel = "2026-01-02", fatOn = "2019-12-30")
        assertEquals("naposledy 30. 12. 2019", wholeBodyRightPills(old, BodyUnitMode.PERCENT).single { it.label == "Tělesný tuk" }.secondary)
    }

    /**
     * Review of H1-07: a carried component was converted between kg and % with the weight of the day shown. 20 % fat
     * measured at 84 kg read "16,0 kg" on a later 80 kg day and "15,8 kg" the day after: values nobody measured,
     * changing with every weigh-in although there was no new analysis. The conversion uses the weight of the day
     * of the analysis; without a weigh-in that day the value stays as it was measured.
     */
    @Test
    fun carriedCompositionIsConvertedWithTheWeightOfItsOwnDay() {
        val weights = mapOf("2026-03-03" to 84.0, "2026-03-05" to 80.0, "2026-03-06" to 79.0)
        fun snap(day: String) = WholeBody3DSnapshot(
            dateLabel = day, weightKg = weights.getValue(day), fatPct = 20.0, muscleKg = 60.0, waterPct = 55.0, boneKg = 3.2,
            fatOn = "2026-03-03", muscleOn = "2026-03-03", waterOn = "2026-03-03", boneOn = "2026-03-03",
            carriedWeights = app.pulse4.ui.BodyCompositionDays.carriedWeights(day, List(4) { "2026-03-03" }, weights),
        )
        fun pill(s: WholeBody3DSnapshot, mode: BodyUnitMode, label: String) =
            (wholeBodyLeftPills(s, s, 1, mode) + wholeBodyRightPills(s, mode)).single { it.label == label }

        for (day in listOf("2026-03-05", "2026-03-06")) {
            val s = snap(day)
            assertEquals("16,8 kg", pill(s, BodyUnitMode.KG, "Tělesný tuk").primary, "fat mass of the analysis day, shown on $day")
            assertEquals("46,2 kg", pill(s, BodyUnitMode.KG, "Voda").primary)
            assertEquals("71,4 %", pill(s, BodyUnitMode.PERCENT, "Svaly").primary)
            assertEquals("3,8 %", pill(s, BodyUnitMode.PERCENT, "Kosti").primary)
            // The measured value itself never changes with the unit switch of another day.
            assertEquals("20,0 %", pill(s, BodyUnitMode.PERCENT, "Tělesný tuk").primary)
            assertEquals("60,0 kg", pill(s, BodyUnitMode.KG, "Svaly").primary)
            assertEquals("naposledy ${fmt.date("2026-03-03")}", pill(s, BodyUnitMode.KG, "Voda").secondary)
        }
        // On the day of the analysis nothing changes: the day's own weight is used.
        val own = snap("2026-03-03").copy(fatOn = null, muscleOn = null, waterOn = null, boneOn = null, carriedWeights = emptyMap())
        assertEquals("16,8 kg · 20,0 % těla", pill(own, BodyUnitMode.KG, "Tělesný tuk").let { "${it.primary} · ${it.secondary}" })
        assertEquals("71,4 % · 60,0 kg", pill(own, BodyUnitMode.PERCENT, "Svaly").let { "${it.primary} · ${it.secondary}" })

        // No weigh-in on the day of the analysis: the component is shown as measured in either mode.
        val unknown = snap("2026-03-05").copy(carriedWeights = emptyMap())
        assertEquals("20,0 %", pill(unknown, BodyUnitMode.KG, "Tělesný tuk").primary)
        assertEquals("55,0 %", pill(unknown, BodyUnitMode.KG, "Voda").primary)
        assertEquals("60,0 kg", pill(unknown, BodyUnitMode.PERCENT, "Svaly").primary)
        assertEquals("3,2 kg", pill(unknown, BodyUnitMode.PERCENT, "Kosti").primary)
    }
}
