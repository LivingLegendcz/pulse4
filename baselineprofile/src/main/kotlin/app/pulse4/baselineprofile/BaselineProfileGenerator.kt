package app.pulse4.baselineprofile

import androidx.benchmark.macro.junit4.BaselineProfileRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Generuje Baseline Profile (a Startup Profile pro rozložení DEX) pro :app.
 *
 * Spuštění: `./gradlew :app:generateBaselineProfile` s připojeným zařízením / emulátorem.
 */
@RunWith(AndroidJUnit4::class)
class BaselineProfileGenerator {

    @get:Rule
    val rule = BaselineProfileRule()

    /**
     * Startup Profile: pouze čistý studený start aplikace, aby R8 `dexLayoutOptimization`
     * vložil do primárního DEX jen startovní cestu (ne všechny hlavní taby).
     */
    @Test
    fun generateStartupProfile() = rule.collect(
        packageName = PACKAGE_NAME,
        includeInStartupProfile = true,
    ) {
        pressHome()
        startActivityAndWait()
    }

    /**
     * Baseline Profile: studený start + průchod prvním spuštěním a všemi hlavními záložkami.
     */
    @Test
    fun generateBaselineProfile() = rule.collect(
        packageName = PACKAGE_NAME,
        includeInStartupProfile = false,
    ) {
        pressHome()
        startActivityAndWait()
        passFirstRunIfShown()
        browseMainTabs()
    }
}
