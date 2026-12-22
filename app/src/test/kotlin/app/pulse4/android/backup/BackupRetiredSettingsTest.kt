package app.pulse4.android.backup

import app.pulse4.android.backup.BackupFixtures.MANIFEST_V2
import app.pulse4.android.backup.BackupFixtures.archive
import app.pulse4.android.backup.BackupFixtures.restoreBlob
import app.pulse4.android.backup.BackupFixtures.service
import app.pulse4.android.di.BackupContent
import app.pulse4.android.di.SettingLine
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Wire
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * H2-11: nastavení bez zápisu a bez UI (`childWeightAutoForward`, `childWeightMinKg`, `childWeightMaxKg`,
 * `weightPref`) byla smazána. Záloha ze starší verze, která je nese, se musí obnovit dál a bez hlášky o položkách,
 * „které tato verze aplikace neumí přečíst“.
 */
class BackupRetiredSettingsTest {
    private fun line(key: String, value: String) = Wire.json.encodeToString(SettingLine.serializer(), SettingLine(key, value))

    private fun backupWith(vararg settings: Pair<String, String>) = archive(
        BackupContent.MANIFEST to MANIFEST_V2,
        BackupContent.PREFERENCES to settings.joinToString("\n") { (key, value) -> line(key, value) },
    )

    @Test
    fun `backup of an older version with the removed settings restores without a warning`(): Unit = withJdbcRoomDb { db ->
        val blob = backupWith(
            "displayName" to "Jana",
            "weightPref" to "WITHINGS_API,MANUAL,GARMIN_PERSONAL",
            "childWeightAutoForward" to "true",
            "childWeightMinKg" to "12.0",
            "childWeightMaxKg" to "45.0",
            "unitSystem" to "IMPERIAL",
        )

        val summary = service(db).restoreBlob(blob)

        assertEquals(2, summary.preferences, "the settings around the removed ones are restored")
        assertEquals("Jana", db.settings().get("displayName"))
        assertEquals("IMPERIAL", db.settings().get("unitSystem"))
        assertEquals(0, summary.skipped, "a removed setting is not something a newer app could read")
        for (key in BackupContent.retiredPreferenceKeys) assertNull(db.settings().get(key), "$key came back from the backup")
    }

    @Test
    fun `a setting this build has never known is still counted as skipped`(): Unit = withJdbcRoomDb { db ->
        val summary = service(db).restoreBlob(backupWith("somethingFromANewerBuild" to "1", "ageGroup" to "ADULT"))
        assertEquals(2, summary.skipped)
        assertEquals(0, summary.preferences)
        assertNull(db.settings().get("ageGroup"), "the allow-list still decides what a backup may set")
    }

    @Test
    fun `removed settings are neither exported nor read anywhere in the app`() {
        assertEquals(setOf("weightPref", "childWeightAutoForward", "childWeightMinKg", "childWeightMaxKg"), BackupContent.retiredPreferenceKeys)
        assertTrue(BackupContent.preferenceKeys.none { it in BackupContent.retiredPreferenceKeys }, "a removed setting is still exported")

        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val names = BackupContent.retiredPreferenceKeys + "weightPreference"
        val mentions = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            file.readLines().mapIndexedNotNull { i, text ->
                val hit = names.firstOrNull { Regex("""\b$it\b""").containsMatchIn(text) } ?: return@mapIndexedNotNull null
                if (file.name == "BackupContent.kt" && "retiredPreferenceKeys" in text) null else "${file.name}:${i + 1} ($hit)"
            }
        }.toList()
        // Komentář ve WeightServices smí dřívější pásmo zmínit slovy, ne jménem nastavení.
        assertEquals(emptyList(), mentions, "the removed settings are still mentioned in the app")
    }
}
