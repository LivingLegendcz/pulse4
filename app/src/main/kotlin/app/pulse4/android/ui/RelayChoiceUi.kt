package app.pulse4.android.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import app.pulse4.android.R
import app.pulse4.android.data.ConnectionLists
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.FoundMailbox
import app.pulse4.android.di.MailboxFinder
import app.pulse4.android.di.MailboxSearch
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.net.RelayDirectoryClient
import app.pulse4.android.reticulum.MailboxCheck
import app.pulse4.android.reticulum.RelayCheck
import app.pulse4.android.reticulum.RelayProbe
import app.pulse4.android.ui.qr.QrScanButton
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.RelayCode
import app.pulse4.sync.ScannedRelay
import app.pulse4.ui.ListedRelay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Soft = Color(0xFFCBD5E1)
private val Problem = Color(0xFFFCA5A5)
private val PanelBackground = Color(0xFF0A101B)
private val CardLine = Color(0xFF334155)

/** Kolik serverů z adresáře je vidět najednou; zbytek po „Zobrazit další“. */
private const val DIRECTORY_PAGE = 8
private const val MAILBOX_ADDRESS_LENGTH = 32

/** Akce společné všem stránkám výběru: [run] provede práci mimo hlavní vlákno a drží tlačítka vypnutá. */
private class RelayActions(val busy: Boolean, val verify: () -> Unit, val onlyWith: () -> Unit, val withAll: () -> Unit, val wifiOnly: () -> Unit, val later: () -> Unit, val close: () -> Unit)

/**
 * Výběr propojovacího serveru: kde si chcete posílat data, odkud server vzít, ověření a uložení. Stejný panel je
 * v párování (po uložení kontaktu), v Kruzích i v Nastavení. Žádný server v aplikaci není napevno ani předvybraný
 * a před klepnutím na „Ověřit a použít“ se aplikace k žádnému nepřipojí.
 *
 * @param onClose uživatel skončil (vybral, odložil, nebo nechal, jak to bylo)
 */
