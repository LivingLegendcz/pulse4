package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Sport
import app.pulse4.training.DurationSpec
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportOutcome
import app.pulse4.training.ExportRecord
import app.pulse4.training.ExportStep
import app.pulse4.training.GarminWorkoutApi
import app.pulse4.training.RemoteScheduled
import app.pulse4.training.RemoteWorkout
import app.pulse4.training.StepState
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Záznam exportu tréninku v databázi: musí existovat dřív, než se v Garmin Connect cokoli změní. */
class ExportServiceTest {

    private val workout = Workout(
        id = "w1",
        name = "Klus",
        sport = Sport.RUNNING,
        nodes = listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1800))),
        ownerId = "me",
    )

    /** Garmin Connect v paměti; jednotlivá volání lze nechat selhat. */
    private class FakeGarmin : GarminWorkoutApi {
        val stored = LinkedHashMap<String, Workout>()
        val calendar = ArrayList<RemoteScheduled>()
        var creates = 0
        var onCreate: () -> Unit = {}
        var afterCreate: () -> Unit = {}
        var onGet: () -> Unit = {}

        override fun listWorkouts() = stored.map { RemoteWorkout(it.key, it.value.name, "") }
        override fun getWorkout(id: String): RemoteWorkout? {
            onGet()
            return stored[id]?.let { RemoteWorkout(id, it.name, it.signature()) }
        }
        override fun upsertWorkout(w: Workout, marker: String, existingId: String?): String {
            val id = existingId ?: run {
                onCreate()
                creates++
                "gw$creates"
            }
            stored[id] = w.copy(name = "${w.name} $marker")
            if (existingId == null) afterCreate()
            return id
        }
        override fun listCalendar(date: String) = calendar.filter { it.date == date }
        override fun schedule(workoutId: String, date: String): String {
            calendar += RemoteScheduled("cal${calendar.size + 1}", workoutId, date)
            return calendar.last().calendarId
        }
        override fun requestDeviceSync(): Unit = throw UnsupportedOperationException("not supported")
    }

    private fun service(db: AppDatabase, garmin: GarminWorkoutApi) = ExportService({ db.plans() }, { garmin }, { true })

    private fun ExportService.export() = run("plan", 3, "sw1", "2026-12-20", workout)

    @Test
    fun `record is in the database before the first write to Garmin Connect`() = withJdbcRoomDb { db ->
        val garmin = FakeGarmin()
        val service = service(db, garmin)
        var atCreate: ExportRecord? = null
        garmin.onCreate = { atCreate = service.records("plan").singleOrNull() }

        val out = service.export()

        val seen = assertNotNull(atCreate, "the record must be stored before the workout is created")
        assertTrue(seen.createAttempted)
        assertNull(seen.garminWorkoutId)
        assertIs<ExportOutcome.Finished>(out)
        assertEquals(out.record, service.records("plan").single())
        assertEquals(ExportLevel.SCHEDULED, out.record.level)
    }

    @Test
    fun `unexpected connector error after create keeps the workout id for the next attempt`() = withJdbcRoomDb { db ->
        val garmin = FakeGarmin()
        val service = service(db, garmin)
        garmin.onGet = { throw IllegalStateException("unexpected response shape") }

        val failed = service.export()

        assertIs<ExportOutcome.Failed>(failed)
        val kept = service.records("plan").single()
        assertEquals("gw1", kept.garminWorkoutId)
        assertEquals(StepState.DONE, kept.steps[ExportStep.UPSERT])

        garmin.onGet = {}
        val out = service.export()

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(1, garmin.creates, "the second attempt must continue with the workout that already exists")
        assertEquals(1, garmin.calendar.size)
    }

    @Test
    fun `process death right after create is recovered through the marker in the workout name`() = withJdbcRoomDb { db ->
        val garmin = FakeGarmin()
        val service = service(db, garmin)
        // Konec procesu mezi odpovědí Garminu a uložením ID: runner ani služba už nic neuloží.
        garmin.afterCreate = { throw ProcessDied() }

        assertFailsWith<ProcessDied> { service.export() }

        val left = service.records("plan").single()
        assertNull(left.garminWorkoutId)
        assertTrue(left.createAttempted)
        assertTrue(garmin.stored.values.single().name.endsWith(left.marker))

        garmin.afterCreate = {}
        val out = service.export()

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(1, garmin.creates, "no second workout in Garmin Connect")
        assertEquals("gw1", out.record.garminWorkoutId)
        assertEquals(left.exportId, out.record.exportId)
    }

    @Test
    fun `two exports of the same workout started together create one workout`() = withJdbcRoomDb { db ->
        val garmin = FakeGarmin()
        val service = service(db, garmin)
        val start = CountDownLatch(1)
        val outcomes = java.util.Collections.synchronizedList(ArrayList<ExportOutcome>())

        val threads = (1..2).map {
            thread {
                start.await(5, TimeUnit.SECONDS)
                outcomes += service.export()
            }
        }
        start.countDown()
        threads.forEach { it.join(10_000) }

        assertEquals(2, outcomes.size)
        assertTrue(outcomes.all { it is ExportOutcome.Finished }, "outcomes ${outcomes.map { it::class.simpleName to it.record.message }}")
        assertEquals(1, garmin.creates)
        assertEquals(1, garmin.calendar.size)
        assertEquals(1, service.records("plan").size)
    }

    @Test
    fun `workout moved in the plan is scheduled on its new day and the old day is kept for a manual cleanup`() = withJdbcRoomDb { db ->
        val garmin = FakeGarmin()
        val service = service(db, garmin)
        val first = service.export()
        assertEquals("cal1", first.record.garminCalendarId)

        // Dřív se uložené ID položky přeneslo na nový den a trénink se tam nikdy nenaplánoval.
        val out = service.run("plan", 4, "sw1", "2026-12-22", workout)

        assertIs<ExportOutcome.Finished>(out, "message '${out.record.message}'")
        assertEquals(listOf("2026-12-20", "2026-12-22"), garmin.calendar.map { it.date })
        assertEquals("cal2", out.record.garminCalendarId)
        val stored = service.records("plan").single()
        assertEquals("2026-12-22", stored.date)
        assertEquals(4, stored.revision)
        assertEquals(listOf("2026-12-20"), stored.staleDates, "this connector cannot unschedule, so the user is told which day to clean up")
        assertEquals(1, garmin.creates)

        // Uživatel starou položku smazal v Garmin Connect; další export to ověří a den zapomene.
        garmin.calendar.removeAll { it.date == "2026-12-20" }
        service.run("plan", 4, "sw1", "2026-12-22", workout)
        assertEquals(emptyList(), service.records("plan").single().staleDates)
        assertEquals(1, garmin.calendar.size)
    }

    private class ProcessDied : Error("simulated process death")
}
