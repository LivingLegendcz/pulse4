package app.pulse4.android.ui

import androidx.compose.ui.Modifier
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.tr
import app.pulse4.ui.SettingsPage

/**
 * Cesty k věcem, které obrazovce chybí. Text nemá uživatele posílat hledat jinam („Nastavení → …“): vedle něj patří
 * [PlaceButton], který chybějící věc otevře rovnou. Přidání kontaktu a dítěte se otevře nad současnou obrazovkou.
 */
internal class AppPlaces(val openSettings: (SettingsPage) -> Unit, val addContact: () -> Unit, val addChild: () -> Unit)

/** Mimo kořen aplikace (náhled, test) chybí a [PlaceButton] se neukáže. */
internal val LocalAppPlaces = staticCompositionLocalOf<AppPlaces?> { null }

@Composable
internal fun rememberAppPlaces(sl: ServiceLocator, openSettings: (SettingsPage) -> Unit): AppPlaces {
    var pairing by rememberSaveable { mutableStateOf(false) }
    var family by rememberSaveable { mutableStateOf(false) }
    val open by rememberUpdatedState(openSettings)
    if (family) {
        val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(null)
        contacts?.let {
            AddFamilyLinkModalDialog(sl, it, onOpenPairing = { family = false; pairing = true }, onDismiss = { family = false })
        }
    }
    if (pairing) PairingModalDialog(sl = sl, onDismiss = { pairing = false })
    return remember { AppPlaces({ open(it) }, { pairing = true }, { family = true }) }
}

/** Tlačítko vedle věty o tom, co chybí. [leave] zavře okno, ze kterého se odchází. */
@Composable
internal fun PlaceButton(label: String, leave: () -> Unit = {}, go: AppPlaces.() -> Unit) {
    val places = LocalAppPlaces.current ?: return
    OutlinedButton(onClick = { leave(); places.go() }, modifier = Modifier.fillMaxWidth()) { Text(label) }
}

@Composable
internal fun AddChildButton() = PlaceButton(tr("Přidat dítě", "Add a child")) { addChild() }

@Composable
internal fun AddContactButton(leave: () -> Unit = {}) = PlaceButton(tr("Přidat kontakt", "Add a contact"), leave) { addContact() }
