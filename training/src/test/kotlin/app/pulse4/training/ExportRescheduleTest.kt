package app.pulse4.training

import app.pulse4.domain.Sport
import app.pulse4.provider.ProviderError
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertSame

/** Garmin Connect v paměti: knihovna tréninků a kalendář. Odebrat položku kalendáře neumí (výchozí chování konektoru). */
private open class CalendarGarmin : GarminWorkoutApi {
    val workouts = LinkedHashMap<String, Pair<String, Workout>>()
    val calendar = mutableListOf<RemoteScheduled>()
    var upserts = 0
    var schedules = 0
    var timeoutAfterSchedule = false
    private var seq = 0

    override fun listWorkouts() = workouts.map { (id, p) -> RemoteWorkout(id, p.first, p.second.signature()) }
    override fun getWorkout(id: String) = workouts[id]?.let { RemoteWorkout(id, it.first, it.second.signature()) }
    override fun upsertWorkout(w: Workout, marker: String, existingId: String?): String {
        upserts++
        val id = existingId ?: "gw${++seq}"
        workouts[id] = "${w.name} $marker" to w
        return id
    }
    override fun listCalendar(date: String) = calendar.filter { it.date == date }
    override fun deleteWorkout(id: String) = error("nothing is deleted here")
    override fun schedule(workoutId: String, date: String): String {
        schedules++
        val id = "cal${++seq}"
        calendar += RemoteScheduled(id, workoutId, date)
        if (timeoutAfterSchedule) {
            timeoutAfterSchedule = false
            throw ProviderError.Timeout()
        }
        return id
    }
    override fun requestDeviceSync() = Unit
}

/** Konektor, který položku kalendáře odebrat umí. */
private class UnschedulingGarmin : CalendarGarmin() {
    var unschedules = 0
    override fun unschedule(calendarId: String) {
        unschedules++
        calendar.removeAll { it.calendarId == calendarId }
    }
}

