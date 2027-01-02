package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.ContactServerService
import app.pulse4.android.di.ContactServerService.Status
import app.pulse4.android.di.ContactServerService.Talk
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.RelayProbe
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.RelayAddress
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val PanelBackground = Color(0xFF0A101B)
private val Soft = Color(0xFFCBD5E1)
private val Warning = Color(0xFFFCA5A5)

/** Server jen pro kontakt [contact]; [withAll] = zároveň hlavní pro nové kontakty a nabídka ostatním. */
internal fun useServerWith(sl: ServiceLocator, contact: String, server: RelayAddress, withAll: Boolean) {
    sl.contactServers.useWith(contact, server)
    if (withAll) makeMainAndOffer(sl, server, except = contact)
}

private fun makeMainAndOffer(sl: ServiceLocator, server: RelayAddress, except: String) {
    sl.relaySelection.use(server)
    sl.contactServers.offer(sl.db.contacts().allNow().map { it.identity } - except, server)
}

/** Jména kontaktů, se kterými se posílá přes server [key], dokud je v seznamu. */
internal fun contactNamesOn(sl: ServiceLocator, key: String): List<String> =
    sl.db.contacts().allNow().filter { sl.contactServers.serverOf(it.identity) == key }.map { it.displayName }

/** Spouští práci mimo hlavní vlákno a drží tlačítka vypnutá; výsledek je text potíže, nebo `null`. */
private class Work(val busy: Boolean, val problem: String?, val run: (() -> String?) -> Unit)

@Composable
private fun rememberWork(onDone: () -> Unit = {}): Work {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var busy by remember { mutableStateOf(false) }
    var problem by remember { mutableStateOf<String?>(null) }
    return Work(busy, problem) { action ->
        if (busy) return@Work
        busy = true
        scope.launch {
            problem = withContext(Dispatchers.IO) { runCatchingCancellable(action) }.getOrElse { resources.getString(R.string.relay_save_failed) }
            busy = false
            if (problem == null) onDone()
        }
    }
}

/** První hodnota toku se čte z databáze, proto mimo hlavní vlákno. */
@Composable
internal fun <T> rememberFlow(initial: T, flow: () -> Flow<T>): State<T> =
    produceState(initial) { withContext(Dispatchers.IO) { flow() }.collect { value = it } }

/** Nabídky kontaktů, že s nimi máme používat jiný server. K nabídnutému serveru se telefon připojí až po klepnutí. */
@Composable
internal fun ContactServerOffers(sl: ServiceLocator, contacts: List<ContactRow>, modifier: Modifier = Modifier) {
    val state by rememberFlow(ContactServerService.State()) { sl.contactServers.state }
    val offers = contacts.mapNotNull { c -> state.talks[c.identity]?.takeIf { it.status == Status.INCOMING }?.let { c to it } }
    if (offers.isEmpty()) return
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        offers.forEach { (contact, talk) -> OfferCard(sl, contact, talk) }
    }
}

@Composable
private fun OfferCard(sl: ServiceLocator, contact: ContactRow, talk: Talk) {
    val resources = LocalResources.current
    val work = rememberWork()
    val current by io(talk) { if (sl.relaySelection.state().current == null) "" else sl.contactServers.serverOf(contact.identity).orEmpty() }
    val newMailbox by io(talk) { talk.mailbox != null && sl.settings.mailboxes.none { it.hash == talk.mailbox } }

    fun accept(withAll: Boolean) = work.run {
        val server = RelayAddress.parse(talk.server)
        when {
            server == null -> resources.getString(R.string.relay_save_failed)
            !sl.contactServers.hasRoomFor(server) -> resources.getString(R.string.server_too_many)
            else -> {
                val check = RelayProbe().check(server, fromSomeoneElse = true)
                if (check.usable) {
                    // Kdo si na dálku ještě neposílá, tomu bude tenhle server zároveň hlavní; jinak by se nepřipojil nikam.
                    if (sl.relaySelection.state().current == null) sl.relaySelection.use(server)
                    sl.contactServers.accept(contact.identity)
                    if (withAll) makeMainAndOffer(sl, server, except = contact.identity)
                    null
                } else {
                    resources.getString(relayProblemText(check), talk.server)
                }
            }
        }
    }
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, PairingTeal.copy(alpha = 0.55f)),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.Connection).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            CardTitle(stringResource(R.string.server_offer_title, contact.displayName))
            Text(talk.server, style = MaterialTheme.typography.bodyMedium, fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold, color = PairingTeal)
            current?.let { Small(if (it.isEmpty()) stringResource(R.string.server_offer_first) else stringResource(R.string.server_offer_note, it)) }
            if (newMailbox == true) Small(stringResource(R.string.server_offer_mailbox))
            Button({ accept(withAll = false) }, Modifier.fillMaxWidth(), enabled = !work.busy) {
                Text(
                    if (work.busy) stringResource(R.string.relay_verifying) else stringResource(R.string.relay_use_only_with, contact.displayName),
                    fontWeight = FontWeight.Bold,
                )
            }
            ButtonNote(stringResource(R.string.relay_use_only_with_note))
            Outlined(R.string.relay_use_with_all, !work.busy) { accept(withAll = true) }
            ButtonNote(stringResource(R.string.relay_use_with_all_note))
            TextButton({ work.run { sl.contactServers.dismiss(contact.identity); null } }, Modifier.fillMaxWidth(), enabled = !work.busy) {
                Text(stringResource(R.string.server_offer_keep), color = PairingTeal)
            }
            work.problem?.let { Small(it, Warning) }
        }
    }
}

