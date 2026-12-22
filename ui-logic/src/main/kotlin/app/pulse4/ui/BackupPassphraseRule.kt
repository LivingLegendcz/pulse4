package app.pulse4.ui

/**
 * Heslo nové zálohy se píše dvakrát (zbytek dávky 2). Překlep v jediném skrytém poli by udělal zálohu, kterou nejde
 * otevřít, a zjistilo by se to až při obnově na novém telefonu. Obnova starší zálohy potřebuje jen jedno pole.
 */
object BackupPassphraseRule {
    enum class SaveState { TOO_SHORT, REPEAT_MISSING, MISMATCH, OK }

    fun saveState(pass: CharSequence, repeat: CharSequence, minChars: Int): SaveState = when {
        pass.length < minChars -> SaveState.TOO_SHORT
        repeat.isEmpty() -> SaveState.REPEAT_MISSING
        !pass.contentEquals(repeat) -> SaveState.MISMATCH
        else -> SaveState.OK
    }

    fun canSave(pass: CharSequence, repeat: CharSequence, minChars: Int): Boolean = saveState(pass, repeat, minChars) == SaveState.OK

    /** Chyba u druhého pole až ve chvíli, kdy je co porovnat; během psaní prvního pole nic nesvítí. */
    fun showMismatch(pass: CharSequence, repeat: CharSequence): Boolean = repeat.isNotEmpty() && !pass.contentEquals(repeat)

    fun canRestore(pass: CharSequence): Boolean = pass.isNotEmpty()
}
