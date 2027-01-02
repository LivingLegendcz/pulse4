package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.NodeTestResult
import app.pulse4.android.reticulum.ReticulumBridge.EndpointUse
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.DeliveryState
import app.pulse4.ui.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal val WAITING_IN_PHONE = setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT)

internal fun OutboxRow.deliveryState(): DeliveryState? = runCatchingCancellable { DeliveryState.valueOf(state) }.getOrNull()

@Composable
internal fun rememberOutbox(sl: ServiceLocator): List<OutboxRow> {
    val rows by remember(sl) { sl.db.outbox().recent() }.collectAsStateWithLifecycle(emptyList())
    return rows
}

internal fun Mailbox.label(): String = name ?: "${hash.take(8)}…${hash.takeLast(8)}"

/** Ruční výměna s kruhem; vrací větu o výsledku. */
internal suspend fun syncWithCircle(sl: ServiceLocator, mode: NetworkMode, forceResendAll: Boolean): String =
    withContext(Dispatchers.IO) { runCatchingCancellable { sl.syncCircleNow(forceResendAll) } }.fold(
        onSuccess = { formatCircleSyncFeedback(it, mode, forceResendAll) },
        onFailure = {
            val why = it.message ?: it.javaClass.simpleName
            tr("Synchronizace s kruhem selhala: $why", "Sync with the circle failed: $why")
        },
    )

private fun NetworkMode.title(): Int? = when (this) {
    NetworkMode.AUTO -> R.string.connection_mode_auto
    NetworkMode.LOCAL_ONLY -> R.string.connection_mode_wifi
    NetworkMode.OWN_NODE -> R.string.connection_mode_server
    NetworkMode.MANUAL -> null
}

/** Kudy smí telefon posílat; výchozí „Automaticky“ vyhovuje skoro každému. */
@Composable
internal fun ConnectionModeCard(sl: ServiceLocator, mode: NetworkMode, hasServer: Boolean, onChanged: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    SettingsExpandableCard(stringResource(R.string.connection_mode_title), stringResource(mode.title() ?: R.string.remote_off), artwork = CardArt.Link) {
        Column(Modifier.selectableGroup()) {
            for (option in listOf(NetworkMode.AUTO, NetworkMode.LOCAL_ONLY, NetworkMode.OWN_NODE)) {
                val title = stringResource(option.title()!!)
                val body = when (option) {
                    NetworkMode.LOCAL_ONLY -> R.string.connection_mode_wifi_body
                    NetworkMode.OWN_NODE -> R.string.connection_mode_server_body
                    else -> if (hasServer) R.string.relay_mode_auto else R.string.relay_mode_auto_no_relay
                }
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp).selectable(mode == option, role = Role.RadioButton) {
                        scope.launch {
                            val message = withContext(Dispatchers.IO) {
                                sl.settings.networkMode = option
                                runCatchingCancellable { sl.applyConnection() }
                                connectionModeFeedback(title, option, sl.settings.gatewayHost)
                            }
                            onChanged(message)
                        }
                    },
                ) {
                    RadioButton(mode == option, onClick = null, modifier = Modifier.padding(top = 2.dp, end = 10.dp))
                    Column(Modifier.weight(1f)) {
                        CardTitle(title)
                        ButtonNote(stringResource(body))
                    }
                }
            }
        }
    }
}

/** Uložené servery a schránky v pořadí, v jakém se zkoušejí: zálohy, omezení na síť, zkouška a odebrání. */
@Composable
internal fun EndpointListsCard(sl: ServiceLocator, servers: Int, mailboxes: Int, use: EndpointUse, tests: MutableMap<String, NodeTestResult>, onChanged: (String?) -> Unit) =
    SettingsExpandableCard(
        stringResource(R.string.connection_lists_title),
        tr("Servery: $servers, schránky: $mailboxes", "Servers: $servers, mailboxes: $mailboxes"),
        artwork = CardArt.Storage,
    ) {
        ButtonNote(stringResource(R.string.connection_lists_note))
        CardTitle(stringResource(R.string.connection_servers))
        RelayServerList(sl, use, tests, onChanged)
        CardTitle(stringResource(R.string.connection_mailboxes))
        MailboxList(sl, onChanged)
    }