@Composable
internal fun RelayChoicePanel(sl: ServiceLocator, entry: RelayChoiceEntry, onClose: () -> Unit, modifier: Modifier = Modifier) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    var busy by remember { mutableStateOf(false) }

    fun decide(action: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatchingCancellable(action) }
            busy = false
            saved.onSuccess { onClose() }.onFailure { e ->
                PLog.w("RelayChoice", e) { "Saving the relay choice failed" }
                entry.problem = resources.getString(R.string.relay_save_failed)
            }
        }
    }

    /** [save] = co s ověřeným serverem; bez něj se nastaví jako hlavní. */
    fun verify(relay: ScannedRelay, save: ((RelayAddress) -> Unit)? = null) {
        if (busy) return
        busy = true
        entry.problem = null
        val listedName = entry.listed?.firstOrNull { it.address == relay.address }?.name
        scope.launch {
            // Pro jednotlivé kontakty jde držet jen několik serverů; tenhle by se už nevešel.
            val full = save != null && withContext(Dispatchers.IO) { !sl.contactServers.hasRoomFor(relay.address) }
            if (full) {
                busy = false
                entry.problem = resources.getString(R.string.server_too_many)
                return@launch
            }
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    RelayProbe().check(relay.address, fromSomeoneElse = relay.address == entry.offered).also {
                        if (!it.usable) return@also
                        if (save != null) {
                            save(relay.address)
                        } else {
                            sl.relaySelection.use(relay.address, relay.mailbox, listedName)
                            // Text u tlačítka to říká: schránka na vybraném serveru se začne používat spolu s ním.
                            sl.mailboxFinder.followServer()
                        }
                    } to (!entry.offering && !sl.bridge.hasOwnMailbox())
                }.onFailure { PLog.w("RelayChoice", it) { "Checking or saving the relay failed" } }.getOrNull()
            }
            busy = false
            val (check, needsMailbox) = result ?: (null to false)
            when {
                check?.usable != true -> entry.problem = resources.getString(relayProblemText(check), relay.address.toString())
                save != null && !needsMailbox -> onClose()
                else -> entry.done(check == RelayCheck.RETICULUM, needsMailbox)
            }
        }
    }

    /** Server z kódu kontaktu použít s ním, a na přání i nabídnout ostatním. */
    fun useOffered(withAll: Boolean) {
        val contact = entry.contactId ?: return
        val server = entry.offered ?: return
        verify(ScannedRelay(server, null)) { useServerWith(sl, contact, it, withAll) }
    }

    fun picked(relay: ScannedRelay) = if (!entry.offering) {
        verify(relay)
    } else {
        verify(relay) { sl.contactServers.offer(listOfNotNull(entry.contactId), it, relay.mailbox ?: sl.contactMailboxes.ownForPairingCode()) }
    }

    val actions = RelayActions(
        busy = busy,
        verify = { (entry.picked ?: entry.offered?.let { ScannedRelay(it, null) })?.let(::picked) },
        onlyWith = { useOffered(withAll = false) },
        withAll = { useOffered(withAll = true) },
        wifiOnly = { decide { sl.relaySelection.wifiOnly() } },
        later = { decide { sl.relaySelection.later() } },
        close = onClose,
    )
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        when (entry.page) {
            RelayPage.WHERE -> WherePage(entry, actions)
            RelayPage.SAME -> SamePage(entry, actions)
            RelayPage.DIFFERENT -> DifferentPage(sl, entry, actions)
            RelayPage.ASK_PARENT -> AskParentPage(actions)
            RelayPage.SOURCES -> SourcesPage(entry)
            RelayPage.DIRECTORY -> DirectoryPage(entry, actions)
            RelayPage.OWN -> OwnPage(entry, busy, ::picked)
            RelayPage.CONFIRM -> ConfirmPage(entry, actions)
            RelayPage.MAILBOX -> MailboxPage(sl, entry, onClose)
            RelayPage.DONE -> DonePage(sl, entry, actions)
        }
        // V adresáři je důvod u vybraného serveru; dole pod seznamem by nebyl vidět.
        if (entry.page != RelayPage.DIRECTORY) entry.problem?.let { ProblemText(it) }
        val canGoBack = entry.page != entry.first && entry.page != RelayPage.DONE && entry.page != RelayPage.MAILBOX
        // Systémové Zpět jde o stránku zpět, ne rovnou pryč z párování.
        BackHandler(enabled = canGoBack) { if (!busy) entry.back() }
        if (canGoBack) LinkButton(R.string.relay_back, enabled = !busy) { entry.back() }
    }
}

/** Proč se vybraný server neuložil; `null` = nepodařilo se uložit nastavení. */
@StringRes
internal fun relayProblemText(result: RelayCheck?): Int = when (result) {
    RelayCheck.UNREACHABLE -> R.string.relay_unreachable
    RelayCheck.NOT_RETICULUM -> R.string.relay_not_reticulum
    RelayCheck.AT_HOME -> R.string.relay_offered_at_home
    RelayCheck.RETICULUM, RelayCheck.CONNECTED, null -> R.string.relay_save_failed
}

/** Výběr serveru mimo párování: z Kruhů („Nastavit na dálku“) a z Nastavení. */
@Composable
internal fun RelayChoiceDialog(sl: ServiceLocator, first: RelayPage, contact: ContactRow? = null, onDismiss: () -> Unit) {
    val saved by rememberSaveable(stateSaver = RelayChoiceEntry.Saver) {
        mutableStateOf<RelayChoiceEntry?>(RelayChoiceEntry(first, contact?.displayName, contactId = contact?.identity))
    }
    saved?.let { RelayChoiceDialog(sl, it, onDismiss) }
}

@Composable
internal fun RelayChoiceDialog(sl: ServiceLocator, entry: RelayChoiceEntry, onDismiss: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelBackground,
        textContentColor = Soft,
        text = { Column(Modifier.verticalScroll(rememberScrollState())) { RelayChoicePanel(sl, entry, onClose = onDismiss) } },
        confirmButton = {
            if (entry.page != RelayPage.DONE) TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_zavrit_2), color = PairingMuted) }
        },
    )
}

