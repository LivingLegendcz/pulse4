package app.pulse4.android

import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.ui.MainActivity
import org.junit.Assert.assertFalse
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Smoke test: proklikat všechny hlavní obrazovky s Room v přísném režimu (Pulse4TestRunner vypne
 * `allowMainThreadQueries`). Každý dotaz do DB na hlavním vlákně shodí aplikaci a test selže
 * se stack trace, který ukáže, kterou obrazovku je potřeba přesunout na Dispatchers.IO.
 */
@RunWith(AndroidJUnit4::class)
class MainScreensSmokeTest {
    @get:Rule
    val rule = createAndroidComposeRule<MainActivity>()

    private val tabs = listOf("Dnes", "Metriky", "Aktivity", "Tréninky", "Kruhy", "Nastavení")

    private fun shows(text: String) =
        rule.onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun passOnboardingIfShown() {
        rule.waitUntil(20_000) { shows("Kruhy") || shows("Dospělý (18+)") }
        if (shows("Dospělý (18+)")) {
            rule.onNodeWithText("Dospělý (18+)").performClick()
            rule.waitUntil(20_000) { shows("Kruhy") || shows("Později") }
        }
        if (shows("Později")) {
            rule.onNodeWithText("Později").performClick()
            rule.waitUntil(10_000) { shows("Přeskočit") }
            rule.onNodeWithText("Přeskočit").performClick()
        }
        rule.waitUntil(20_000) { shows("Kruhy") }
        repeat(2) {
            rule.waitForIdle()
            if (shows("Teď ne")) rule.onNodeWithText("Teď ne").performClick()
        }
    }

    @Test
    fun allMainTabsOpenWithoutMainThreadDatabaseAccess() {
        assertFalse(
            "Pulse4TestRunner musí vypnout allowMainThreadQueries",
            AppDatabase.mainThreadQueriesAllowed,
        )
        passOnboardingIfShown()
        repeat(2) { round ->
            for (tab in tabs) {
                rule.onAllNodes(hasText(tab) and hasClickAction())[0].performClick()
                rule.waitForIdle()
                // Necháme doběhnout načítání obrazovky (LaunchedEffect, collectAsState z DB).
                InstrumentationRegistry.getInstrumentation().waitForIdleSync()
                Thread.sleep(if (round == 0) 1_500 else 300)
            }
        }
    }
}
