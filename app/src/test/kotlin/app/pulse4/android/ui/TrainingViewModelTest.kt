package app.pulse4.android.ui

import app.pulse4.android.data.TemplateRow
import app.pulse4.domain.Sport
import app.pulse4.sync.Wire
import app.pulse4.training.DurationSpec
import app.pulse4.training.StepType
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class TrainingViewModelTest {
    @Test
    fun submitMessagesMatchPreviousUiTexts() {
        assertEquals("Nelze přidat: mimo plán", TrainingViewModel.submitMessage(SubmitResult.Rejected("mimo plán")))
        assertEquals("Návrh čeká na schválení", TrainingViewModel.submitMessage(SubmitResult.Pending("p1")))
    }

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
}