/** Výběr serveru rovnou na obrazovce Připojení, dokud se uživatel nerozhodl. */
@Composable
internal fun RelayChoiceCard(sl: ServiceLocator, onClose: () -> Unit) {
    val saved by rememberSaveable(stateSaver = RelayChoiceEntry.Saver) { mutableStateOf<RelayChoiceEntry?>(RelayChoiceEntry(RelayPage.WHERE)) }
    val entry = saved ?: return
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, PairingTeal.copy(alpha = 0.4f)),
        colors = CardDefaults.cardColors(containerColor = PanelBackground),
    ) { RelayChoicePanel(sl, entry, onClose, Modifier.padding(16.dp)) }
}

@Composable
private fun WherePage(entry: RelayChoiceEntry, actions: RelayActions) {
    Title(stringResource(R.string.relay_where_title))
    ChoiceCard(R.string.relay_where_remote, R.string.relay_where_remote_note, !actions.busy) { entry.open(RelayPage.SOURCES) }
    ChoiceCard(R.string.relay_where_wifi, R.string.relay_where_wifi_note, !actions.busy, actions.wifiOnly)
    LinkButton(R.string.relay_later, enabled = !actions.busy, onClick = actions.later)
    Note(R.string.relay_where_foot)
}

@Composable
private fun SamePage(entry: RelayChoiceEntry, actions: RelayActions) {
    Title(stringResource(R.string.relay_same_title, entry.contactName.orEmpty()))
    ServerCard(entry.offered?.toString().orEmpty(), R.string.relay_same_note)
    VerifyButton(actions, label = R.string.relay_same_use)
    Note(R.string.relay_with_mailbox)
    WideOutlinedButton(R.string.relay_pick_other, enabled = !actions.busy) { entry.open(RelayPage.SOURCES) }
    LinkButton(R.string.relay_where_wifi, enabled = !actions.busy, onClick = actions.wifiOnly)
    LinkButton(R.string.relay_later, enabled = !actions.busy, onClick = actions.later)
}

@Composable
private fun DifferentPage(sl: ServiceLocator, entry: RelayChoiceEntry, actions: RelayActions) {
    val mine by io(Unit) { sl.relaySelection.state().current?.toString() }
    Title(stringResource(R.string.relay_different_title, entry.contactName.orEmpty()))
    ServerCard(entry.offered?.toString().orEmpty(), note = null)
    Text(stringResource(R.string.relay_different_note, mine.orEmpty()), style = MaterialTheme.typography.bodySmall, color = Soft)
    VerifyButton(actions, stringResource(R.string.relay_use_only_with, entry.contactName.orEmpty()), actions.onlyWith)
    Note(R.string.relay_use_only_with_note)
    WideOutlinedButton(R.string.relay_use_with_all, enabled = !actions.busy, onClick = actions.withAll)
    Note(R.string.relay_use_with_all_note)
    LinkButton(R.string.relay_different_keep, enabled = !actions.busy, onClick = actions.close)
}

@Composable
private fun AskParentPage(actions: RelayActions) {
    Title(stringResource(R.string.relay_parent_title))
    Text(stringResource(R.string.relay_parent_note), style = MaterialTheme.typography.bodyMedium, color = Soft)
    Button(onClick = actions.close, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.relay_parent_ok), fontWeight = FontWeight.Bold) }
}

@Composable
private fun SourcesPage(entry: RelayChoiceEntry) {
    Title(stringResource(R.string.relay_sources_title))
    Note(R.string.relay_sources_note)
    PanelCard {
        CardText(R.string.relay_from_close_title, R.string.relay_from_close_note)
        QrScanButton(
            accepts = { RelayCode.read(it) != null },
            rejectedHint = stringResource(R.string.relay_scan_wrong_code),
            onScanned = { text -> RelayCode.read(text)?.let(entry::scanned) },
        )
    }
    PanelCard {
        CardText(R.string.relay_from_directory_title, R.string.relay_from_directory_note)
        Button(onClick = { entry.open(RelayPage.DIRECTORY) }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.relay_from_directory_find), fontWeight = FontWeight.Bold)
        }
    }
    LinkButton(R.string.relay_own_enter) { entry.open(RelayPage.OWN) }
    Note(R.string.relay_sources_foot)
}

