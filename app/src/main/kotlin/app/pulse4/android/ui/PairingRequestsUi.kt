package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.PairingOutcome
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Kinds
import app.pulse4.sync.PairingError
import app.pulse4.sync.PairingRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Teal = PairingTeal
private val Amber = Color(0xFFF59E0B)
private val Muted = PairingMuted
private val Soft = Color(0xFFCBD5E1)
private val Rose = Color(0xFFF43F5E)
private val TraceCardBackground = Color(0xFF14110A)
private val StepTwoCardBackground = Color(0xFF0B1F1E)

/**
 * H2-01: žádosti o spárování (ověřený pozdrav s klíčem a otiskem) a stopy nespárovaných telefonů, které se pokusily
 * něco poslat. Žádost se přijme jen ručně po porovnání otisku; stopa jen radí, koho naskenovat. Bez žádostí nic nekreslí.
 *
 * @param onPaired žádost je přijatá a kontakt uložený pod tímto jménem
 */
@Composable
internal fun PairingRequestsSection(sl: ServiceLocator, modifier: Modifier = Modifier, onPaired: (String) -> Unit = {}) {
    val state by sl.contactPairing.requests.collectAsStateWithLifecycle()
    // Výsledek poslední akce je jen pro tuto chvíli: po návratu na obrazovku (stav záložek se ukládá) už nemá viset.
    var notice by remember { mutableStateOf<String?>(null) }
    if (state.requests.isEmpty() && notice == null) return
    val scope = rememberCoroutineScope()
    val res = LocalContext.current.resources
    var busy by remember { mutableStateOf<String?>(null) }
    // Zaškrtnuté „otisk souhlasí“ přežije otočení obrazovky; patří k adrese žádosti, a tím k jejímu klíči.
    var confirmed by rememberSaveable(stateSaver = AddressSetSaver) { mutableStateOf(setOf<String>()) }

    fun act(address: String, action: () -> String) {
        if (busy != null) return
        busy = address
        scope.launch {
            // Výjimka z databáze nebo transportu nesmí shodit aplikaci ani nechat tlačítka vypnutá.
            val done = withContext(Dispatchers.IO) { runCatchingCancellable(action) }
            notice = done.getOrElse { e ->
                PLog.w("PairingRequests", e) { "A pairing request action failed" }
                res.getString(R.string.pairing_request_action_failed)
            }
            confirmed = confirmed - address
            busy = null
        }
    }

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        state.pending.forEach { request ->
            PairingRequestCard(
                request = request,
                confirmed = request.address in confirmed,
                busy = busy != null,
                onConfirmedChange = { ok -> confirmed = if (ok) confirmed + request.address else confirmed - request.address },
                onAccept = {
                    act(request.address) {
                        when (val outcome = sl.contactPairing.accept(request.address)) {
                            is PairingOutcome.Saved -> {
                                scope.launch { onPaired(outcome.name) }
                                res.getString(R.string.pairing_request_accepted, outcome.name)
                            }
                            PairingOutcome.AddressMismatch -> res.getString(R.string.pairing_address_mismatch)
                            PairingOutcome.OwnCode -> res.getString(R.string.pairing_own_code)
                            PairingOutcome.NoLongerPending -> res.getString(R.string.pairing_request_gone)
                        }
                    }
                },
                onDecline = {
                    act(request.address) {
                        sl.contactPairing.decline(request.address)
                        res.getString(if (request.invited) R.string.pairing_request_declined_code_changed else R.string.pairing_request_declined)
                    }
                },
            )
        }
        state.traces.forEach { trace ->
            UnknownSenderCard(
                trace,
                onDismiss = {
                    act(trace.address) {
                        sl.contactPairing.dismiss(trace.address)
                        res.getString(R.string.pairing_trace_dismissed)
                    }
                },
            )
        }
        notice?.takeIf { it.isNotEmpty() }?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = Teal)
        }
    }
}

@Composable
private fun PairingRequestCard(
    request: PairingRequest,
    confirmed: Boolean,
    busy: Boolean,
    onConfirmedChange: (Boolean) -> Unit,
    onAccept: () -> Unit,
    onDecline: () -> Unit,
) {
    val name = request.name.orEmpty()
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Teal.copy(alpha = 0.55f)),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.People).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.PersonAdd, contentDescription = null, tint = Teal, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.pairing_request_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
            }
            Spacer(Modifier.padding(top = 4.dp))
            Text(stringResource(R.string.pairing_request_body, name), style = MaterialTheme.typography.bodySmall, color = Soft)
            Text(
                stringResource(R.string.pairing_request_fingerprint, request.fingerprint.orEmpty()),
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                fontWeight = FontWeight.ExtraBold,
                color = Teal,
                modifier = Modifier.padding(top = 6.dp),
            )
            Text(stringResource(R.string.pairing_request_compare), style = MaterialTheme.typography.labelSmall, color = Muted)
            if (!request.invited) {
                // Pozdrav bez pozvánky z vlastního kódu může poslat kdokoli, kdo zná adresu telefonu ze sítě.
                Text(
                    stringResource(R.string.pairing_request_uninvited),
                    style = MaterialTheme.typography.labelSmall,
                    color = Amber,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            if (request.kinds.isNotEmpty()) {
                Text(
                    stringResource(R.string.pairing_request_waiting, kindLabels(request.kinds)),
                    style = MaterialTheme.typography.labelSmall,
                    color = Soft,
                    modifier = Modifier.padding(top = 4.dp),
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Checkbox(confirmed, onConfirmedChange, enabled = !busy)
                Text(stringResource(R.string.ui_otisk_souhlasi_s_protistranou), style = MaterialTheme.typography.labelSmall)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAccept, enabled = confirmed && !busy) {
                    Text(stringResource(R.string.pairing_request_accept), fontWeight = FontWeight.Bold)
                }
                OutlinedButton(onClick = onDecline, enabled = !busy) {
                    Text(stringResource(R.string.pairing_request_decline), color = Rose)
                }
            }
            ButtonNote(stringResource(R.string.note_pair_request))
        }
    }
}

