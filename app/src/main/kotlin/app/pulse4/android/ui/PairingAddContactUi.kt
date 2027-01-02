package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.PairingOutcome
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.qr.QrScanButton
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingResult
import app.pulse4.sync.RelayAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Karta „Přidat kontakt“ dialogu párování: čtečka QR kódu, vložení textu, kontrola kódu a uložení kontaktu po
 * porovnání otisku.
 *
 * @param onMessage zpráva pod dialogem (proč kód nejde použít, proč se kontakt neuložil); `null` ji smaže
 * @param onSaved kontakt je uložený pod tímto jménem, s propojovacím serverem ze svého kódu (H2-01: následuje otázka na
 *   server a krok 2, ať druhá strana naskenuje náš kód)
 */
@Composable
internal fun AddContactSection(sl: ServiceLocator, entry: PairingEntry, onMessage: (String?) -> Unit, onSaved: (saved: PairingOutcome.Saved, relay: RelayAddress?) -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // Brání dvojímu uložení; běžící uložení otočení obrazovky nepřežije (kontakt se pak uloží znovu, pozdrav jde jeden).
    var saving by remember { mutableStateOf(false) }
    val check = { text: String -> onMessage(entry.check(text)?.let { resources.getString(pairingErrorText(it)) }) }

    QrScanButton(
        // Párovací kód Pulse4 (i ve formátu, který tato verze nezná); jiný QR čtečku nezavře.
        accepts = { Pairing.parse(it) is PairingResult.Ok || it.startsWith(Pairing.PREFIX) || "\"pub\"" in it },
        rejectedHint = stringResource(R.string.pairing_scan_wrong_contact_code),
        onScanned = { scanned ->
            entry.paste = scanned
            check(scanned)
        },
    )
    OutlinedTextField(
        value = entry.paste,
        onValueChange = entry::edit,
        label = { Text(stringResource(R.string.ui_nebo_vlozte_text_kodu_kontaktu)) },
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
    )
    OutlinedButton(onClick = { check(entry.paste) }, enabled = entry.paste.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
        Icon(Icons.Outlined.Search, contentDescription = null, modifier = Modifier.size(16.dp))
        Spacer(Modifier.width(6.dp))
        Text(stringResource(R.string.ui_overit_vlozeny_kod), fontWeight = FontWeight.Bold)
    }

    val pending = remember(entry.code) { entry.pending } ?: return
    PendingContactCard(
        contact = pending,
        verified = entry.verified,
        onVerifiedChange = { entry.verified = it },
        saving = saving,
        onSave = {
            saving = true
            scope.launch {
                // H2-01: uložení pošle druhé straně pozdrav s naším klíčem a zruší čekání fronty na ni.
                val payload = pending.payload
                val outcome = withContext(Dispatchers.IO) {
                    runCatchingCancellable { sl.contactPairing.saveContact(payload.pub, null, payload.name, payload.t, mailbox = payload.mailbox) }.getOrNull()
                }
                saving = false
                if (outcome is PairingOutcome.Saved) {
                    entry.clear()
                    onSaved(outcome, payload.relay?.let(RelayAddress::parse))
                } else {
                    onMessage(pairingFailureText(outcome)?.let { resources.getString(it) })
                }
            }
        },
    )
}

/**
 * Proč se kontakt neuložil; `null` = není co hlásit. Výjimka z transportu nebo databáze ([outcome] `null`) nesmí
 * shodit aplikaci: uživatel uvidí, že se uložení nepovedlo, a může to zkusit znovu.
 */
internal fun pairingFailureText(outcome: PairingOutcome?): Int? = when (outcome) {
    null -> R.string.pairing_save_failed
    PairingOutcome.AddressMismatch -> R.string.pairing_address_mismatch
    PairingOutcome.OwnCode -> R.string.pairing_own_code
    PairingOutcome.NoLongerPending, is PairingOutcome.Saved -> null
}

/** Kontakt z ověřeného kódu: jméno, otisk klíče k porovnání a uložení až po potvrzení, že otisk souhlasí. */
@Composable
private fun PendingContactCard(
    contact: PairingResult.Ok,
    verified: Boolean,
    onVerifiedChange: (Boolean) -> Unit,
    saving: Boolean,
    onSave: () -> Unit,
) {
    Card(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, PairingTeal.copy(alpha = PENDING_BORDER_ALPHA)),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.People).padding(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Person, contentDescription = null, tint = PairingTeal, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                // Jméno si píše protistrana sama: jeden řádek, aby se nevydávalo za další údaje karty.
                Text(
                    contact.payload.name,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                stringResource(R.string.pairing_request_fingerprint, contact.fingerprint),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                color = PairingMuted,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(verified, onVerifiedChange)
                Text(stringResource(R.string.ui_otisk_souhlasi_s_protistranou), style = MaterialTheme.typography.labelSmall)
            }
            Button(enabled = verified && !saving, onClick = onSave, modifier = Modifier.fillMaxWidth()) {
                Icon(Icons.Outlined.Check, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(stringResource(R.string.ui_ulozit_kontakt), fontWeight = FontWeight.Bold)
            }
            ButtonNote(stringResource(R.string.note_pair_only))
        }
    }
}

/** Množina adres (zaškrtnuté otisky, vybraní členové rozepsaného kruhu) v uloženém stavu obrazovky. */
internal val AddressSetSaver: Saver<Set<String>, Any> = listSaver(save = { it.toList() }, restore = { it.toSet() })

internal val PairingTeal = Color(0xFF2DD4BF)
internal val PairingMuted = Color(0xFF94A3B8)
internal val PairingCardBackground = Color(0xFF0E1624)
private const val PENDING_BORDER_ALPHA = 0.4f