@Composable
private fun DirectoryPage(entry: RelayChoiceEntry, actions: RelayActions) {
    var attempt by remember { mutableStateOf(0) }
    var failed by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(attempt) {
        if (entry.listed != null) return@LaunchedEffect
        val rows = withContext(Dispatchers.IO) { RelayDirectoryClient().load() }
        entry.listed = rows
        failed = rows == null
    }
    val rows = entry.listed
    Title(stringResource(R.string.relay_directory_title))
    when {
        rows == null && !failed -> Note(R.string.relay_directory_loading)
        rows.isNullOrEmpty() -> {
            Text(
                stringResource(if (failed) R.string.relay_directory_failed else R.string.relay_directory_empty),
                style = MaterialTheme.typography.bodySmall,
                color = Soft,
            )
            WideOutlinedButton(R.string.relay_directory_retry) { entry.listed = null; failed = false; attempt++ }
            DirectoryInBrowserButton()
            LinkButton(R.string.relay_own_enter) { entry.open(RelayPage.OWN) }
        }
        else -> DirectoryList(entry, rows, actions)
    }
}

@Composable
private fun DirectoryList(entry: RelayChoiceEntry, rows: List<ListedRelay>, actions: RelayActions) {
    var shown by rememberSaveable { mutableStateOf(DIRECTORY_PAGE) }
    val matching = remember(rows, entry.filter) { filterRelays(rows, entry.filter) }
    Note(R.string.relay_directory_note)
    PanelTextField(entry.filter, R.string.relay_directory_filter) { entry.filter = it }
    if (matching.isEmpty()) Note(R.string.relay_directory_no_match)
    matching.take(shown).forEach { relay ->
        RelayRow(relay, selected = relay.address == entry.picked?.address, enabled = !actions.busy) { entry.pick(ScannedRelay(relay.address, null)) }
        // Tlačítko hned pod vybraným serverem: pod celým seznamem by ho uživatel musel hledat.
        if (relay.address == entry.picked?.address) {
            VerifyButton(actions)
            if (!entry.offering) Note(R.string.relay_with_mailbox)
            entry.problem?.let { ProblemText(it) }
        }
    }
    if (matching.size > shown) LinkButton(R.string.relay_directory_more) { shown += DIRECTORY_PAGE }
}

/** Servery, jejichž název nebo adresa obsahuje [query]; prázdné hledání nechá všechny. */
internal fun filterRelays(rows: List<ListedRelay>, query: String): List<ListedRelay> {
    val wanted = query.trim()
    return if (wanted.isEmpty()) rows else rows.filter { it.name.contains(wanted, ignoreCase = true) || it.address.toString().contains(wanted, ignoreCase = true) }
}

@Composable
private fun OwnPage(entry: RelayChoiceEntry, busy: Boolean, onVerify: (ScannedRelay) -> Unit) {
    val address = entry.ownAddress()
    Title(stringResource(R.string.relay_own_title))
    Note(R.string.relay_own_note)
    UnsavedDraft(entry.ownHost.isNotBlank())
    // Do pole jde vložit i kód zkopírovaný z cizího „Ukázat QR kód“.
    PanelTextField(entry.ownHost, R.string.relay_own_host, KeyboardType.Uri) { text -> RelayCode.read(text)?.let(entry::scanned) ?: run { entry.ownHost = text } }
    PanelTextField(entry.ownPort, R.string.relay_own_port, KeyboardType.Number) { entry.ownPort = it.filter(Char::isDigit) }
    if (entry.ownHost.isNotBlank() && address == null) Text(stringResource(R.string.relay_own_invalid), style = MaterialTheme.typography.bodySmall, color = Problem)
    if (address?.onlyAtHome == true) Note(R.string.relay_own_only_home)
    var knowsMailbox by rememberSaveable { mutableStateOf(entry.ownMailbox.isNotEmpty()) }
    if (knowsMailbox) MailboxAddressField(entry.ownMailbox, R.string.relay_own_mailbox) { entry.ownMailbox = it }
    Note(if (entry.offering || knowsMailbox) R.string.relay_own_mailbox_note else R.string.relay_with_mailbox)
    val mailbox = entry.ownMailbox.ifEmpty { null }
    val ready = address != null && (mailbox == null || ConnectionLists.isMailboxHash(mailbox))
    Button(enabled = ready && !busy, onClick = { address?.let { onVerify(ScannedRelay(it, mailbox)) } }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (busy) R.string.relay_verifying else R.string.relay_verify_and_use), fontWeight = FontWeight.Bold)
    }
    if (!knowsMailbox) LinkButton(R.string.mailbox_enter) { knowsMailbox = true }
}

