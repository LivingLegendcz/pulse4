package app.pulse4.android

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.android.di.GarminDailyMetrics
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.garmin.GarminDayKeys
import app.pulse4.garmin.GarminEndpointsConfig
import app.pulse4.garmin.ResponseMapper
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.SyncArea
import app.pulse4.ui.Aggregation
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Obnova RHR/kroků/stresu po 0.2.x: deduplikace klíčů 0.1.x vs. 0.2.x, reset kurzorů a ochrana proti dvojímu započtení kroků. */
class GarminDailyMetricsRoomTest {
    private val acc = "acc-1"
    private val prov = Provider.GARMIN_PERSONAL.name

    private fun oldId(type: MetricType, date: String, tag: String) =
        ImportKey.of(Provider.GARMIN_PERSONAL, acc, null, listOf(type.name, date, tag))

    private fun row(id: String, type: MetricType, date: String, value: Double, start: Long, end: Long? = null, deleted: Boolean = false, provider: String = prov) =
        ObservationRow(id, provider, acc, null, type.name, start, end, value, "UTC", date, "OK", 1, deleted)

    private fun active(db: app.pulse4.android.data.AppDatabase, type: MetricType, date: String) =
        db.observations().forTypeInRange(type.name, date, date).filter { it.provider == prov }

    @Test
    fun `restoreOnce merges old-key and canonical rows, respects tombstones and exclusions, resets cursors once`() = withJdbcRoomDb { db ->
        val steps = MetricType.STEPS
        val rhr = MetricType.RESTING_HEART_RATE
        val d1 = "2026-11-10"; val d2 = "2026-11-11"; val d3 = "2026-11-12"

        // d1: old 0.1.x row (3000 steps) + newer canonical row from 0.2.1 (8000) -> one active row, newest value
        val d1Old = oldId(steps, d1, "old")
        val d1Canon = GarminDailyMetrics.canonicalId(acc, steps, d1)
        // d2: user deleted the canonical day, an old row is still active -> must NOT be resurrected
        val d2Old = oldId(steps, d2, "old")
        val d2Canon = GarminDailyMetrics.canonicalId(acc, steps, d2)
        // d3: user excluded the old row -> exclusion moves to canonical id, nothing active remains
        val d3Old = oldId(steps, d3, "old")
        val d3Canon = GarminDailyMetrics.canonicalId(acc, steps, d3)
        // RHR: only an old row -> converted to canonical in place (history kept)
        val rhrOld = oldId(rhr, d1, "old")
        val rhrCanon = GarminDailyMetrics.canonicalId(acc, rhr, d1)
        // other provider on the same day is never touched
        val hc = row("hc-steps", steps, d1, 1234.0, 1_000L, 2_000L, provider = Provider.HEALTH_CONNECT.name)

        db.observations().upsert(listOf(
            row(d1Old, steps, d1, 3000.0, 100L, null),
            row(d1Canon, steps, d1, 8000.0, 100L, 900L),
            row(d2Canon, steps, d2, 1.0, 200L, 250L, deleted = true),
            row(d2Old, steps, d2, 5000.0, 200L, null),
            row(d3Old, steps, d3, 4000.0, 300L, null, deleted = true),
            row(rhrOld, rhr, d1, 57.0, 100L, 500L),
            hc,
        ))
        db.exclusions().put(ExcludedRow(d3Old, 9_000L))

        val states = RoomAreaStateStore(db)
        for (a in SyncArea.entries) states.put(a, AreaState(cursorMs = 777L, lastSuccessMs = 5L, lastAttemptMs = 5L, lastError = "Partial:STEPS=EmptyResponse", retryNotBeforeMs = 99L))
        val flags = HashMap<String, String>()

        assertTrue(GarminDailyMetrics.restoreOnce(db, states, flags::get, flags::put))
        assertEquals("true", flags[GarminDailyMetrics.RESTORE_FLAG])

        // d1 steps: exactly one active Garmin row = canonical, newest value (no double count)
        val d1Rows = active(db, steps, d1)
        assertEquals(listOf(d1Canon), d1Rows.map { it.id })
        assertEquals(8000.0, d1Rows.single().value)
        // d2: deleted day stays deleted
        assertTrue(active(db, steps, d2).isEmpty())
        // d3: exclusion remapped, no active rows
        assertTrue(active(db, steps, d3).isEmpty())
        val ex = db.exclusions().allIds().toSet()
        assertTrue(d3Canon in ex && d3Old !in ex)
        // RHR history preserved under the canonical id
        val rhrRows = active(db, rhr, d1)
        assertEquals(listOf(rhrCanon), rhrRows.map { it.id })
        assertEquals(57.0, rhrRows.single().value)
        // other provider untouched
        assertEquals(1, db.observations().forTypeInRange(steps.name, d1, d1).count { it.id == "hc-steps" })

        // cursors reset only for the affected areas; error and retry state cleared; others untouched
        for (a in listOf(SyncArea.HEART_RATE, SyncArea.STEPS_STRESS)) {
            val st = states.get(a)
            assertNull(st.cursorMs); assertNull(st.lastError); assertNull(st.retryNotBeforeMs)
            assertEquals(5L, st.lastSuccessMs)
        }
        for (a in listOf(SyncArea.SLEEP, SyncArea.HRV, SyncArea.BODY_BATTERY, SyncArea.WEIGHT)) {
            assertEquals(777L, states.get(a).cursorMs, "$a se nemá resetovat")
        }

        // second call is a no-op (flag): cursors set by later syncs survive
        states.put(SyncArea.STEPS_STRESS, AreaState(cursorMs = 1234L))
        assertFalse(GarminDailyMetrics.restoreOnce(db, states, flags::get, flags::put))
        assertEquals(1234L, states.get(SyncArea.STEPS_STRESS).cursorMs)
    }

