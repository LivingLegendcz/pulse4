package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.staticCompositionLocalOf
import app.pulse4.domain.tr

/** Rozepsané a neuložené hodnoty na otevřené stránce Nastavení. Odchod přes [leave] je bez dotazu nezahodí. */
class UnsavedDrafts {
    private val drafts = mutableStateListOf<Any>()
    internal val confirm = ConfirmActionState()
    val any: Boolean get() = drafts.isNotEmpty()

    fun leave(action: () -> Unit) {
        if (!any) return action()
        confirm.ask(
            tr("Zahodit neuložené změny?", "Discard unsaved changes?"),
            tr("Na této stránce máte něco rozepsaného. Když odejdete, neuloží se to.", "You have something unfinished on this page. If you leave, it will not be saved."),
            tr("Zahodit a odejít", "Discard and leave"),
            action,
        )
    }

    /** @return zruší přihlášení rozepsané hodnoty */
    fun add(): () -> Unit = Any().let { key ->
        drafts += key
        return { drafts -= key }
    }
}

internal val LocalUnsavedDrafts = staticCompositionLocalOf { UnsavedDrafts() }

/** Ohlásí, že stránka má něco rozepsaného ([present]); platí, dokud je stránka vidět. */
@Composable
internal fun UnsavedDraft(present: Boolean) {
    val drafts = LocalUnsavedDrafts.current
    DisposableEffect(drafts, present) {
        val remove = if (present) drafts.add() else null
        onDispose { remove?.invoke() }
    }
}
