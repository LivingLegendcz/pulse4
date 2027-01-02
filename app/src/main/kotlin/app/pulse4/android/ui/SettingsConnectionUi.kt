package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.RelayServer
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.NodeTestResult
import app.pulse4.android.reticulum.ReticulumBridge.EndpointUse
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.DeliveryState
import app.pulse4.ui.RemoteHealth
import app.pulse4.ui.SettingsPage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Jak se data dostanou k blízkým. Nahoře jediný stav a pod ním server a schránka, které ho tvoří; co většina lidí
 * nepotřebuje, je dole sbalené.
 */
@Composable
internal fun ConnectionSettings(sl: ServiceLocator) {
    var feedback by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var choosing by rememberSaveable { mutableStateOf<RelayPage?>(null) }
    val mode by sl.settings.networkModeFlow.collectAsStateWithLifecycle()
    val servers by produceState<List<RelayServer>?>(null) { withContext(Dispatchers.IO) { sl.settings.relayServersFlow }.collect { value = it } }
    val mailboxes by produceState<List<Mailbox>?>(null) { withContext(Dispatchers.IO) { sl.settings.mailboxesFlow }.collect { value = it } }
    val decided by io(tick) { sl.settings.rnsOnboardingCompleted }
    val state by io(listOf(tick, mode, servers)) { sl.relaySelection.state() }
    val serverUse = rememberEndpointUse { sl.bridge.relayUse() }
    val mailboxUse = rememberEndpointUse { sl.bridge.mailboxUse() }
    val tests = remember { mutableStateMapOf<String, NodeTestResult>() }
    val changed: (String?) -> Unit = { feedback = it; tick++ }

    // Kdo stránku otevřel, chce se připojit teď, ne až při dalším pokusu; rovnou se zkusí i schránka na vybraném serveru.
    LaunchedEffect(Unit) { withContext(Dispatchers.IO) { runCatchingCancellable { if (sl.connectNow()) sl.adoptMailbox() } } }

    SettingsPageColumn {
        val relay = state
        val active = servers?.filter { it.enabled }.orEmpty()
        val own = mailboxes?.filter { it.enabled }.orEmpty()
        DeliveryGuideLink(sl.settings)
        if (decided == false) {
            // Dokud uživatel nerozhodl, kam data posílat, je tu jen tahle otázka; zbytek stránky by odváděl pozornost.
            RelayChoiceCard(sl) { tick++ }
            NearbyHandoffCard(sl)
            return@SettingsPageColumn
        }
        if (relay != null && servers != null && mailboxes != null) {
            val health = RemoteHealth.of(
                relay,
                connected = serverUse.activeKey != null,
                waiting = active.all { it.key in serverUse.waitingKeys },
                failed = active.any { it.key in serverUse.failedKeys },
                mailboxReady = if (own.isEmpty()) null else mailboxUse.activeKey != null,
            )
            StatusCard(sl, health, active, own, serverUse, mailboxUse) { choosing = it }
        }
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }
        SyncCard(sl, mode) { feedback = it }
        relay?.current?.let { ShareConnectionCard(sl, it, own.firstOrNull()?.hash) }
        NearbyHandoffCard(sl)

        SettingsSection(stringResource(R.string.connection_more))
        ConnectionModeCard(sl, mode, relay?.current != null, changed)
        EndpointListsCard(sl, servers.orEmpty().size, mailboxes.orEmpty().size, serverUse, tests, changed)
        ContactServersCard(sl)
        MessagesCard(sl, mode, changed)
    }

    choosing?.let { page ->
        RelayChoiceDialog(sl, page) {
            choosing = null
            tick++
        }
    }
}

private class HealthTexts(val title: Int, val body: Int, val color: Color, val button: Int? = null, val opens: RelayPage? = null)