    @Test
    fun `restoreOnce does not set the flag when a step fails so it is retried on the next sync`() = withJdbcRoomDb { db ->
        val failing = object : AreaStateStore {
            override fun get(area: SyncArea) = AreaState(cursorMs = 1L)
            override fun put(area: SyncArea, state: AreaState) { throw IllegalStateException("db busy") }
        }
        val flags = HashMap<String, String>()
        assertFalse(GarminDailyMetrics.restoreOnce(db, failing, flags::get, flags::put))
        assertNull(flags[GarminDailyMetrics.RESTORE_FLAG])
    }

    @Test
    fun `supersedeNonCanonical retires old-key Garmin rows of the same day so steps cannot be summed twice`() = withJdbcRoomDb { db ->
        val steps = MetricType.STEPS
        val date = "2026-11-15"
        val old = oldId(steps, date, "old")
        val canon = GarminDailyMetrics.canonicalId(acc, steps, date)
        val otherDay = oldId(steps, "2026-11-14", "old")
        db.observations().upsert(listOf(
            row(old, steps, date, 3000.0, 100L),
            row(otherDay, steps, "2026-11-14", 6000.0, 50L),
            row("hc", steps, date, 999.0, 100L, 200L, provider = Provider.HEALTH_CONNECT.name),
        ))
        val incoming = MetricObservation(
            id = canon, provider = Provider.GARMIN_PERSONAL, accountId = acc, externalId = null, type = steps,
            startUtcMs = 100L, endUtcMs = 900L, value = 8200.0, zoneId = "UTC", localDate = date,
        )
        db.runInTransaction {
            GarminDailyMetrics.supersedeNonCanonical(db, listOf(incoming))
            db.observations().upsert(listOf(incoming.toRow()))
        }
        val rows = active(db, steps, date)
        assertEquals(listOf(canon), rows.map { it.id })
        assertEquals(8200.0, rows.sumOf { it.value }, "denní součet Garminu je právě jedna hodnota")
        assertEquals(listOf(otherDay), active(db, steps, "2026-11-14").map { it.id }, "jiný den se nemění")
        assertEquals(1, db.observations().forTypeInRange(steps.name, date, date).count { it.provider == Provider.HEALTH_CONNECT.name })
    }

    // ---- noční souhrny: jedna noc = jeden řádek na metriku ----

    /** Specifikace spánku z assetu, který aplikace dodává (test běží s adresářem modulu jako pracovním). */
    private fun sleepSpecs() = listOf("src/main/assets/garmin_endpoints.json", "app/src/main/assets/garmin_endpoints.json")
        .map(::File).first { it.exists() }.readText()
        .let { GarminEndpointsConfig.parse(it) }.endpoints.filter { it.area == SyncArea.SLEEP }