@Composable
private fun ConfirmPage(entry: RelayChoiceEntry, actions: RelayActions) {
    Title(stringResource(R.string.relay_confirm_title))
    ServerCard(entry.picked?.address?.toString().orEmpty(), if (entry.picked?.mailbox != null) R.string.relay_confirm_mailbox else null)
    VerifyButton(actions)
    if (!entry.offering && entry.picked?.mailbox == null) Note(R.string.relay_with_mailbox)
}

/**
 * Server je vybraný, ale vlastní schránka chybí. Ta, která běží na něm, se vyzkouší a nastaví bez další otázky. Jinak
 * se nabídnou ty, o kterých telefon ví, a pokračovat jde i bez schránky: aplikace na ni počká sama.
 */
@Composable
private fun MailboxPage(sl: ServiceLocator, entry: RelayChoiceEntry, onClose: () -> Unit) {
    val scope = rememberCoroutineScope()
    var attempt by remember { mutableStateOf(0) }
    val servers by io("") { sl.mailboxFinder.servers().joinToString(", ") { it.substringBeforeLast(':') } }
    val inSettings = entry.first == RelayPage.MAILBOX
    val current by io(attempt) { sl.settings.propagationNode }
    // Schránku na vybraném serveru může nastavit hledání tady i aplikace na pozadí, třeba až se za chvíli ohlásí.
    val before by io(Unit) { inSettings && sl.bridge.hasOwnMailbox() }
    val hasOne by produceState(false) { withContext(Dispatchers.IO) { sl.settings.mailboxesFlow }.collect { boxes -> value = boxes.any { it.enabled } } }
    var picking by remember { mutableStateOf(false) }
    val found by produceState<MailboxSearch?>(null, attempt) {
        value = null
        // Schránka zapsaná u serveru se v Nastavení ukáže hned, hledání ji pak jen ověří.
        if (inSettings) value = withContext(Dispatchers.IO) { runCatchingCancellable { sl.mailboxFinder.onServers() }.getOrDefault(emptyList()) }
            .takeIf { it.isNotEmpty() }?.let { MailboxSearch(true, it) }
        val result = withContext(Dispatchers.IO) { runCatchingCancellable { sl.mailboxFinder.search(MailboxFinder.SEARCH_MS) }.getOrDefault(MailboxSearch(false, emptyList())) }
        withContext(Dispatchers.IO) { runCatchingCancellable { sl.adoptMailbox() } }
        value = result
    }
    // Z upozornění na chybějící schránku ani po volbě jen pro jeden kontakt se nikam dál nepokračuje.
    val finish = { if (inSettings || entry.first == RelayPage.DIFFERENT) onClose() else entry.done() }
    var chosen by rememberSaveable { mutableStateOf<String?>(null) }
    val adopted = before == false && hasOne && !picking && chosen == null
    LaunchedEffect(adopted) { if (adopted && !inSettings) finish() }
    val use = { box: FoundMailbox ->
        picking = true
        scope.launch {
            withContext(Dispatchers.IO) { runCatchingCancellable { sl.mailboxFinder.use(box) } }
            chosen = box.hash
        }
        Unit
    }
    Title(stringResource(R.string.mailbox_title))
    if (adopted) return MailboxCheckResult(MailboxCheck.WORKS, onAgain = {}, onOther = {}, onDone = finish)
    chosen?.let { hash ->
        var round by remember { mutableStateOf(0) }
        val result by produceState<MailboxCheck?>(null, hash, round) {
            value = null
            value = withContext(Dispatchers.IO) { runCatchingCancellable { sl.checkMailbox(hash) }.getOrDefault(MailboxCheck.NOT_RETURNED) }
        }
        return MailboxCheckResult(result, onAgain = { round++ }, onOther = { chosen = null }, onDone = finish)
    }
    Note(R.string.mailbox_why)
    found?.let { MailboxChoice(it, servers.orEmpty(), current.orEmpty(), inSettings, onUse = use, onSearch = { attempt++ }) } ?: Text(stringResource(R.string.mailbox_searching), style = MaterialTheme.typography.bodySmall, color = Soft)
    // Z Nastavení stačí okno zavřít.
    if (inSettings || found == null) return
    WideOutlinedButton(R.string.mailbox_continue_without, onClick = finish)
    Note(R.string.mailbox_continue_note)
}

