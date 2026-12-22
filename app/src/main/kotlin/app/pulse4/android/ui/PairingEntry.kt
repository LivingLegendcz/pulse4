package app.pulse4.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingError
import app.pulse4.sync.PairingResult

/**
 * Rozpracované přidání kontaktu v dialogu párování: vložený nebo naskenovaný text, kód čekající na porovnání otisku
 * a zaškrtnutí „otisk souhlasí“. Stav přežije otočení obrazovky i přepnutí karty dialogu ([Saver]); ukládá se text
 * kódu, ne rozebraný kontakt, takže se po obnovení ověří znovu stejnými pravidly.
 */
@Stable
internal class PairingEntry(paste: String = "", code: String? = null, verified: Boolean = false) {
    /** Text v poli pro vložení kódu. */
    var paste by mutableStateOf(paste)

    /** Text kódu, který prošel kontrolou a čeká na porovnání otisku; `null`, dokud žádný není. */
    var code by mutableStateOf(code)
        private set

    /** Uživatel potvrdil, že otisk souhlasí s protistranou. */
    var verified by mutableStateOf(verified)

    /** Kontakt z [code]. */
    val pending: PairingResult.Ok? get() = code?.let { Pairing.parse(it) as? PairingResult.Ok }

    /**
     * Zkontroluje [text] (vložený nebo naskenovaný). Platný kód začne čekat na porovnání otisku (potvrzení otisku
     * z dřívějšího kódu se ruší); neplatný vrátí důvod a dřív ověřený kód nechá být.
     */
    fun check(text: String): PairingError? = when (val result = Pairing.parse(text)) {
        is PairingResult.Invalid -> result.error
        is PairingResult.Ok -> {
            code = text
            verified = false
            null
        }
    }

    /** Uživatel text přepsal: dřív ověřený kód (a potvrzení jeho otisku) už mu neodpovídá. */
    fun edit(text: String) {
        paste = text
        code = null
        verified = false
    }

    /** Kontakt je uložený: další přidání začíná od prázdného pole. */
    fun clear() {
        paste = ""
        code = null
        verified = false
    }

    companion object {
        val Saver: Saver<PairingEntry, Any> = listSaver(
            save = { listOf(it.paste, it.code, it.verified) },
            restore = { PairingEntry(it[0] as String, it[1] as String?, it[2] as Boolean) },
        )
    }
}
