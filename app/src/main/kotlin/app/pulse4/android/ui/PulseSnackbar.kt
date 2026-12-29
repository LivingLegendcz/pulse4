package app.pulse4.android.ui

import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.runtime.staticCompositionLocalOf
import app.pulse4.domain.tr

/**
 * Jeden společný SnackbarHostState z kořenového Scaffoldu (bod 38 analýzy): výsledky akcí
 * a chyby se ukazují dole na obrazovce, ne v kartě nahoře dlouhé stránky mimo dohled.
 * Mimo kořen (náhledy, testy) je null a volání se tiše přeskočí.
 */
val LocalPulseSnackbar = staticCompositionLocalOf<SnackbarHostState?> { null }

private const val SHORT_TOAST_CHARS = 60

/** Zpráva bez akce; delší věty (co má člověk udělat) zůstanou deset sekund, za čtyři se přečíst nestihnou. */
suspend fun SnackbarHostState?.toast(message: String) {
    this?.showSnackbar(message, withDismissAction = true, duration = if (message.length > SHORT_TOAST_CHARS) SnackbarDuration.Long else SnackbarDuration.Short)
}

/** Zpráva s tlačítkem „Vrátit“; vrací true, když uživatel akci vrátil. */
suspend fun SnackbarHostState?.offerUndo(message: String, actionLabel: String = tr("Vrátit", "Undo")): Boolean =
    this?.showSnackbar(message, actionLabel = actionLabel, duration = SnackbarDuration.Long) ==
        SnackbarResult.ActionPerformed

/**
 * Zobrazí text výsledku akce ve společném Snackbaru a po zobrazení ho vynuluje.
 * Vrací false, když Snackbar není k dispozici (náhled, test) – volající pak ukáže kartu jako dřív.
 */
@androidx.compose.runtime.Composable
fun SnackbarNotice(text: String?, onShown: () -> Unit): Boolean {
    val host = LocalPulseSnackbar.current ?: return false
    androidx.compose.runtime.LaunchedEffect(text) {
        if (text != null) {
            host.toast(text)
            onShown()
        }
    }
    return true
}