/**
 * Jedna doporučená schránka s tlačítkem; ostatní a jejich adresy až po rozbalení. Když žádná není, řekne proč a co jde
 * udělat. Bez klepnutí se žádná nenastaví.
 */
@Composable
internal fun MailboxChoice(result: MailboxSearch, servers: String, current: String, inSettings: Boolean, onUse: (FoundMailbox) -> Unit, onSearch: () -> Unit) {
    var open by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    val best = result.boxes.firstOrNull()
    val others = result.boxes.drop(1)
    if (best == null) {
        val (title, why) = if (result.connected) R.string.mailbox_none_title to R.string.mailbox_none else R.string.mailbox_offline_title to R.string.mailbox_offline
        Text(stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24))
        Text(stringResource(why, servers), style = MaterialTheme.typography.bodySmall, color = Soft)
        WideOutlinedButton(if (result.connected) R.string.mailbox_search_again else R.string.mailbox_connect_again, onClick = onSearch)
    } else {
        val own = best.server != null
        if (!own) Text(stringResource(R.string.mailbox_not_on_yours, servers), style = MaterialTheme.typography.bodySmall, color = Soft)
        PanelCard(if (own) PairingTeal else CardLine) {
            Text(
                stringResource(if (best.hash == current) R.string.mailbox_in_use else if (own) R.string.mailbox_recommended else R.string.mailbox_meanwhile),
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = if (own) PairingTeal else PairingMuted,
            )
            val title = if (own) R.string.mailbox_on_yours else if (best.contactName != null) R.string.mailbox_shared else R.string.mailbox_nearest
            Text(best.server?.let { stringResource(title, it.substringBeforeLast(':')) } ?: best.name ?: stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            val why = best.server?.let { stringResource(R.string.mailbox_on_yours_why, it.substringBeforeLast(':')) }
                ?: best.contactName?.let { stringResource(R.string.mailbox_shared_why, it) }
            Text(why ?: stringResource(R.string.mailbox_nearest_why), style = MaterialTheme.typography.bodySmall, color = Soft)
            if (!best.answered) Text(stringResource(R.string.mailbox_silent), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
            if (open) MailboxAddress(best.hash)
            if (best.hash == current) WideOutlinedButton(R.string.connection_test) { onUse(best) } else if (own) UseMailboxButton { onUse(best) } else WideOutlinedButton(R.string.mailbox_use) { onUse(best) }
        }
        if (!own) LinkButton(R.string.mailbox_search_again, onClick = onSearch)
    }
    if (others.isNotEmpty()) LinkButton(if (open) R.string.mailbox_others_hide else R.string.mailbox_others) { open = !open }
    if (open) others.forEachIndexed { index, box ->
        val selected = picked == box.hash
        val state = when {
            box.server != null -> stringResource(R.string.mailbox_runs_on, box.server.substringBeforeLast(':'))
            box.contactName != null -> stringResource(R.string.mailbox_of_contact, box.contactName)
            else -> box.hops?.let { stringResource(R.string.mailbox_distance, it) }
        }
        PickRow(box.name ?: stringResource(R.string.mailbox_numbered, index + 2), selected, onSelect = { picked = box.hash }) {
            state?.let { Text(it, style = MaterialTheme.typography.labelMedium, color = PairingMuted) }
        }
        if (selected) {
            MailboxAddress(box.hash)
            UseMailboxButton { onUse(box) }
        }
    }
    OwnMailboxAddress(onUse)
    if (!inSettings) Note(R.string.mailbox_later)
}

/** Jak dopadla zkušební zpráva; `null` = ještě se čeká. Schránka je v tu chvíli už nastavená. */
@Composable
internal fun MailboxCheckResult(result: MailboxCheck?, onAgain: () -> Unit, onOther: () -> Unit, onDone: () -> Unit) {
    if (result == null) {
        Text(stringResource(R.string.mailbox_check_running), style = MaterialTheme.typography.bodySmall, color = Soft)
        return
    }
    val works = result == MailboxCheck.WORKS
    Text(
        stringResource(if (works) R.string.mailbox_check_works else R.string.mailbox_check_failed),
        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = if (works) PairingTeal else Color(0xFFFBBF24),
    )
    Text(stringResource(mailboxCheckText(result)), style = MaterialTheme.typography.bodySmall, color = Soft)
    if (!works) {
        WideOutlinedButton(R.string.mailbox_check_again, onClick = onAgain)
        LinkButton(R.string.mailbox_check_other, onClick = onOther)
    }
    Button(onDone, Modifier.fillMaxWidth()) { Text(stringResource(R.string.mailbox_check_done), fontWeight = FontWeight.Bold) }
}

@StringRes
internal fun mailboxCheckText(result: MailboxCheck): Int = when (result) {
    MailboxCheck.WORKS -> R.string.mailbox_check_works_note
    MailboxCheck.NO_SERVER -> R.string.mailbox_check_no_server
    MailboxCheck.SILENT -> R.string.mailbox_check_silent
    MailboxCheck.REFUSES -> R.string.mailbox_check_refuses
    MailboxCheck.NO_ACCESS -> R.string.mailbox_check_no_access
    MailboxCheck.NOT_RETURNED -> R.string.mailbox_check_not_returned
}

/** Kdo adresu své schránky zná, zadá ji rovnou tady a na hledání nečeká. */
@Composable
private fun OwnMailboxAddress(onUse: (FoundMailbox) -> Unit) {
    var typing by rememberSaveable { mutableStateOf(false) }
    var typed by rememberSaveable { mutableStateOf("") }
    UnsavedDraft(typed.isNotEmpty())
    if (!typing) return LinkButton(R.string.mailbox_enter) { typing = true }
    MailboxAddressField(typed, R.string.connection_mailbox_address) { typed = it }
    Note(R.string.mailbox_enter_note)
    UseMailboxButton(enabled = ConnectionLists.isMailboxHash(typed)) { onUse(FoundMailbox(typed, null)) }
}

/** Pole pro adresu schránky; mezery a velká písmena z opsané adresy nevadí. */
@Composable
private fun MailboxAddressField(value: String, @StringRes label: Int, onChange: (String) -> Unit) {
    PanelTextField(value, label) { text -> onChange(text.filterNot(Char::isWhitespace).lowercase()) }
    if (value.length >= MAILBOX_ADDRESS_LENGTH && !ConnectionLists.isMailboxHash(value)) {
        Text(stringResource(R.string.mailbox_enter_invalid), style = MaterialTheme.typography.bodySmall, color = Problem)
    }
}

@Composable
private fun MailboxAddress(hash: String) =
    Text(hash.chunked(8).joinToString(" "), style = MaterialTheme.typography.labelSmall, fontFamily = JetBrainsMonoFamily, color = PairingMuted)

@Composable
private fun UseMailboxButton(enabled: Boolean = true, onClick: () -> Unit) =
    Button(onClick, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(R.string.mailbox_use), fontWeight = FontWeight.Bold) }

