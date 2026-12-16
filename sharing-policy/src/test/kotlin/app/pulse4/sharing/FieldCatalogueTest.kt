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
    fun `the exact measurement time leaves the phone only with an intraday series`() {
        val day = OwnerDayAssembler.assemble(date, everyMetric)
        val daily = assertNotNull(Projector.project(grant(setOf(Field.HR_DAILY, Field.WEIGHT, Field.SLEEP_DURATION)), day, 5))
        assertNull(daily.measuredAtUtcMs, "daily values carry the time of the measurement")
        val withSeries = assertNotNull(Projector.project(grant(setOf(Field.HR_DAILY, Field.HR_SERIES)), day, 5))
        assertNotNull(withSeries.measuredAtUtcMs)
        assertNotEquals(daily.fields.keys, withSeries.fields.keys)
    }
}
