package app.pulse4.android.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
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
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.net.RelayDirectoryClient
import app.pulse4.android.reticulum.RelayCheck
import app.pulse4.android.reticulum.RelayProbe
import app.pulse4.android.ui.qr.QrScanButton
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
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

/** Akce společné všem stránkám výběru: [run] provede práci mimo hlavní vlákno a drží tlačítka vypnutá. */
private class RelayActions(val busy: Boolean, val problem: String?, val verify: () -> Unit, val wifiOnly: () -> Unit, val later: () -> Unit, val close: () -> Unit)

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
    // Důvod, proč se server neuložil, patří ke stránce a serveru, u kterých vznikl.
    var problem by rememberSaveable(entry.page, entry.picked?.address) { mutableStateOf<String?>(null) }

    fun decide(action: () -> Unit) {
        if (busy) return
        busy = true
        scope.launch {
            val saved = withContext(Dispatchers.IO) { runCatchingCancellable(action) }
            busy = false
            saved.onSuccess { onClose() }.onFailure { e ->
                PLog.w("RelayChoice", e) { "Saving the relay choice failed" }
                problem = resources.getString(R.string.relay_save_failed)
            }
        }
    }

    fun verify(relay: ScannedRelay) {
        if (busy) return
        busy = true
        problem = null
        val listedName = entry.listed?.firstOrNull { it.address == relay.address }?.name
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    RelayProbe().check(relay.address).also { if (it.usable) sl.relaySelection.use(relay.address, relay.mailbox, listedName) }
                }.onFailure { PLog.w("RelayChoice", it) { "Checking or saving the relay failed" } }.getOrNull()
            }
            busy = false
            if (result?.usable == true) entry.done(result == RelayCheck.RETICULUM) else problem = resources.getString(relayProblemText(result), relay.address.toString())
        }
    }

    val actions = RelayActions(
        busy = busy,
        problem = problem,
        verify = { (entry.picked ?: entry.offered?.let { ScannedRelay(it, null) })?.let(::verify) },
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
            RelayPage.OWN -> OwnPage(entry, busy, ::verify)
            RelayPage.CONFIRM -> ConfirmPage(entry, actions)
            RelayPage.DONE -> DonePage(entry, actions)
        }
        // V adresáři je důvod u vybraného serveru; dole pod seznamem by nebyl vidět.
        if (entry.page != RelayPage.DIRECTORY) problem?.let { ProblemText(it) }
        val canGoBack = entry.page != entry.first && entry.page != RelayPage.DONE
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
    RelayCheck.RETICULUM, RelayCheck.CONNECTED, null -> R.string.relay_save_failed
}

/** Výběr serveru mimo párování: z Kruhů („Nastavit na dálku“) a z Nastavení. */
@Composable
internal fun RelayChoiceDialog(sl: ServiceLocator, first: RelayPage, onDismiss: () -> Unit) {
    val saved by rememberSaveable(stateSaver = RelayChoiceEntry.Saver) { mutableStateOf<RelayChoiceEntry?>(RelayChoiceEntry(first)) }
    val entry = saved ?: return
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
    VerifyButton(actions, label = R.string.relay_same_use)
    WideOutlinedButton(R.string.relay_different_keep, enabled = !actions.busy, onClick = actions.close)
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
            actions.problem?.let { ProblemText(it) }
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
    PanelTextField(entry.ownHost, R.string.relay_own_host, KeyboardType.Uri) { entry.ownHost = it }
    PanelTextField(entry.ownPort, R.string.relay_own_port, KeyboardType.Number) { entry.ownPort = it.filter(Char::isDigit) }
    if (entry.ownHost.isNotBlank() && address == null) Text(stringResource(R.string.relay_own_invalid), style = MaterialTheme.typography.bodySmall, color = Problem)
    if (address?.onlyAtHome == true) Note(R.string.relay_own_only_home)
    Button(enabled = address != null && !busy, onClick = { address?.let { onVerify(ScannedRelay(it, null)) } }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (busy) R.string.relay_verifying else R.string.relay_verify_and_use), fontWeight = FontWeight.Bold)
    }
}

@Composable
private fun ConfirmPage(entry: RelayChoiceEntry, actions: RelayActions) {
    Title(stringResource(R.string.relay_confirm_title))
    ServerCard(entry.picked?.address?.toString().orEmpty(), if (entry.picked?.mailbox != null) R.string.relay_confirm_mailbox else null)
    VerifyButton(actions)
}

@Composable
private fun DonePage(entry: RelayChoiceEntry, actions: RelayActions) {
    Title(stringResource(R.string.relay_done_title))
    Text(
        stringResource(if (entry.confirmedReticulum) R.string.relay_done_note else R.string.relay_done_connected),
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
private fun RelayRow(relay: ListedRelay, selected: Boolean, enabled: Boolean, onSelect: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onSelect).padding(vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected, onClick = null, colors = RadioButtonDefaults.colors(selectedColor = PairingTeal, unselectedColor = PairingMuted))
        Column(Modifier.padding(start = 10.dp)) {
            // Jméno si píše provozovatel sám: jeden řádek, adresa vždy zvlášť pod ním.
            Text(relay.name, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(relay.address.toString(), style = MaterialTheme.typography.labelSmall, fontFamily = JetBrainsMonoFamily, color = PairingMuted)
        }
    }
}

@Composable
private fun VerifyButton(actions: RelayActions, @StringRes label: Int = R.string.relay_verify_and_use) {
    Button(enabled = !actions.busy, onClick = actions.verify, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(if (actions.busy) R.string.relay_verifying else label), fontWeight = FontWeight.Bold)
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
private fun PanelCard(content: @Composable () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, CardLine),
        colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
    ) { Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) { content() } }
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
