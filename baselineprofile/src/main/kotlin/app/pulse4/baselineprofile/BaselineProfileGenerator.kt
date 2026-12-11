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

    @Test
    fun generate() = rule.collect(
        packageName = PACKAGE_NAME,
        includeInStartupProfile = true,
    ) {
        pressHome()
        startActivityAndWait()
        passFirstRunIfShown()
        browseMainTabs()
    }
}
