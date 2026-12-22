package app.pulse4.android.ui

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/** Formulář zálohy: heslo nové zálohy se píše dvakrát, druhé pole přežije otočení (zbytek dávky 2). */
class BackupPassphraseRepeatTest {
    private fun file(rel: String): File = listOf(File(rel), File("app/$rel")).first { it.isFile }

    @Test
    fun saveNeedsTheRepeatedPassphraseAndRestoreDoesNot() {
        val card = file("src/main/kotlin/app/pulse4/android/ui/BackupCard.kt").readText()
        assertTrue("var passRepeat by rememberSaveable { mutableStateOf(\"\") }" in card)
        assertTrue("enabled = app.pulse4.ui.BackupPassphraseRule.canSave(pass, passRepeat, BackupCodec.MIN_PASSPHRASE_CHARS)," in card)
        assertTrue("isError = mismatch," in card)
        // Obnova starší zálohy zůstává jen s jedním polem.
        assertTrue("enabled = pass.isNotEmpty(),\n            onClick = onRestore," in card)
        for (values in listOf("values", "values-en")) {
            val strings = file("src/main/res/$values/strings_ui2.xml").readText()
            assertTrue("""name="ui2_backup_passphrase_repeat_label">""" in strings && """name="ui2_backup_passphrase_mismatch">""" in strings, values)
        }
    }
}
