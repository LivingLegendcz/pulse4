package app.pulse4.android.di

import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TimeRules
import app.pulse4.sync.Wire
import app.pulse4.withings.HcDaySteps
import app.pulse4.withings.HcExercise
import app.pulse4.withings.HcHeartWindows
import app.pulse4.withings.HcKind
import app.pulse4.withings.HcPoint
import app.pulse4.withings.HcSleep
import java.io.IOException
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Denní údaje z Health Connect nad skutečnou databází: přednost přímých zdrojů, pokračování po přerušení, návrat vypnuté aplikace. */
class HealthConnectDailyImportTest {
    private val env = WithingsTestEnv()
    private val sl = env.sl
    private val db = env.db
    private val now = System.currentTimeMillis()
    private val today: LocalDate = TimeRules.localDate(now, sl.settings.zoneId)
    private val yesterday = today.minusDays(1)
    private val hc = FakeDays()

    @AfterTest
    fun tearDown() = env.close()

    private fun at(day: LocalDate, hour: Int) = day.atTime(hour, 0).atZone(ZoneId.of(sl.settings.zoneId)).toInstant().toEpochMilli()

    private class FakeDays : HcDailyReader {
        val steps = ArrayList<HcDaySteps>()
        val sleeps = ArrayList<HcSleep>()
        val workouts = ArrayList<HcExercise>()
        val stepReads = ArrayList<Pair<LocalDate, LocalDate>>()
        var changed = setOf<LocalDate>()
        var deletions = false
        var expired = false
        var failReadsFrom: LocalDate? = null
        var tokens = 0

        override suspend fun newToken(kinds: Set<HcKind>) = "t${++tokens}"
        override suspend fun changes(token: String, zone: String) =
            HcDailyChanges(changed, deletions, "$token+", hasMore = false, expired = expired).also { changed = emptySet(); deletions = false; expired = false }
        override suspend fun sleep(fromMs: Long, toMs: Long) = sleeps.filter { it.startMs in fromMs until toMs }
        override suspend fun heartRate(fromMs: Long, toMs: Long) = HcHeartWindows()
        override suspend fun resting(fromMs: Long, toMs: Long) = emptyList<HcPoint>()
        override suspend fun hrv(fromMs: Long, toMs: Long) = emptyList<HcPoint>()
        override suspend fun steps(from: LocalDate, to: LocalDate, known: Set<String>): List<HcDaySteps> {
            failReadsFrom?.let { if (from <= it) throw IOException("binder died") }
            stepReads += from to to
            return steps.filter { it.date in from..to }
        }
        override suspend fun exercise(fromMs: Long, toMs: Long) = workouts.filter { it.startMs in fromMs until toMs }
    }

    private fun import(kinds: Set<HcKind> = HcKind.entries.toSet()) = runBlocking { sl.healthConnect.importAll(null, hc, kinds, now) }
    private fun steps(day: LocalDate) = db.observations().forDate(day.toString()).filter { it.type == "STEPS" }.map { it.toDomain() }
    private fun direct(type: MetricType, value: Double, day: LocalDate, provider: Provider = Provider.GARMIN_PERSONAL) =
        MetricObservation("$provider-$type-$day", provider, "me", null, type, at(day, 1), value = value, zoneId = sl.settings.zoneId, localDate = day.toString()).toRow()

    @Test
    fun `data of the direct source win whichever comes first and the other days stay from Health Connect`() {
        hc.steps += listOf(HcDaySteps(WATCH, yesterday, 8000), HcDaySteps(WATCH, today, 3000), HcDaySteps(PHONE, today, 2000))
        db.observations().upsert(listOf(direct(MetricType.STEPS, 7900.0, yesterday)))

        assertEquals(1, import().upserts, "only the counted value is new")
        assertEquals(listOf(7900.0), steps(yesterday).map { it.value })
        assertEquals(listOf(3000.0), steps(today).map { it.value }, "steps of the phone and the watch must not add up")

        // Garmin dnešek dodá až po Health Connect.
        db.observations().upsert(listOf(direct(MetricType.STEPS, 3100.0, today)))
        assertEquals(listOf(3100.0), steps(today).map { it.value })
        hc.changed = setOf(today)
        assertEquals(0, import().upserts)
        assertEquals(listOf(3100.0), steps(today).map { it.value })

        // Data Garminu zmizí (odpojený účet): den zase ukáže Health Connect.
        db.observations().markDeleted(listOf(direct(MetricType.STEPS, 0.0, today).id))
        hc.changed = setOf(today)
        import()
        assertEquals(listOf(3000.0), steps(today).map { it.value })
    }

    @Test
    fun `sleep of the direct source hides the whole night and a heart rate from the scale hides nothing`() {
        hc.sleeps += HcSleep(WATCH, at(yesterday, 23), at(today, 7), null)
        import()
        assertEquals(listOf(8 * 3600.0), db.observations().forDate(today.toString()).filter { it.type == "SLEEP_DURATION" }.map { it.value })
        db.observations().upsert(listOf(direct(MetricType.SLEEP_DURATION, 27_000.0, today, Provider.WITHINGS_API), direct(MetricType.HEART_RATE, 66.0, today, Provider.WITHINGS_API)))
        assertEquals(listOf("WITHINGS_API"), db.observations().forDate(today.toString()).filter { it.type == "SLEEP_DURATION" }.map { it.provider })
        assertTrue(db.observations().directDays(listOf("HEART_RATE"), today.toString(), today.toString()).isEmpty())
    }

