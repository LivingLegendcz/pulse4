package app.pulse4.android.ui

import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.Illness
import app.pulse4.analytics.RecoveryKind
import app.pulse4.analytics.RunGoal
import app.pulse4.analytics.RunKind
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingLevel
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toRow
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.provider.SyncArea
import app.pulse4.provider.SyncArea.HRV
import app.pulse4.provider.SyncArea.SLEEP
import app.pulse4.provider.SyncArea.WEIGHT
import app.pulse4.sync.Wire
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.WorkoutPreset
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.roundToInt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class DailyTrainingLoaderTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val now = Instant.parse("2026-12-29T08:00:00Z").toEpochMilli()
    private val hour = 3_600_000L

    private fun AppDatabase.save(id: String, startedH: Int, tags: Set<String> = emptySet(), change: (Activity) -> Activity = { it }) {
        val a = change(Activity(id, Provider.GARMIN_PERSONAL, "me", id, Sport.RUNNING, now - startedH * hour, zone.id, totalTimeS = 3000.0, tags = tags))
        activities().upsert(a.toRow(Wire.json.encodeToString(Activity.serializer(), a)))
    }

    private fun AppDatabase.load(settings: Settings, vararg synced: Pair<SyncArea, Long>): DailyTraining.Result = day(settings, *synced).training

    private fun AppDatabase.day(settings: Settings, vararg synced: Pair<SyncArea, Long>): TrainingDay {
        synced.forEach { (area, ms) -> areaStates().put(AreaStateRow(area.name, null, ms, ms, null, null)) }
        return DailyTrainingLoader.load(this, settings, zone, now)
    }

    @Test
    fun `stored activities, birth date and today's plan reach the advice`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        assertEquals(DailyTraining.Result.NoActivities, db.load(settings))
        (3..27 step 2).forEach { d -> db.save("easy-$d", d * 24) { it.copy(aerobicTrainingEffect = 2.0) } }
        assertEquals(TrainingLevel.REGULAR, assertIs<DailyTraining.Result.Advice>(db.load(settings)).level) // věk neznáme
        settings.put(KEY_BIRTH_DATE, "1985-05-05")
        assertEquals(TrainingLevel.HARD, assertIs<DailyTraining.Result.Advice>(db.load(settings)).level)

        assertEquals(TrainingChoice.RUN, assertIs<DailyTraining.Result.Advice>(db.load(settings)).options.first().choice)
        settings.trainingChoiceOrder = "MOBILITY"
        assertEquals(TrainingChoice.MOBILITY to TrainingChoice.RUN, assertIs<DailyTraining.Result.Advice>(db.load(settings)).options.let { it[0].choice to it[2].choice })
        settings.trainingChoiceOrder = null

        settings.illness = Illness(LocalDate.parse("2026-12-28"))
        assertEquals(2, assertIs<DailyTraining.Result.Ill>(db.load(settings)).day)
        settings.illness = null
        assertNull(Settings(db).illness)

        db.save("tempo", 20) { it.copy(aerobicTrainingEffect = 4.2) }
        db.save("tempo-s1", 19, tags = setOf("multisport-leg", "parent:tempo"))
        db.activities().upsert(ActivityRow("broken", now - hour, "RUNNING", "{broken"))
        val workout = WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE).workout
        RoomPlanStore(db).saveRevision(PlanRevision("p1", "me", 1, null, "me", now, listOf(ScheduledWorkout("w1", workout, "me", "2026-12-29"))))
        settings.put(Settings.KEY_OWN_PLAN_ID, "p1")
        val advice = assertIs<DailyTraining.Result.Advice>(db.load(settings))
        assertEquals(Triple("tempo", Strain.HARD, TrainingLevel.LIGHT), Triple(advice.last.id, advice.last.strain, advice.level))
        assertEquals(DailyTraining.Planned("w1", workout.name, demanding = true) to true, advice.planned to advice.planTooHard)
    }

    @Test
    fun `a saved running goal plans the week and today's run comes first`() = withJdbcRoomDb { db ->
        val settings = Settings(db).also { it.put(KEY_BIRTH_DATE, "1985-05-05") }
        (3..27 step 2).forEach { d -> db.save("easy-$d", d * 24) { it.copy(aerobicTrainingEffect = 2.0, distanceM = 8_000.0) } }
        assertNull(db.day(settings).plan)
        val today = LocalDate.parse("2026-12-29")
        settings.runGoal = RunGoal(10_000, LocalDate.parse("2027-02-28"), 3, today)
        settings.trainingChoiceOrder = "MOBILITY"
        assertEquals(settings.runGoal, Settings(db).runGoal)
        val day = db.day(settings)
        val run = day.plan!!.on(today)!! // úterý
        assertEquals(RunKind.FAST to run, run.kind to assertIs<DailyTraining.Result.Advice>(day.training).options.first().planned)
        db.save("done", 1) { it.copy(aerobicTrainingEffect = 2.0, distanceM = 6_000.0) }
        val after = db.day(settings)
        assertEquals(setOf(run), after.plan!!.done.keys)
        assertNull(assertIs<DailyTraining.Result.Advice>(after.training).eased)
        settings.runGoal = null
        assertNull(Settings(db).runGoal)
    }

    @Test
    fun `a source that stopped a week ago is called out, one abandoned months ago is ignored`() = withJdbcRoomDb { db ->
        val settings = Settings(db)
        db.save("run", 12 * 24)
        val days = { n: Int -> now - n * 24 * hour }
        assertEquals(DailyTraining.Result.OldData(days(10)), db.load(settings, SLEEP to days(10), HRV to days(40), WEIGHT to days(0)))
        assertNull(assertIs<DailyTraining.Result.Advice>(db.load(settings, SLEEP to days(40))).staleSinceMs)
        assertNull(assertIs<DailyTraining.Result.Advice>(db.load(settings, SLEEP to days(0), HRV to days(10))).staleSinceMs)
    }

    @Test
    fun `own activities and own sleep decide`() = withJdbcRoomDb { db ->
        val settings = Settings(db).also { it.put(KEY_BIRTH_DATE, "1985-05-05") }
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        (3..27 step 2).forEach { d -> db.save("easy-$d", d * 24) { it.copy(trainingLoad = 60.0 + d % 3, aerobicTrainingEffect = 2.0) } }
        db.save("long", 20) { it.copy(trainingLoad = 180.0, aerobicTrainingEffect = 2.0) }
        db.observations().upsert((0L..40L).map { back ->
            val day = today.minusDays(back)
            val hours = if (back == 0L) 5.0 else 7.5 + back % 3 * 0.2
            MetricObservation("s$back", Provider.GARMIN_PERSONAL, "me", null, MetricType.SLEEP_DURATION, day.toEpochDay() * 24 * hour, value = hours * 3600, zoneId = zone.id, localDate = day.toString()).toRow()
        })
        val advice = assertIs<DailyTraining.Result.Advice>(db.load(settings))
        assertEquals(Strain.HARD to 3, advice.last.strain to advice.last.shareOfUsual?.roundToInt())
        assertEquals(listOf(RecoveryKind.SLEEP), advice.recovery.filter { it.worse && it.kind == RecoveryKind.SLEEP }.map { it.kind })
    }
}