/**
 * Řádek u kontaktu: přes který server si posíláme, stav domluvy a cesta ke změně. Bez serveru nekreslí nic. Kdo používá
 * stejný server jako všichni a na ničem se nedomlouvá, má řádek jen v Nastavení ([always]); jinde by jen mátl.
 */
@Composable
internal fun ContactServerLine(sl: ServiceLocator, contact: ContactRow, always: Boolean = false) {
    val state by rememberFlow(ContactServerService.State()) { sl.contactServers.state }
    val relays by rememberFlow(emptyList()) { sl.settings.relayServersFlow }
    val server by io(state to relays) { sl.contactServers.serverOf(contact.identity).orEmpty() }
    var open by rememberSaveable(contact.identity) { mutableStateOf(false) }
    val main by io(relays) { sl.relaySelection.state().current?.toString().orEmpty() }
    val current = server.orEmpty()
    val talk = state.talks[contact.identity]
    if (current.isEmpty() || main == null || !always && !open && talk == null && current == main) return
    ContentWithActions(
        Modifier.fillMaxWidth().padding(start = 14.dp, end = 6.dp),
        actions = { TextButton(onClick = { open = true }) { Text(stringResource(R.string.relay_line_change), color = PairingTeal, fontWeight = FontWeight.Bold) } },
    ) {
        Column {
            Small(stringResource(R.string.server_line, current))
            talk?.let { statusText(it, current) }?.let { Small(it, if (talk.status == Status.FAILED) Warning else PairingMuted) }
        }
    }
    if (open) ContactServerDialog(sl, contact, current, talk) { open = false }
}

@Composable
private fun statusText(talk: Talk, current: String): String? = when (talk.status) {
    Status.INCOMING -> null
    Status.OFFERED -> stringResource(R.string.server_status_offered, talk.server)
    Status.TESTING -> stringResource(R.string.server_status_testing, talk.server)
    Status.DECLINED -> stringResource(R.string.server_status_declined, talk.server)
    Status.FAILED -> stringResource(R.string.server_status_failed, talk.server, current)
}

