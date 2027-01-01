package app.pulse4.sharing

import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Každé pole, které jde udělit (a které schvaluje zákonný zástupce), musí aplikace umět naplnit. Pole bez výrobce
 * smí existovat jen jako výslovně vyjmenovaná výjimka, kterou editory nenabízejí.
 */
class FieldCatalogueTest {
    private val zone = "Europe/Prague"
    private val date = LocalDate.of(2026, 12, 1)
    private val dayStart = date.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()

    /** Dva vzorky každého typu metriky, který databáze umí uložit, všechny ve stejný den. */
    private val everyMetric = MetricType.entries.flatMap { type ->
        (0..1).map { i ->
            val t = dayStart + (i + 1) * 3_600_000L
            MetricObservation("$type-$i", Provider.GARMIN_PERSONAL, "acc", null, type, t, t + 60_000L, 50.0 + i, zone, date.toString())
        }
    }

    private fun grant(fields: Set<Field>) =
        ShareGrant("g", "alice", setOf("bob"), fields, scope = TimeScope.from(date.minusDays(1)), createdAtMs = 1)

    @Test
    fun `every daily share field is produced or listed as not available`() {
        val produced = OwnerDayAssembler.assemble(date, everyMetric).values.keys
        for (field in Field.entries.filter { it.category != Category.ACTIVITY }) {
            assertTrue(
                (field in produced) != (field in FieldCatalogue.withoutProducer),
                "$field: produced=${field in produced}, listed as without producer=${field in FieldCatalogue.withoutProducer}",
            )
        }
    }

    @Test
    fun `every activity share field changes what is sent or is listed as not available`() {
        val start = dayStart + 8 * 3_600_000L
        val activity = Activity("a1", Provider.GARMIN_PERSONAL, "acc", "1", Sport.RUNNING, start, zone, 3000.0, 2900.0, 10_000.0, 80.0, 150)
        val track = (0 until 50).map { TrackPoint(start + it * 1000L, 50.0 + it * 1e-4, 14.0, heartRate = 120 + it, speedMps = 3.0, elevationM = 200.0) }
        fun sent(fields: Set<Field>) = ActivityProjector.project(grant(fields), activity, track, emptyList(), emptyList())
        val nothingElse = sent(setOf(Field.ACT_EXACT_TIME))
        for (field in Field.entries.filter { it.category == Category.ACTIVITY && it in FieldCatalogue.grantable }) {
            val alone = sent(setOf(field))
            val changes = if (field == Field.ACT_EXACT_TIME) {
                sent(setOf(Field.ACT_SUMMARY, field)) != sent(setOf(Field.ACT_SUMMARY))
            } else {
                alone != null && alone != nothingElse
            }
            assertTrue(changes, "$field can be granted but changes nothing in the shared activity")
        }
        // Výjimka musí být opravdu bez účinku navíc: „úplný záznam“ pošle totéž co trasa.
        assertEquals(sent(setOf(Field.ACT_ROUTE)), sent(setOf(Field.ACT_FULL_RECORD)))
    }

    @Test
    fun `body battery is shared as the day maximum whichever Garmin source the day comes from`() {
        fun bodyBattery(id: String, provider: Provider, hour: Int, value: Double): MetricObservation {
            val t = dayStart + hour * 3_600_000L
            return MetricObservation(id, provider, "acc", null, MetricType.BODY_BATTERY, t, t + 3_599_999L, value, zone, date.toString())
        }
        // Garmin Connect ukládá jeden řádek s maximem dne; přímo z hodinek přichází řada úseků, poslední bývá nejnižší.
        val fromConnect = listOf(bodyBattery("day", Provider.GARMIN_PERSONAL, 0, 92.0))
        val fromWatch = listOf(
            bodyBattery("h6", Provider.GARMIN_DIRECT, 6, 88.0), bodyBattery("h7", Provider.GARMIN_DIRECT, 7, 91.0),
            bodyBattery("h14", Provider.GARMIN_DIRECT, 14, 55.0), bodyBattery("h22", Provider.GARMIN_DIRECT, 22, 18.0),
        )
        fun shared(rows: List<MetricObservation>) = OwnerDayAssembler.assemble(date, rows).values[Field.BB_LAST]?.toString()

        assertEquals("92.0", shared(fromConnect))
        assertEquals("91.0", shared(fromWatch), "the evening value is not what the owner sees as the day's Body Battery")
        assertEquals("92.0", shared(fromWatch + fromConnect), "both sources on one day give the same value as the owner's chart")
        val watchDay = OwnerDayAssembler.assemble(date, fromWatch)
        assertEquals("""{"min":18.0,"max":91.0}""", watchDay.values[Field.BB_MIN_MAX].toString())
        assertEquals(dayStart + 8 * 3_600_000L - 1, watchDay.fieldTimestamps[Field.BB_LAST], "time of the peak, not of the last sample")
    }

    @Test
    fun `steps of a day come from one source, so two devices do not double them`() {
        fun steps(id: String, provider: Provider, value: Double) =
            MetricObservation(id, provider, "acc", null, MetricType.STEPS, dayStart, dayStart + 60_000L, value, zone, date.toString())
        val both = listOf(steps("w", Provider.WITHINGS_API, 7_900.0), steps("g", Provider.GARMIN_PERSONAL, 8_200.0))
        val day = OwnerDayAssembler.assemble(date, both)
        assertEquals("8200.0", day.values[Field.STEPS_DAILY].toString())
        assertNull(Projector.project(grant(setOf(Field.HR_DAILY)), day, 5), "steps leave only with their own permission")
        assertNull(assertNotNull(Projector.project(grant(setOf(Field.STEPS_DAILY)), day, 5)).measuredAtUtcMs)
    }

    @Test
    fun `the exact measurement time leaves the phone only with an intraday series`() {
        val day = OwnerDayAssembler.assemble(date, everyMetric)
        val daily = assertNotNull(Projector.project(grant(setOf(Field.HR_DAILY, Field.WEIGHT, Field.SLEEP_DURATION)), day, 5))
        assertNull(daily.measuredAtUtcMs, "daily values carry the time of the measurement")
        val withSeries = assertNotNull(Projector.project(grant(setOf(Field.HR_DAILY, Field.HR_SERIES)), day, 5))
        assertNotNull(withSeries.measuredAtUtcMs)
        assertNotEquals(daily.fields.keys, withSeries.fields.keys)
    }
}