@Composable
private fun DonePage(sl: ServiceLocator, entry: RelayChoiceEntry, actions: RelayActions) {
    val withMailbox by io(Unit) { sl.bridge.hasOwnMailbox() }
    Title(stringResource(R.string.relay_done_title))
    Text(
        stringResource(if (withMailbox == true) R.string.relay_done_mailbox else if (entry.confirmedReticulum) R.string.relay_done_note else R.string.relay_done_connected),
        style = MaterialTheme.typography.bodyMedium,
        color = Soft,
    )
    Note(R.string.relay_done_share)
    Button(onClick = actions.close, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.relay_continue), fontWeight = FontWeight.Bold) }
}

@Composable
private fun DirectoryInBrowserButton() {
    val context = LocalContext.current
    LinkButton(R.string.relay_directory_browser) {
        runCatchingCancellable { context.startActivity(Intent(Intent.ACTION_VIEW, RelayDirectoryClient.SITE.toUri())) }
    }
}

@Composable
private fun RelayRow(relay: ListedRelay, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) = PickRow(relay.name, selected, enabled, onSelect) {
    Text(relay.address.toString(), style = MaterialTheme.typography.labelSmall, fontFamily = JetBrainsMonoFamily, color = PairingMuted)
}

@Composable
private fun PickRow(title: String, selected: Boolean, enabled: Boolean = true, onSelect: () -> Unit, detail: @Composable () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = PairingTeal, unselectedColor = PairingMuted))
        Column(Modifier.padding(start = 10.dp)) {
            // Jméno si píše provozovatel sám: jeden řádek, podrobnosti vždy zvlášť pod ním.
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            detail()
        }
    }
}