    private val nightEnd = 1_736_924_405_000L
    private val firstStart = 1_736_897_964_000L // 2025-01-14T23:39:24Z

    /** Tvar podle docs/samples/sleep.json: `id` Garminu je roven `sleepStartTimestampGMT`. */
    private fun nightBody(start: Long, seconds: Int, date: String = "2025-01-15", end: Long = nightEnd) =
        """[{"id": $start, "calendarDate": "$date", "sleepTimeSeconds": $seconds, "deepSleepSeconds": 5000,
             "sleepScores": {"overall": {"value": 80}}, "sleepStartTimestampGMT": $start, "sleepEndTimestampGMT": $end}]"""

    private fun mapNight(body: String): List<MetricObservation> =
        sleepSpecs().flatMap { ResponseMapper.map(it, body, acc, "Europe/Prague").items }

    /** Stejný krok jako sink SyncEngine v ImportService.runAllLocked. */
    private fun sink(db: AppDatabase, items: List<MetricObservation>) = db.runInTransaction<Int> { GarminDailyMetrics.storeBatch(db, items) }

    @Test
    fun `revised Garmin night leaves one active row per sleep metric`() = withJdbcRoomDb { db ->
        sink(db, mapNight(nightBody(firstStart, 26_000)))
        // Garmin (nebo uživatel v Garmin Connect) posunul začátek o 25 minut dřív; noc přijde znovu v klouzavém okně.
        sink(db, mapNight(nightBody(firstStart - 25 * 60_000L, 27_500)))

        val rows = db.observations().forDate("2025-01-15")
        val duration = rows.filter { it.type == MetricType.SLEEP_DURATION.name }
        assertEquals(1, duration.size, "night 2025-01-15 has ${duration.size} active SLEEP_DURATION rows")
        assertEquals(27_500.0, Aggregation.value(MetricType.SLEEP_DURATION, rows.map { it.toDomain() }))
        assertEquals(firstStart - 25 * 60_000L, duration.single().startUtcMs, "the stored window is the revised one")
        assertTrue(rows.groupBy { it.type }.values.all { it.size == 1 }, "one row per metric: ${rows.map { it.type }}")
    }

    @Test
    fun `night stored by an older version under the Garmin id is replaced when it is fetched again`() = withJdbcRoomDb { db ->
        val legacy = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:$firstStart"
        val otherNight = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:${firstStart - 86_400_000L}"
        db.observations().upsert(listOf(
            row(legacy, MetricType.SLEEP_DURATION, "2025-01-15", 26_000.0, firstStart, nightEnd),
            row(otherNight, MetricType.SLEEP_DURATION, "2025-01-14", 25_000.0, firstStart - 86_400_000L, nightEnd - 86_400_000L),
            row("hc-night", MetricType.SLEEP_DURATION, "2025-01-15", 24_000.0, firstStart, nightEnd, provider = Provider.HEALTH_CONNECT.name),
        ))
        sink(db, mapNight(nightBody(firstStart - 25 * 60_000L, 27_500)))

        val garmin = active(db, MetricType.SLEEP_DURATION, "2025-01-15")
        assertEquals(listOf(GarminDayKeys.id(acc, MetricType.SLEEP_DURATION, "2025-01-15")), garmin.map { it.id })
        assertEquals(27_500.0, garmin.single().value)
        assertEquals(listOf(otherNight), active(db, MetricType.SLEEP_DURATION, "2025-01-14").map { it.id }, "another night is untouched")
        assertEquals(1, db.observations().forDate("2025-01-15").count { it.provider == Provider.HEALTH_CONNECT.name }, "other sources are untouched")
    }

    @Test
    fun `unchanged days of the rolling window are not written again`() = withJdbcRoomDb { db ->
        val night = mapNight(nightBody(firstStart, 26_000))
        assertEquals(night.size, sink(db, night))
        assertEquals(0, sink(db, night), "an identical re-fetch must not rewrite rows")
        val revised = mapNight(nightBody(firstStart, 26_600))
        assertEquals(1, sink(db, revised), "only the changed metric is written")
        assertEquals(26_600.0, active(db, MetricType.SLEEP_DURATION, "2025-01-15").single().value)
    }

