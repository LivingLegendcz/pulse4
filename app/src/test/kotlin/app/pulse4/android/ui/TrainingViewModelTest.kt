package app.pulse4.android.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.unit.Velocity
import app.pulse4.android.data.TemplateRow
import app.pulse4.domain.Sport
import app.pulse4.sync.Wire
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.WorkoutPreset
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class TrainingViewModelTest {
    @Test
    fun noRecordsGiveEmptyMap() {
        assertEquals(emptyMap(), TrainingViewModel.latestRecordPerWorkout(emptyList()))
    }

    @Test
    fun `saved template loads back into the editor and a damaged row is skipped`() {
        val w = Workout("t1", "Tempo", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(900))), "me")
        val row = TemplateRow("t1", "Tempo", Wire.json.encodeToString(Workout.serializer(), w))
        assertEquals(w, TrainingViewModel.templateWorkout(row))
        assertNull(TrainingViewModel.templateWorkout(row.copy(json = "{broken")))
    }

    @Test
    fun `template row keeps the workout but no owner identity and names an untitled workout`() {
        val w = Workout("draft", " ", Sport.CYCLING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "owner-hash")
        val row = TrainingViewModel.templateRow(w, "tpl-1", "Untitled")
        assertEquals("tpl-1", row.id)
        assertEquals("Untitled", row.name)
        assertEquals(w.copy(id = "tpl-1", name = "Untitled", ownerId = ""), TrainingViewModel.templateWorkout(row))
        assertFalse(row.json.contains("owner-hash"))
    }

    @Test
    fun `an opened workout takes new thresholds until it is edited and knows about the edit`() {
        val known = AthleteThresholds(AthleteThresholds.Value(330, 8))
        val preset = WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE)
        val opened = OpenedWorkout(preset, preset, "2027-01-02")
        val retargeted = opened.retarget(AthleteThresholds.NONE, known)
        assertEquals(WorkoutPreset.THRESHOLD_RUN.build(known).workout.nodes, retargeted.workout.nodes)
        assertFalse(retargeted.edited, "nové cíle nejsou úprava, na zahození se nikdo neptá")
        val renamed = opened.copy(workout = preset.rename("Můj").workout)
        assertEquals(renamed, renamed.retarget(AthleteThresholds.NONE, known))
        assertEquals(true, renamed.edited)
    }

    @Test
    fun `the watch takes the nearest days directly and later ones only through the account`() {
        val today = LocalDate.parse("2027-01-01")
        fun days(link: WatchLink) = listOf(-1L, 0, 6, 7).map { link.reaches(today.plusDays(it), today) }
        assertEquals(listOf(false, true, true, false), days(WatchLink(account = false, direct = true)))
        assertEquals(listOf(false, true, true, true), days(WatchLink(account = true, direct = false)))
        assertEquals(List(4) { false }, days(WatchLink(account = false, direct = false)))
        assertEquals(listOf(false, true, true, true), days(WatchLink(account = false, direct = false, coros = true)))
        assertFalse(WatchLink(account = false, direct = false, coros = true).reaches(today.plusDays(91), today))
    }

    /** Zbylá setrvačnost seznamu panel nerozkmitá, tah prstem dolů ho dál zavře. */
    @Test
    fun `the sheet gets leftover speed only when a finger pulls it down`() = runBlocking {
        val guard = SheetFlingGuard()
        suspend fun left(speed: Float) = Velocity(0f, speed) - guard.onPostFling(Velocity.Zero, Velocity(0f, speed))
        assertEquals(listOf(Velocity.Zero, Velocity.Zero), listOf(left(-9000f), left(9000f)))
        guard.onPostScroll(Offset.Zero, Offset(0f, 30f), NestedScrollSource.UserInput)
        assertEquals(listOf(Velocity(0f, 9000f), Velocity.Zero), listOf(left(9000f), left(9000f)))
    }
}