/** Trénink přesunutý v plánu a položka kalendáře Garmin Connect, která mezitím zmizela nebo zůstala na starém dni. */
class ExportRescheduleTest {
    private val workout = Workout("w1", "Klus", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1800))), "me")
    private val rec = ExportRecord("abcdef123", "p1", 2, "sw1", OLD_DAY)

    private fun GarminWorkoutApi.export(r: ExportRecord): ExportRecord = assertIs<ExportOutcome.Finished>(ExportRunner(this).run(r, workout)).record

    @Test
    fun `moved workout is scheduled on the new day and the old calendar entry is removed`() {
        val g = UnschedulingGarmin()
        val done = g.export(rec)

        val moved = g.export(done.movedTo(NEW_DAY))

        assertEquals(listOf(NEW_DAY), g.calendar.map { it.date })
        assertEquals(g.calendar.single().calendarId, moved.garminCalendarId)
        assertEquals(emptyList(), moved.staleDates)
        assertEquals(1, g.upserts, "the workout itself is not uploaded again")
        assertEquals(2, g.schedules)
        assertEquals(1, g.unschedules)
        assertEquals(ExportLevel.DEVICE_REQUESTED, moved.level)
    }

    @Test
    fun `connector that cannot unschedule keeps the old day for a manual cleanup until it is gone`() {
        val g = CalendarGarmin()
        val done = g.export(rec)

        val moved = g.export(done.movedTo(NEW_DAY))

        assertEquals(setOf(OLD_DAY, NEW_DAY), g.calendar.map { it.date }.toSet())
        assertEquals(g.calendar.single { it.date == NEW_DAY }.calendarId, moved.garminCalendarId, "the new day gets its own entry")
        assertEquals(listOf(OLD_DAY), moved.staleDates)

        // Uživatel starou položku smazal v Garmin Connect: další export to zjistí čtením a den zapomene.
        g.calendar.removeAll { it.date == OLD_DAY }
        val again = g.export(moved)
        assertEquals(emptyList(), again.staleDates)
        assertEquals(2, g.schedules)
    }

    @Test
    fun `moving back to the old day adopts the entry that is still there instead of scheduling twice`() {
        val g = CalendarGarmin()
        val there = g.export(g.export(rec).movedTo(NEW_DAY))

        val back = g.export(there.movedTo(OLD_DAY))

        assertEquals(2, g.schedules, "the entry on the old day stayed, no second one")
        assertEquals(g.calendar.single { it.date == OLD_DAY }.calendarId, back.garminCalendarId)
        assertEquals(listOf(NEW_DAY), back.staleDates)
    }

    @Test
    fun `calendar entry deleted in Garmin Connect is scheduled again instead of trusting the stored id`() {
        val g = CalendarGarmin()
        val done = g.export(rec)
        g.calendar.clear()

        val again = g.export(done)

        assertEquals(1, g.calendar.size)
        assertEquals(2, g.schedules)
        assertEquals(g.calendar.single().calendarId, again.garminCalendarId)
    }

    @Test
    fun `rerun of an export whose entry is still there changes nothing`() {
        val g = CalendarGarmin()
        val done = g.export(rec)

        val again = g.export(done)

        assertEquals(1, g.schedules)
        assertEquals(done.garminCalendarId, again.garminCalendarId)
    }

    @Test
    fun `old day that cannot be reached does not stop the export and is checked again next time`() {
        val g = UnschedulingGarmin()
        val done = g.export(rec)
        val timingOut = object : GarminWorkoutApi by g {
            override fun unschedule(calendarId: String): Unit = throw ProviderError.Timeout()
        }

        val moved = timingOut.export(done.movedTo(NEW_DAY))
        assertEquals(listOf(OLD_DAY), moved.staleDates)
        assertEquals(ExportLevel.DEVICE_REQUESTED, moved.level)

        val cleaned = g.export(moved)
        assertEquals(emptyList(), cleaned.staleDates)
        assertEquals(listOf(NEW_DAY), g.calendar.map { it.date })
    }

    @Test
    fun `unexpected answer while cleaning the old day does not fail an export that is already scheduled`() {
        val g = UnschedulingGarmin()
        val done = g.export(rec)
        // Kalendář starého dne přijde v nečekaném tvaru (konektor vyhodí něco jiného než chybu služby).
        val broken = object : GarminWorkoutApi by g {
            override fun listCalendar(date: String): List<RemoteScheduled> =
                if (date == OLD_DAY) throw IllegalStateException("unexpected calendar shape") else g.listCalendar(date)
        }

        val moved = broken.export(done.movedTo(NEW_DAY))

        assertEquals(ExportLevel.DEVICE_REQUESTED, moved.level, "the workout is scheduled on the new day and the watch was asked")
        assertEquals(listOf(OLD_DAY), moved.staleDates, "the old day stays for the next check")
        assertEquals(emptyList(), g.export(moved).staleDates)
    }

    @Test
    fun `uncertain scheduling on the old day is settled by the cleanup after a move`() {
        val g = UnschedulingGarmin().apply { timeoutAfterSchedule = true }
        val unreadable = object : GarminWorkoutApi by g {
            var calls = 0
            override fun listCalendar(date: String): List<RemoteScheduled> {
                if (++calls == 2) throw ProviderError.Network("down")
                return g.listCalendar(date)
            }
        }
        val unsure = assertIs<ExportOutcome.NeedsVerification>(ExportRunner(unreadable).run(rec, workout)).record

        val moved = g.export(unsure.movedTo(NEW_DAY))

        assertEquals(listOf(NEW_DAY), g.calendar.map { it.date })
        assertEquals(emptyList(), moved.staleDates)
    }

    @Test
    fun `workout deleted in Garmin Connect forgets the old days of its calendar entries`() {
        val g = CalendarGarmin()
        val moved = g.export(g.export(rec).movedTo(NEW_DAY))
        g.workouts.clear()
        g.calendar.clear()

        val failed = assertIs<ExportOutcome.Failed>(ExportRunner(g).run(moved, workout)).record

        assertEquals(emptyList(), failed.staleDates)
        assertEquals(null, failed.garminCalendarId)
    }

    @Test
    fun `record that was never scheduled does not remember the old day and the same day changes nothing`() {
        val fresh = rec.movedTo(NEW_DAY)
        assertEquals(NEW_DAY, fresh.date)
        assertEquals(emptyList(), fresh.staleDates)

        val done = CalendarGarmin().export(rec)
        assertSame(done, done.movedTo(OLD_DAY))
        val moved = done.movedTo(NEW_DAY)
        assertEquals(null, moved.garminCalendarId)
        assertEquals(StepState.PENDING, moved.steps[ExportStep.SCHEDULE])
        assertEquals(ExportLevel.IN_GARMIN_CONNECT, moved.level, "until the new day is scheduled the workout is only in the library")
    }

    @Test
    fun `record stored by an older version reads without stale days`() {
        val old = """{"exportId":"abcdef123","planId":"p1","revision":2,"scheduledWorkoutId":"sw1","date":"$OLD_DAY","garminCalendarId":"cal2"}"""
        val r = Wire.json.decodeFromString(ExportRecord.serializer(), old)
        assertEquals(emptyList(), r.staleDates)
        assertEquals(listOf(OLD_DAY), r.copy(garminWorkoutId = "gw1").movedTo(NEW_DAY).staleDates)
    }

    private companion object {
        const val OLD_DAY = "2026-11-02"
        const val NEW_DAY = "2026-11-05"
    }
}
