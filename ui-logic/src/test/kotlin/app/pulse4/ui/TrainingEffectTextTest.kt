package app.pulse4.ui

import app.pulse4.domain.AppLanguage
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class TrainingEffectTextTest {
    @Test
    fun `codes from Garmin become sentences in both languages`() {
        assertEquals("Zlepšuje základní vytrvalost.", TrainingEffectText.message("IMPROVING_AEROBIC_BASE_8"))
        assertEquals("Výrazně zlepšuje VO2 Max.", TrainingEffectText.message("HIGHLY_IMPROVING_VO2_MAX_16"))
        assertEquals("Udržuje výbušnou sílu.", TrainingEffectText.message("MAINTAINING_FAST_FORCE_PRODUCTION_6"))
        assertEquals("Velmi vysoká zátěž, dopřejte si dost odpočinku.", TrainingEffectText.message("OVERREACHING_TEMPO_24"))
        AppLanguage.english = true
        try {
            assertEquals("Improves base endurance.", TrainingEffectText.message("IMPROVING_AEROBIC_BASE_8"))
        } finally {
            AppLanguage.english = false
        }
    }

    @Test
    fun `codes without a sentence leave the text to the score`() {
        listOf(null, "", "NO_ANAEROBIC_BENEFIT_0", "MINOR_AEROBIC_BENEFIT_6", "RECOVERY_5", "IMPROVING_SOMETHING_NEW_99").forEach {
            assertNull(TrainingEffectText.message(it), it)
        }
    }

    @Test
    fun `intensity note appears only when high intensity was doubled`() {
        assertNull(TrainingEffectText.intensityNote(30, 0))
        assertEquals(
            "Intenzivní minuty nejsou délka aktivity. Vysoká intenzita se počítá 2×: 3 min střední + 2 × 41 min vysoké.",
            TrainingEffectText.intensityNote(3, 41),
        )
    }
}