private fun RemoteHealth.texts(): HealthTexts = when (this) {
    RemoteHealth.OFF -> HealthTexts(R.string.remote_off, R.string.remote_off_body, SettingsWarn, R.string.relay_line_set_up, RelayPage.WHERE)
    RemoteHealth.WIFI_ONLY -> HealthTexts(R.string.remote_wifi, R.string.remote_wifi_body, SettingsAccent, R.string.relay_line_set_up, RelayPage.SOURCES)
    RemoteHealth.NO_SERVER -> HealthTexts(R.string.remote_no_server, R.string.remote_no_server_body, SettingsWarn, R.string.relay_line_set_up, RelayPage.SOURCES)
    RemoteHealth.CONNECTING -> HealthTexts(R.string.remote_connecting, R.string.remote_connecting_body, SettingsAccent)
    RemoteHealth.WAITING_FOR_NETWORK -> HealthTexts(R.string.remote_waiting, R.string.remote_waiting_body, SettingsWarn)
    RemoteHealth.SERVER_DOWN -> HealthTexts(R.string.remote_server_down, R.string.remote_server_down_body, SettingsWarn, R.string.relay_bar_pick, RelayPage.SOURCES)
    RemoteHealth.NO_MAILBOX -> HealthTexts(R.string.remote_no_mailbox, R.string.remote_no_mailbox_body, SettingsWarn, R.string.remote_find_mailbox, RelayPage.MAILBOX)
    RemoteHealth.MAILBOX_DOWN -> HealthTexts(R.string.remote_mailbox_down, R.string.remote_mailbox_down_body, SettingsWarn, R.string.mailbox_check_other, RelayPage.MAILBOX)
    RemoteHealth.WORKS -> HealthTexts(R.string.remote_works, R.string.remote_works_body, SettingsGood)
}

/** Funguje posílání? Když ne, co s tím; a z čeho se skládá: server a schránka. */
@Composable
private fun StatusCard(
    sl: ServiceLocator,
    health: RemoteHealth,
    servers: List<RelayServer>,
    mailboxes: List<Mailbox>,
    serverUse: EndpointUse,
    mailboxUse: EndpointUse,
    onOpen: (RelayPage) -> Unit,
) = SettingsCard {
    val texts = health.texts()
    Text(stringResource(texts.title), Modifier.semantics { heading() }, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = texts.color)
    Text(stringResource(texts.body), style = MaterialTheme.typography.bodyMedium, color = SettingsSoft)
    val page = texts.opens
    if (texts.button != null && page != null) Button({ onOpen(page) }, Modifier.fillMaxWidth()) { Text(stringResource(texts.button), fontWeight = FontWeight.Bold) }
    if (health in setOf(RemoteHealth.OFF, RemoteHealth.WIFI_ONLY, RemoteHealth.NO_SERVER)) return@SettingsCard

    val onServer = rememberServerMailboxes(sl).entries.associate { (server, hash) -> hash to server }
    val server = servers.firstOrNull { it.key == serverUse.activeKey } ?: servers.firstOrNull()
    val mailbox = mailboxes.firstOrNull { it.key == mailboxUse.activeKey } ?: mailboxes.firstOrNull()
    HorizontalDivider(color = Color(0xFF1E293B))
    PartRow(R.string.connection_server, server?.let { it.name ?: it.host }.orEmpty(), R.string.connection_server_note) { onOpen(RelayPage.SOURCES) }
    HorizontalDivider(color = Color(0xFF1E293B))
    PartRow(
        R.string.connection_mailbox,
        when {
            mailbox == null -> stringResource(R.string.connection_mailbox_missing)
            onServer[mailbox.hash] != null -> stringResource(R.string.connection_mailbox_on_server, onServer.getValue(mailbox.hash).substringBeforeLast(':'))
            else -> mailbox.label()
        },
        R.string.connection_mailbox_note,
        // Bez schránky ji nabízí tlačítko nahoře.
        onChange = if (health == RemoteHealth.NO_MAILBOX) null else ({ onOpen(RelayPage.MAILBOX) }),
    )
}