    @Test
    fun `an interrupted first read continues where it stopped and later only changed days are read`() {
        hc.steps += (0L..28L).map { HcDaySteps(WATCH, today.minusDays(it), 1000 + it) }
        hc.failReadsFrom = today.minusDays(10)
        assertFailsWith<IOException> { import() }
        assertEquals(1, steps(today).size, "the newest week is already usable")
        assertNotNull(sl.healthConnect.areaState().lastError)

        hc.failReadsFrom = null
        hc.stepReads.clear()
        import()
        assertTrue(hc.stepReads.none { it.second > today.minusDays(7) }, "the finished week is not read again: ${hc.stepReads}")
        assertEquals(1, steps(today.minusDays(28)).size)
        assertNull(sl.healthConnect.areaState().lastError)
        assertEquals(1, hc.tokens)

        hc.stepReads.clear()
        hc.steps.removeAll { it.date == today }
        hc.steps += HcDaySteps(WATCH, today, 5000)
        hc.changed = setOf(today)
        assertEquals(1, import().upserts)
        assertEquals(listOf(yesterday to today), hc.stepReads)
        assertEquals(listOf(5000.0), steps(today).map { it.value })
    }

    @Test
    fun `newly allowed data and an expired token read the window again`() {
        import(setOf(HcKind.SLEEP))
        hc.steps += HcDaySteps(WATCH, yesterday, 8000)
        import(setOf(HcKind.SLEEP, HcKind.STEPS))
        assertEquals(1, steps(yesterday).size)
        hc.steps += HcDaySteps(WATCH, today.minusDays(5), 6000)
        hc.expired = true
        import(setOf(HcKind.SLEEP, HcKind.STEPS))
        assertEquals(1, steps(today.minusDays(5)).size)
    }

    private fun workout(id: String, hour: Int, origin: String = WATCH) = HcExercise(id, origin, at(yesterday, hour), at(yesterday, hour + 1), 56, distanceM = 9000.0)
    private fun ids() = db.activities().allIds().sorted()

    @Test
    fun `a workout gives way to the same workout from Garmin and hands over the user's note`() {
        hc.workouts += listOf(workout("run", 10), workout("evening", 18))
        assertEquals(2, import().upserts)
        assertEquals(listOf("hc-evening", "hc-run"), ids())
        val store = RoomActivityStore(db)
        assertTrue(ActivityEditing.save(store, "hc-run", ActivityChange(notes = "vítr")))

        val garmin = Activity("garmin-1", Provider.GARMIN_PERSONAL, "me", "1", Sport.RUNNING, at(yesterday, 10) - 60_000, sl.settings.zoneId, 3700.0)
        store.upsert(garmin.toRow(Wire.json.encodeToString(Activity.serializer(), garmin)))

        assertEquals(listOf("garmin-1", "hc-evening"), ids())
        assertEquals("vítr", ActivityEditing.activity(store.get("garmin-1")!!.json)?.notes)
        hc.changed = setOf(yesterday)
        import()
        assertEquals(listOf("garmin-1", "hc-evening"), ids())
        // Smazaný trénink z Health Connect zmizí i tady.
        hc.workouts.removeAll { it.id == "evening" }
        hc.deletions = true
        import()
        assertEquals(listOf("garmin-1"), ids())
    }

    @Test
    fun `a deleted workout comes back neither from Health Connect nor as a copy of the one deleted from Garmin`() {
        val store = RoomActivityStore(db)
        val garmin = Activity("garmin-1", Provider.GARMIN_PERSONAL, "me", "1", Sport.RUNNING, at(yesterday, 10) - 60_000, sl.settings.zoneId, 3700.0)
        ActivityEditing.put(store, garmin)
        assertTrue(DeletedActivities.delete(store, "garmin-1", inGarmin = false, now))
        hc.workouts += listOf(workout("run", 10), workout("evening", 18))
        import()
        assertEquals(listOf("hc-evening"), ids())

        DeletedActivities.delete(store, "hc-evening", inGarmin = false, now)
        for (id in listOf("garmin-1", "hc-evening")) DeletedActivities.purge(store, id)
        hc.changed = setOf(yesterday)
        import()
        ActivityEditing.put(store, garmin.copy(id = "garmin-2", startUtcMs = at(yesterday, 18) + 60_000))
        assertEquals(emptyList(), ids())
    }

    @Test
    fun `a switched off app hands the day to another one and comes back`() {
        hc.steps += listOf(HcDaySteps(WATCH, yesterday, 8000), HcDaySteps(PHONE, yesterday, 5000))
        hc.workouts += workout("run", 10)
        import()
        runBlocking { sl.healthConnect.setOriginCounted(WATCH, counted = false, nowMs = now) }
        assertEquals(listOf(5000.0), steps(yesterday).map { it.value })
        assertTrue(ids().isEmpty())
        import()
        assertTrue(ids().isEmpty())
        assertEquals(false, sl.healthConnect.origins().single { it.packageName == WATCH }.counted)

        runBlocking { sl.healthConnect.setOriginCounted(WATCH, counted = true, nowMs = now) }
        import()
        assertEquals(listOf(8000.0), steps(yesterday).map { it.value })
        assertEquals(listOf("hc-run"), ids())
        assertEquals(setOf(HcKind.STEPS, HcKind.ACTIVITIES), sl.healthConnect.origins().single { it.packageName == WATCH }.kinds)
    }

    private companion object {
        const val WATCH = "com.example.watch"
        const val PHONE = "com.example.phone"
    }
}