@Composable
private fun UnknownSenderCard(trace: PairingRequest, onDismiss: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Amber.copy(alpha = 0.45f)),
        colors = CardDefaults.cardColors(containerColor = TraceCardBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.Privacy).padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.WarningAmber, contentDescription = null, tint = Amber, modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(8.dp))
                Text(
                    stringResource(R.string.pairing_trace_title),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                )
            }
            Text(
                shortAddress(trace.address),
                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                color = Amber,
                modifier = Modifier.padding(top = 4.dp),
            )
            val sent = if (trace.kinds.isEmpty()) stringResource(R.string.pairing_kind_other) else kindLabels(trace.kinds)
            Text(stringResource(R.string.pairing_trace_body, sent), style = MaterialTheme.typography.bodySmall, color = Soft)
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.pairing_trace_dismiss), color = Muted) }
        }
    }
}

@Composable
private fun kindLabels(kinds: List<String>): String =
    kinds.map { pairingKindLabel(it) }.distinct().map { stringResource(it) }.joinToString(", ")

/** Text k důvodu, proč párovací kód nejde použít. */
internal fun pairingErrorText(error: PairingError): Int = when (error) {
    PairingError.TOO_LONG -> R.string.pairing_code_too_long
    PairingError.UNREADABLE -> R.string.pairing_code_unreadable
    PairingError.UNSUPPORTED_VERSION -> R.string.pairing_code_unsupported_version
    PairingError.INCOMPLETE -> R.string.pairing_code_incomplete
    PairingError.OLD_VERSION -> R.string.pairing_code_old_version
    PairingError.BAD_NAME -> R.string.pairing_code_bad_name
}

/** Popisek druhu zprávy, která čeká na spárování (jen druhy, které zná [app.pulse4.sync.ContactHello]). */
internal fun pairingKindLabel(kind: String?): Int = when (kind) {
    Kinds.FAMILY_LINK_REQUEST -> R.string.pairing_kind_family_link
    Kinds.GUARDIAN_CONSENT_REQUEST -> R.string.pairing_kind_guardian_consent
    Kinds.MEMBERSHIP_UPDATE -> R.string.pairing_kind_circle
    Kinds.PROJECTION_UPSERT -> R.string.pairing_kind_shared_data
    Kinds.PLAN_PROPOSAL, Kinds.PLAN_REVISION -> R.string.pairing_kind_plan
    Kinds.SNAPSHOT_REQUEST -> R.string.pairing_kind_snapshot
    Kinds.ADMIN_HANDOVER_REQUEST -> R.string.pairing_kind_admin_handover
    Kinds.CONTACT_HELLO -> R.string.pairing_kind_hello
    else -> R.string.pairing_kind_other
}

/** Začátek adresy po čtveřicích; celá adresa uživateli nic neřekne a otisk klíče u stopy není. */
private fun shortAddress(address: String): String =
    address.take(SHORT_ADDRESS_CHARS).chunked(ADDRESS_GROUP_CHARS).joinToString(" ") + " …"

private const val SHORT_ADDRESS_CHARS = 16
private const val ADDRESS_GROUP_CHARS = 4

/**
 * Krok 2 párování (H2-01): kontakt je uložený, teď musí druhá strana naskenovat náš kód nebo potvrdit žádost. Jen na
 * místní Wi-Fi žádost nedojde (hledání na Wi-Fi odpovídá jen vlastním kontaktům), tam zbývá naskenovat kód.
 */
@Composable
internal fun PairingStepTwoNotice(sl: ServiceLocator, name: String) {
    val localOnly = remember(sl) { sl.settings.networkMode == NetworkMode.LOCAL_ONLY }
    Card(
        Modifier.fillMaxWidth().padding(bottom = 8.dp),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, Teal.copy(alpha = 0.6f)),
        colors = CardDefaults.cardColors(containerColor = StepTwoCardBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.Phone).padding(12.dp)) {
            Text(
                stringResource(R.string.pairing_step_two_title),
                style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.ExtraBold,
                color = Teal,
            )
            Text(
                stringResource(if (localOnly) R.string.pairing_step_two_body_local else R.string.pairing_step_two_body, name),
                style = MaterialTheme.typography.bodySmall,
                color = Soft,
            )
        }
    }
}