/** Jedna ze dvou částí připojení: co to je, která se používá, k čemu je a tlačítko na změnu. */
@Composable
private fun PartRow(title: Int, value: String, note: Int, onChange: (() -> Unit)?) = ContentWithActions(
    Modifier.fillMaxWidth(),
    actions = { onChange?.let { TextButton(it) { Text(stringResource(R.string.relay_line_change), fontWeight = FontWeight.Bold) } } },
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(stringResource(title), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = SettingsAccent)
        Text(value, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White)
        Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
    }
}

/** Kolik zpráv čeká a tlačítko, které je hned pošle a vyzvedne nové. */
@Composable
private fun SyncCard(sl: ServiceLocator, mode: app.pulse4.android.data.NetworkMode, onResult: (String) -> Unit) = SettingsCard(stringResource(R.string.ui_cekajici_zpravy), artwork = CardArt.Sync) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    val rows = rememberOutbox(sl)
    val waiting = rows.count { it.deliveryState() in WAITING_IN_PHONE }
    val stored = rows.count { it.deliveryState() == DeliveryState.STORED_IN_PROPAGATION }
    Text(
        when {
            waiting == 0 && stored == 0 -> stringResource(R.string.connection_nothing_waits)
            stored == 0 -> tr("V telefonu čeká na odeslání: $waiting", "Waiting on the phone to be sent: $waiting")
            waiting == 0 -> tr("Ve schránkách blízkých čeká na vyzvednutí: $stored", "Waiting in other people's mailboxes: $stored")
            else -> tr(
                "V telefonu čeká na odeslání: $waiting. Ve schránkách blízkých čeká na vyzvednutí: $stored.",
                "Waiting on the phone to be sent: $waiting. Waiting in other people's mailboxes: $stored.",
            )
        },
        style = MaterialTheme.typography.bodyMedium,
        color = SettingsSoft,
    )
    OutlinedButton(
        enabled = !running,
        onClick = {
            running = true
            scope.launch {
                onResult(syncWithCircle(sl, mode, forceResendAll = false))
                running = false
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) {
        Text(if (running) tr("Synchronizuji s kruhem…", "Syncing with the circle…") else tr("Synchronizovat s kruhem hned teď", "Sync with the circle right now"), textAlign = TextAlign.Center)
    }
    ButtonNote(stringResource(R.string.note_sync_now))
}

/** QR kód se serverem i schránkou: kdo ho načte, nemusí nic vybírat a má stejné připojení. */
@Composable
private fun ShareConnectionCard(sl: ServiceLocator, server: app.pulse4.sync.RelayAddress, ownMailbox: String?) {
    var open by rememberSaveable { mutableStateOf(false) }
    val onServers = rememberServerMailboxes(sl)
    SettingsCard(stringResource(R.string.connection_share_title), artwork = CardArt.Key) {
        Text(stringResource(R.string.connection_share_body), style = MaterialTheme.typography.bodyMedium, color = SettingsSoft)
        OutlinedButton({ open = true }, Modifier.fillMaxWidth()) { Text(stringResource(R.string.connection_share_button)) }
    }
    if (open) RnsQrShareDialog(
        nodeName = server.host,
        host = server.host,
        port = server.port,
        // Schránka na tomhle serveru má přednost: k té se dostane každý, kdo ho používá.
        propagationNode = onServers[server.toString().lowercase()] ?: ownMailbox.orEmpty(),
        onDismiss = { open = false },
    )
}

/** Práce na pozadí a uspávání nepoužívané aplikace (revize I-04, G-08, G-09, G-V03). */
@Composable
internal fun BackgroundSettings(sl: ServiceLocator, onOpen: (SettingsPage) -> Unit) {
    var feedback by remember { mutableStateOf<String?>(null) }
    SettingsPageColumn {
        BackgroundWorkCard(sl, onOpen) { feedback = it }
        SettingsNotice(feedback) { feedback = null }
    }
}
