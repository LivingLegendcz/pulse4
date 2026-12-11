package app.pulse4.android.ui

import app.pulse4.training.SubmitResult
import kotlin.test.Test
import kotlin.test.assertEquals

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
}