@Composable
private fun VerifyButton(actions: RelayActions, @StringRes label: Int = R.string.relay_verify_and_use) =
    VerifyButton(actions, stringResource(label), actions.verify)

@Composable
private fun VerifyButton(actions: RelayActions, label: String, onClick: () -> Unit) {
    Button(enabled = !actions.busy, onClick = onClick, modifier = Modifier.fillMaxWidth()) {
        Text(if (actions.busy) stringResource(R.string.relay_verifying) else label, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ProblemText(text: String) = Text(text, style = MaterialTheme.typography.bodySmall, color = Problem)

@Composable
private fun Title(text: String) {
    Text(text, Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
}

@Composable
private fun Note(@StringRes text: Int) = Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = PairingMuted)

@Composable
private fun PanelCard(line: Color = CardLine, content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, line),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
    ) { Column(Modifier.cardArtwork(CardArt.Connection).padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() } }
}

@Composable
private fun CardText(@StringRes title: Int, @StringRes note: Int) {
    Text(stringResource(title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
    Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = Soft)
}

@Composable
private fun ChoiceCard(@StringRes title: Int, @StringRes note: Int, enabled: Boolean, onClick: () -> Unit) {
    Card(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, CardLine),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground, disabledContainerColor = PairingCardBackground),
    ) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { CardText(title, note) } }
}

@Composable
private fun ServerCard(address: String, @StringRes note: Int?) = PanelCard {
    Text(address, style = MaterialTheme.typography.bodyMedium, fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.Bold, color = Color.White)
    note?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = Soft) }
}

@Composable
private fun WideOutlinedButton(@StringRes text: Int, enabled: Boolean = true, onClick: () -> Unit) {
    OutlinedButton(onClick, Modifier.fillMaxWidth(), enabled = enabled, border = BorderStroke(1.dp, PairingTeal.copy(alpha = if (enabled) 1f else 0.4f))) {
        Text(stringResource(text), color = PairingTeal, fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun LinkButton(@StringRes text: Int, enabled: Boolean = true, onClick: () -> Unit) {
    TextButton(onClick, Modifier.fillMaxWidth(), enabled = enabled) { Text(stringResource(text), color = PairingTeal, fontWeight = FontWeight.SemiBold) }
}

/** Pole na tmavém podkladu panelu: barvy nesmí záviset na světlém motivu aplikace. */
@Composable
private fun PanelTextField(value: String, @StringRes label: Int, keyboard: KeyboardType = KeyboardType.Text, onChange: (String) -> Unit) {
    OutlinedTextField(
        value,
        onChange,
        Modifier.fillMaxWidth(),
        label = { Text(stringResource(label)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = keyboard),
        colors = OutlinedTextFieldDefaults.colors(
            focusedTextColor = Color.White,
            unfocusedTextColor = Color.White,
            focusedLabelColor = PairingTeal,
            unfocusedLabelColor = PairingMuted,
            focusedBorderColor = PairingTeal,
            unfocusedBorderColor = CardLine,
            cursorColor = PairingTeal,
        ),
    )
}