    @Test
    fun `collapseNightsOnce keeps the last written row of a night stored twice and re-reads the window`() = withJdbcRoomDb { db ->
        val tentative = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:$firstStart"
        val revised = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:${firstStart - 25 * 60_000L}"
        val single = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:${firstStart + 86_400_000L}"
        val hrvOld = ImportKey.of(Provider.GARMIN_PERSONAL, acc, null, listOf("HRV", "1736920000000", ""))
        val hrvNew = ImportKey.of(Provider.GARMIN_PERSONAL, acc, null, listOf("HRV", "1736930000000", ""))
        // Pořadí zápisu = pořadí, v jakém je Garmin vracel: nejdřív předběžná noc, potom opravená (delší okno, dřívější začátek).
        db.observations().upsert(listOf(row(tentative, MetricType.SLEEP_DURATION, "2025-01-15", 26_000.0, firstStart, nightEnd)))
        db.observations().upsert(listOf(row(hrvOld, MetricType.HRV, "2025-01-15", 48.0, 1_736_920_000_000L)))
        db.observations().upsert(listOf(row(revised, MetricType.SLEEP_DURATION, "2025-01-15", 27_500.0, firstStart - 25 * 60_000L, nightEnd)))
        db.observations().upsert(listOf(row(hrvNew, MetricType.HRV, "2025-01-15", 51.0, 1_736_930_000_000L)))
        db.observations().upsert(listOf(
            row(single, MetricType.SLEEP_DURATION, "2025-01-16", 25_000.0, firstStart + 86_400_000L, nightEnd + 86_400_000L),
            row("hc-night", MetricType.SLEEP_DURATION, "2025-01-15", 24_000.0, firstStart, nightEnd, provider = Provider.HEALTH_CONNECT.name),
        ))
        val states = RoomAreaStateStore(db)
        for (area in SyncArea.entries) states.put(area, AreaState(cursorMs = 5_000L, lastSuccessMs = 5_000L))
        val flags = HashMap<String, String>()

        assertTrue(GarminDailyMetrics.collapseNightsOnce(db, states, flags::get, flags::put))

        assertEquals(listOf(revised), active(db, MetricType.SLEEP_DURATION, "2025-01-15").map { it.id }, "the row Garmin returned last stays")
        assertEquals(listOf(hrvNew), active(db, MetricType.HRV, "2025-01-15").map { it.id })
        assertEquals(listOf(single), active(db, MetricType.SLEEP_DURATION, "2025-01-16").map { it.id }, "a night stored once is not rewritten")
        assertEquals(1, db.observations().forDate("2025-01-15").count { it.provider == Provider.HEALTH_CONNECT.name })
        assertNull(states.get(SyncArea.SLEEP).cursorMs, "sleep window is fetched again")
        assertNull(states.get(SyncArea.HRV).cursorMs)
        assertEquals(5_000L, states.get(SyncArea.STEPS_STRESS).cursorMs, "other areas keep their cursor")
        assertEquals("true", flags[GarminDailyMetrics.NIGHT_COLLAPSE_FLAG])
        assertFalse(GarminDailyMetrics.collapseNightsOnce(db, states, flags::get, flags::put), "runs once")
    }

    @Test
    fun `collapseNights prefers the later write also when the revision made the window shorter`() = withJdbcRoomDb { db ->
        val first = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:$firstStart"
        val later = "GARMIN_PERSONAL|$acc|id:SLEEP_DURATION:${firstStart + 40 * 60_000L}"
        db.observations().upsert(listOf(row(first, MetricType.SLEEP_DURATION, "2025-01-15", 26_000.0, firstStart, nightEnd)))
        db.observations().upsert(listOf(row(later, MetricType.SLEEP_DURATION, "2025-01-15", 23_600.0, firstStart + 40 * 60_000L, nightEnd)))
        // Předběžný řádek se mezitím přepsal beze změny pořadí novějšího: novější zápis má stále vyšší rowid.
        assertEquals(1, GarminDailyMetrics.collapseNights(db))
        assertEquals(listOf(later), active(db, MetricType.SLEEP_DURATION, "2025-01-15").map { it.id })
    }
}
