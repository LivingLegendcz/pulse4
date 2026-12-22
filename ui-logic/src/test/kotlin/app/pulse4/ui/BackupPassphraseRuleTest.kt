package app.pulse4.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Heslo nové zálohy dvakrát; obnova jen s jedním polem (zbytek dávky 2). */
class BackupPassphraseRuleTest {
    private val min = 12

    @Test
    fun `a new backup needs the passphrase typed twice the same`() {
        assertEquals(BackupPassphraseRule.SaveState.TOO_SHORT, BackupPassphraseRule.saveState("short", "short", min))
        assertEquals(BackupPassphraseRule.SaveState.REPEAT_MISSING, BackupPassphraseRule.saveState("correct horse battery", "", min))
        assertEquals(BackupPassphraseRule.SaveState.MISMATCH, BackupPassphraseRule.saveState("correct horse battery", "correct horse batery", min))
        assertEquals(BackupPassphraseRule.SaveState.OK, BackupPassphraseRule.saveState("correct horse battery", "correct horse battery", min))
        assertFalse(BackupPassphraseRule.canSave("correct horse battery", "Correct horse battery", min))
        assertTrue(BackupPassphraseRule.canSave("correct horse battery", "correct horse battery", min))
    }

    @Test
    fun `the mismatch shows only once there is something to compare and restore needs one field`() {
        assertFalse(BackupPassphraseRule.showMismatch("correct horse battery", ""))
        assertTrue(BackupPassphraseRule.showMismatch("correct horse battery", "correct"))
        assertFalse(BackupPassphraseRule.showMismatch("correct horse battery", "correct horse battery"))
        assertTrue(BackupPassphraseRule.canRestore("old8char"), "older backups may have a shorter passphrase")
        assertFalse(BackupPassphraseRule.canRestore(""))
    }
}