@Composable
private fun ContactServerDialog(sl: ServiceLocator, contact: ContactRow, current: String, talk: Talk?, onDismiss: () -> Unit) {
    var picking by rememberSaveable { mutableStateOf(false) }
    if (picking) {
        RelayChoiceDialog(sl, RelayPage.SOURCES, contact, onDismiss)
        return
    }
    val work = rememberWork(onDismiss)
    val main by io(Unit) { sl.relaySelection.state().current }
    val name = contact.displayName
    PanelDialog(stringResource(R.string.server_dialog_title, name), onDismiss) {
        Small(stringResource(R.string.server_dialog_current, current))
        talk?.let { statusText(it, current) }?.let { Small(it) }
        if (talk != null && talk.status != Status.INCOMING) {
            Outlined(if (talk.status == Status.OFFERED || talk.status == Status.TESTING) R.string.server_cancel else R.string.server_hide, !work.busy) {
                work.run { sl.contactServers.dismiss(contact.identity); null }
            }
        }
        main?.takeIf { it.toString() != current }?.let { mine ->
            Button({ work.run { sl.contactServers.offer(listOf(contact.identity), mine); null } }, Modifier.fillMaxWidth(), enabled = !work.busy) {
                Text(stringResource(R.string.server_offer_main), fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            }
            ButtonNote(stringResource(R.string.server_offer_main_note, mine.toString(), name))
            Outlined(R.string.server_use_main_now, !work.busy) { work.run { sl.contactServers.useMain(contact.identity); null } }
            ButtonNote(stringResource(R.string.server_use_main_now_note))
        }
        Outlined(R.string.server_offer_other, !work.busy) { picking = true }
        ButtonNote(stringResource(R.string.server_offer_other_note, name))
        work.problem?.let { Small(it, Warning) }
    }
}

/** V Nastavení: přes který server se s kým posílá, změna u jednoho kontaktu a nabídka hlavního všem najednou. */
@Composable
internal fun ContactServersCard(sl: ServiceLocator) {
    val state by rememberFlow(ContactServerService.State()) { sl.contactServers.state }
    val relays by rememberFlow(emptyList()) { sl.settings.relayServersFlow }
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val others by io(Triple(state, relays, contacts)) {
        val main = sl.relaySelection.state().current?.toString()
        if (main == null) null else contacts.filter { c -> sl.contactServers.serverOf(c.identity).let { it != null && it != main } }
    }
    val rows = others ?: return
    if (contacts.isEmpty()) return
    val work = rememberWork()
    val summary = if (rows.isEmpty()) stringResource(R.string.server_contacts_same) else stringResource(R.string.server_contacts_other, rows.joinToString(", ") { it.displayName })
    SettingsExpandableCard(stringResource(R.string.server_contacts_title), summary, artwork = CardArt.People) {
        Small(stringResource(R.string.server_others_note))
        contacts.forEach { c ->
            CardTitle(c.displayName)
            ContactServerLine(sl, c, always = true)
        }
        if (rows.isNotEmpty()) {
            Outlined(R.string.server_others_offer, !work.busy) {
                work.run {
                    sl.relaySelection.state().current?.let { main -> sl.contactServers.offer(rows.map { it.identity }, main) }
                    null
                }
            }
            ButtonNote(stringResource(R.string.server_others_offer_note))
        }
        work.problem?.let { Small(it, Warning) }
    }
}

/** Server, přes který se posílá kontaktům [names], má zmizet; [confirm] ho opravdu odebere. */
internal class LeavingServer(val names: List<String>, val confirm: () -> Unit)

@Composable
internal fun LeavingServerDialog(leaving: LeavingServer, onDismiss: () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    title = { Text(stringResource(R.string.server_leaving_title)) },
    text = { DialogText(stringResource(R.string.server_leaving_text, leaving.names.joinToString(", "))) },
    confirmButton = { TextButton(onClick = { onDismiss(); leaving.confirm() }) { Text(stringResource(R.string.server_leaving_confirm)) } },
    dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.server_leaving_keep)) } },
)

/** Z upozornění na chybějící schránku: rovnou její hledání, bez serveru nejdřív jeho výběr. */
@Composable
internal fun MissingMailboxDialog(sl: ServiceLocator, onDismiss: () -> Unit) {
    val hasServer by io(Unit) { sl.relaySelection.state().current != null }
    hasServer?.let { RelayChoiceDialog(sl, if (it) RelayPage.MAILBOX else RelayPage.SOURCES, onDismiss = onDismiss) }
}

@Composable
private fun PanelDialog(title: String, onDismiss: () -> Unit, content: @Composable () -> Unit) = AlertDialog(
    onDismissRequest = onDismiss,
    containerColor = PanelBackground,
    titleContentColor = Color.White,
    textContentColor = Soft,
    title = { Text(title, fontWeight = FontWeight.ExtraBold) },
    text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { content() } },
    confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_zavrit_2), color = PairingMuted) } },
)

@Composable
private fun Small(text: String, color: Color = Soft) = Text(text, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
private fun Outlined(text: Int, enabled: Boolean, onClick: () -> Unit) =
    OutlinedButton(onClick, Modifier.fillMaxWidth(), enabled = enabled, border = BorderStroke(1.dp, PairingTeal.copy(alpha = if (enabled) 1f else 0.4f))) {
        Text(stringResource(text), color = PairingTeal, fontWeight = FontWeight.Bold)
    }