/** Jednotlivé zprávy, opětovné odeslání všeho a adresa tohoto telefonu. */
@Composable
internal fun MessagesCard(sl: ServiceLocator, mode: NetworkMode, onChanged: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val rows = rememberOutbox(sl)
    val self by io(Unit) { sl.bridge.ensureStarted() }
    var resending by remember { mutableStateOf(false) }
    val done = rows.filter { it.deliveryState() == DeliveryState.ACKED }
    SettingsExpandableCard(stringResource(R.string.connection_messages_title), stringResource(R.string.connection_messages_body), artwork = CardArt.Mail) {
        MessageGroup(R.string.ui_v_telefonu_ceka_predano_siti, rows.filter { it.deliveryState() in WAITING_IN_PHONE }, SettingsWarn)
        MessageGroup(R.string.ui_na_nodu_ceka_na_vyzvednuti, rows.filter { it.deliveryState() == DeliveryState.STORED_IN_PROPAGATION }, SettingsAccent)
        MessageGroup(R.string.connection_messages_done, done, SettingsGood)
        if (done.isNotEmpty()) WithNote(stringResource(R.string.note_clear_delivered)) {
            OutlinedButton({
                scope.launch {
                    val removed = withContext(Dispatchers.IO) { sl.shareService.clearAckedOutbox() }
                    onChanged(tr("Vyčištěno $removed vyzvednutých zpráv.", "Cleared picked up messages: $removed."))
                }
            }) { Text(stringResource(R.string.ui_vycistit_vyzvednute)) }
        }
        WithNote(stringResource(R.string.note_resend_all)) {
            OutlinedButton(
                enabled = !resending,
                onClick = {
                    resending = true
                    scope.launch {
                        onChanged(syncWithCircle(sl, mode, forceResendAll = true))
                        resending = false
                    }
                },
            ) {
                Text(if (resending) tr("Znovu odesílám do kruhu…", "Sending to the circle again…") else tr("Znovu odeslat vše do kruhu", "Send everything to the circle again"))
            }
        }
        CardTitle(stringResource(R.string.ui_moje_adresa_pro_prijem_dat))
        Text(self?.deliveryHash ?: tr("Načítání…", "Loading…"), style = MaterialTheme.typography.bodySmall, fontFamily = JetBrainsMonoFamily, color = SettingsAccent)
        TextButton({
            self?.deliveryHash?.let {
                copyPlainText(context, it)
                onChanged(tr("Adresa je zkopírovaná.", "The address is copied."))
            }
        }) { Text(stringResource(R.string.ui_kopirovat)) }
    }
}

/** Nejvýš deset zpráv ve stejném stavu; prázdná skupina se nekreslí. */
@Composable
private fun MessageGroup(title: Int, rows: List<OutboxRow>, color: Color) {
    if (rows.isEmpty()) return
    Text("${stringResource(title)} ${rows.size}", style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = color)
    rows.take(MESSAGES_SHOWN).forEach { row ->
        val line = Status.outboxLine(row.kind, "${row.objectType}/${row.objectId}", row.recipient, DeliveryState.valueOf(row.state), row.attempts, row.lastError)
        Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
            Text(line.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold, color = Color.White)
            Text(listOfNotNull(line.state, line.detail).joinToString(" · "), style = MaterialTheme.typography.labelSmall, color = SettingsMuted)
        }
    }
}

private const val MESSAGES_SHOWN = 10

internal fun formatCircleSyncFeedback(
    res: app.pulse4.android.di.CircleSyncSummary,
    mode: NetworkMode,
    forceResendAll: Boolean,
): String {
    val prefix = if (forceResendAll) tr("Znovuodeslání do kruhu", "Sending to the circle again") else tr("Synchronizace s kruhem", "Sync with the circle")
    val parts = mutableListOf<String>()
    if (res.enqueued > 0) parts += tr("zařazeno ${res.enqueued}", "queued ${res.enqueued}")
    if (res.sent > 0) parts += tr("odesláno ${res.sent}", "sent ${res.sent}")
    if (res.received > 0) parts += tr("přijato ${res.received}", "received ${res.received}")
    if (res.pendingLocal > 0) parts += tr("čeká v telefonu ${res.pendingLocal}", "waiting on the phone ${res.pendingLocal}")
    if (res.storedOnNode > 0) parts += tr("ve schránce ${res.storedOnNode}", "in the mailbox ${res.storedOnNode}")

    val offlineHint = when {
        mode == NetworkMode.LOCAL_ONLY && res.localPeersCount == 0 && res.pendingLocal > 0 ->
            tr(" (na místní Wi-Fi nebyl nalezen žádný spárovaný telefon)", " (no paired phone was found on the local Wi-Fi)")
        mode == NetworkMode.OWN_NODE && !res.gatewayOnline -> ownNodeOfflineHint(res)
        mode != NetworkMode.LOCAL_ONLY && !res.gatewayOnline && res.localPeersCount == 0 ->
            if (res.gatewayConfigured) {
                tr(
                    " (propojovací server neodpovídá a na místní Wi-Fi nikdo není — zkontrolujte připojení)",
                    " (the relay server does not respond and nobody is on the local Wi-Fi — check your connection)",
                )
            } else {
                tr(
                    " (není vybraný propojovací server a na místní Wi-Fi nikdo není — vyberte ho nahoře tlačítkem Nastavit na dálku)",
                    " (no relay server is selected and nobody is on the local Wi-Fi — choose one with the button above)",
                )
            }
        else -> directDeliveryHint(res, mode)
    }

    if (parts.isNotEmpty()) {
        return tr("$prefix dokončena: ${parts.joinToString(" · ")}.$offlineHint", "$prefix finished: ${parts.joinToString(" · ")}.$offlineHint")
    }
    return when {
        offlineHint.isNotEmpty() -> tr("$prefix: nic nebylo přeneseno.$offlineHint", "$prefix: nothing was transferred.$offlineHint")
        !res.hasActiveGrants -> tr(
            "$prefix dokončena: nemáte zapnuté žádné aktivní sdílení pro kruh nebo kontakty.",
            "$prefix finished: you have no active sharing for a circle or contacts.",
        )
        forceResendAll -> tr("$prefix dokončena: ve sdíleném období nejsou žádná data k odeslání.", "$prefix finished: there is no data to send in the shared period.")
        else -> tr(
            "$prefix dokončena: vše je aktuální (žádné nové změny k odeslání ani k vyzvednutí).",
            "$prefix finished: everything is up to date (no new changes to send or pick up).",
        )
    }
}
