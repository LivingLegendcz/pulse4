package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * H2-11 po revizi: datum vypršení klíče Garmin zadává uživatel. Musí jít i smazat (jinak chybné datum drží
 * varování do příštího uložení klíče), patří ke klíči, u kterého bylo zadáno, a trasa na skrytou záložku
 * Nastavení nesmí spolknout systémové „zpět“.
 */
class GarminKeyExpiryUiTest {
    private fun file(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.isFile }

    private fun source(name: String): String = file("src/main/kotlin/app/pulse4/android/ui/$name").readText()

    @Test
    fun aWronglyEnteredExpiryDateCanBeRemoved() {
        val picker = source("SettingsHubScreen.kt").substringAfter("val pickKeyExpiry: () -> Unit = {").substringBefore("val savedGarminKey")
        assertTrue("showGarminKeyExpiryPicker(" in picker)
        assertTrue("canClear = keyExpires != null" in picker, "the removal is offered only when a date is stored")
        val cleared = picker.substringAfter("onCleared = {", "")
        assertTrue("sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)" in cleared, "removing the date must delete the stored value")
        assertTrue("tick++" in cleared, "the card must reload after the date is removed")

        val dialog = source("GarminKeyExpiryPicker.kt")
        assertTrue(Regex("""if \(canClear\) \{\s+dialog\.setButton\(DialogInterface\.BUTTON_NEUTRAL, context\.getString\(R\.string\.ui2_garmin_key_expiry_clear\)\)""").containsMatchIn(dialog))
        for (dir in listOf("values", "values-en")) {
            assertTrue("""<string name="ui2_garmin_key_expiry_clear">""" in file("src/main/res/$dir/strings_ui2.xml").readText(), "$dir lacks the button text")
        }
    }

    @Test
    fun theDateIsDroppedWithTheKeyItWasEnteredFor() {
        val lines = source("SettingsHubScreen.kt").lines()
        val keyWrites = lines.withIndex().filter { (_, text) ->
            "sl.secrets.putString(SecretStore.GARMIN_API_KEY," in text || "sl.secrets.delete(SecretStore.GARMIN_API_KEY)" in text
        }
        assertEquals(4, keyWrites.size, "a new place stores or removes the Garmin key; check that it drops the expiry date too")
        for ((i, text) in keyWrites) {
            val next = lines.subList(i + 1, i + 3).joinToString("\n")
            assertTrue("sl.secrets.delete(SecretStore.GARMIN_API_KEY_EXPIRES)" in next, "line ${i + 1} keeps the date of the previous key: ${text.trim()}")
        }
    }

    @Test
    fun backOnSettingsOpenedOnAHiddenTabLeavesTheScreen() {
        val hub = source("SettingsHubScreen.kt")
        assertTrue("val activeTab = app.pulse4.ui.SettingsTabs.shown(selectedTab, showExperimental)" in hub)
        assertTrue("val homeTab = app.pulse4.ui.SettingsTabs.shown(initialTab, showExperimental)" in hub)
        assertTrue(
            "BackHandler(enabled = activeTab != homeTab) { selectedTab = homeTab }" in hub,
            "back must compare with the tab that is really shown, or `settings/6` without experimental tools swallows it for good",
        )
    }
}
