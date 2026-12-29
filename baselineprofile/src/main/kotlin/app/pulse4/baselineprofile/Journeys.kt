package app.pulse4.baselineprofile

import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.StaleObjectException
import androidx.test.uiautomator.Until
import app.pulse4.domain.tr

internal const val PACKAGE_NAME = "app.pulse4"

private const val UI_TIMEOUT_MS = 5_000L

/** Spodní lišta – popisky musí odpovídat `Dest` v MainActivity.Root. */
private val BOTTOM_TABS get() = listOf(tr("Dnes", "Today"), tr("Metriky", "Metrics"), tr("Aktivity", "Activities"), tr("Tréninky", "Workouts"), tr("Kruhy", "Circles"), tr("Nastavení", "Settings"))

/**
 * Na čisté instalaci se nejdřív ukáže věková brána; pro průchod profilem zvolíme dospělého,
 * aby se dalo dojít na hlavní obrazovky. Pokud brána už není, nic se neděje.
 */
internal fun MacrobenchmarkScope.passFirstRunIfShown() {
    device.wait(Until.findObject(By.text("Dospělý (18+)")), UI_TIMEOUT_MS)?.let {
        it.click()
        device.waitForIdle()
    }
    // Uvítání s výběrem zdroje dat a vysvětlení oprávnění (oznámení, místní síť).
    for (label in listOf("Později", "Přeskočit", "Teď ne", "Teď ne")) {
        device.wait(Until.findObject(By.text(label)), UI_TIMEOUT_MS / 2)?.let {
            it.click()
            device.waitForIdle()
        }
    }
}

/** Projde hlavní taby a na každém jednou odroluje dolů a nahoru (nejčastější cesta uživatele). */
internal fun MacrobenchmarkScope.browseMainTabs() {
    for (label in BOTTOM_TABS) {
        val tab = device.wait(Until.findObject(By.desc(label)), UI_TIMEOUT_MS)
            ?: device.findObject(By.text(label))
            ?: continue
        tab.click()
        device.waitForIdle()
        scrollContent()
    }
    device.findObject(By.desc(tr("Dnes", "Today")))?.click()
    device.waitForIdle()
}

private fun MacrobenchmarkScope.scrollContent() {
    // Compose při načítání dat obrazovku překresluje a dřív nalezený uzel zastará (StaleObjectException
    // v CI). Proto se scrollovatelný prvek hledá před každým gestem znovu a zastaralý uzel gesto jen přeskočí.
    repeat(2) { flingOnce(Direction.DOWN) }
    flingOnce(Direction.UP)
}

private fun MacrobenchmarkScope.flingOnce(direction: Direction) {
    device.waitForIdle()
    val scrollable = device.wait(Until.findObject(By.scrollable(true)), UI_TIMEOUT_MS / 2) ?: return
    try {
        // Okraj, aby gesto nezačalo v systémové navigaci.
        scrollable.setGestureMargin(device.displayWidth / 5)
        scrollable.fling(direction)
    } catch (ignored: StaleObjectException) {
        return
    }
    device.waitForIdle()
}
