package app.pulse4.android.ui

import android.content.res.Resources
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Delete
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ConnectionLists
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.NetworkRestriction
import app.pulse4.android.data.PreferredEndpoint
import app.pulse4.android.data.RelayServer
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.NodeTestResult
import app.pulse4.android.reticulum.ReticulumBridge.EndpointUse
import app.pulse4.domain.runCatchingCancellable
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Co udělat s položkou seznamu. */
internal sealed interface EndpointAction {
    data class Move(val by: Int) : EndpointAction
    data class Restrict(val network: NetworkRestriction) : EndpointAction
    data class Enable(val enabled: Boolean) : EndpointAction
    data object Remove : EndpointAction
    data object Test : EndpointAction
}

internal enum class EndpointStatus(val label: Int, val color: Color) {
    IN_USE(R.string.connection_status_in_use, Color(0xFF10B981)),
    FAILED(R.string.connection_status_failed, Color(0xFFF59E0B)),
    READY(R.string.connection_status_ready, Color(0xFF94A3B8)),
    OFF(R.string.connection_status_off, Color(0xFF94A3B8)),
}

internal fun endpointStatus(item: PreferredEndpoint, use: EndpointUse): EndpointStatus = when {
    !item.enabled -> EndpointStatus.OFF
    item.key == use.activeKey -> EndpointStatus.IN_USE
    item.key in use.failedKeys -> EndpointStatus.FAILED
    else -> EndpointStatus.READY
}

internal fun networkRestrictionLabel(network: NetworkRestriction): Int = when (network) {
    NetworkRestriction.ANY -> R.string.connection_network_any
    NetworkRestriction.WIFI_ONLY -> R.string.connection_network_wifi
    NetworkRestriction.CELLULAR_ONLY -> R.string.connection_network_cellular
}

/** Použije [action] na položku [item]; `copy` je v každém typu zvlášť, proto [restrict] a [enable]. */
internal fun <T : PreferredEndpoint> applyEndpointAction(
    items: List<T>,
    item: T,
    action: EndpointAction,
    restrict: (T, NetworkRestriction) -> T,
    enable: (T, Boolean) -> T,
): List<T> = when (action) {
    is EndpointAction.Move -> ConnectionLists.move(items, item.key, action.by)
    is EndpointAction.Restrict -> items.map { if (it.key == item.key) restrict(it, action.network) else it }
    is EndpointAction.Enable -> items.map { if (it.key == item.key) enable(it, action.enabled) else it }
    EndpointAction.Remove -> items.filter { it.key != item.key }
    EndpointAction.Test -> items
}

/** Propojovací servery v pořadí, v jakém se zkoušejí. Bez vlastního nadpisu a přidávání, ty patří obrazovce. */
@Composable
internal fun RelayServerList(
    sl: ServiceLocator,
    testResults: MutableMap<String, NodeTestResult>,
    onChanged: (String?) -> Unit,
) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var testing by remember { mutableStateOf<String?>(null) }
    // Odebrání serveru, přes který si uživatel s někým posílá, se nejdřív potvrdí.
    var leaving by remember { mutableStateOf<LeavingServer?>(null) }
    val items by produceState<List<RelayServer>?>(null) {
        withContext(Dispatchers.IO) { sl.settings.relayServersFlow }.collect { value = it }
    }
    EndpointList(
        items = items,
        use = rememberEndpointUse { sl.bridge.relayUse() },
        emptyText = R.string.connection_relays_empty,
        title = { it.name ?: "${it.host}:${it.port}" },
        subtitle = { item -> item.name?.let { "${item.host}:${item.port}" } },
        testResult = { testResults["${it.host}:${it.port}"] },
        testingKey = testing,
        onAction = { item, action ->
            fun run(confirmed: Boolean): Job = scope.launch(Dispatchers.IO) {
                val names = if (!confirmed && action.turnsOff()) contactNamesOn(sl, item.key) else emptyList()
                if (names.isNotEmpty()) {
                    leaving = LeavingServer(names) { run(confirmed = true) }
                } else if (action == EndpointAction.Test) {
                    testing = item.key
                    val result = sl.bridge.testNodeConnection(item.host, item.port)
                    withContext(Dispatchers.Main) { testResults["${item.host}:${item.port}"] = result }
                    testing = null
                } else {
                    sl.settings.updateRelayServers { list ->
                        applyEndpointAction(list, item, action, { i, n -> i.copy(network = n) }, { i, e -> i.copy(enabled = e) })
                    }
                    val anyLeft = sl.settings.relayServers.any { it.enabled }
                    // H2-07: zapnutý server se musí opravdu použít a bez serveru nemá režim „vlastní server“ smysl.
                    if (action == EndpointAction.Enable(true)) sl.settings.networkMode = modeAfterChoosingNode(sl.settings.networkMode)
                    if (!anyLeft && action.turnsOff()) sl.settings.networkMode = modeAfterRemovingLastNode(sl.settings.networkMode)
                    if (anyLeft && sl.settings.networkMode != NetworkMode.LOCAL_ONLY) sl.settings.rnsOnboardingCompleted = true
                    applyLists(sl, onChanged, removedText(resources, action, R.string.connection_relay_removed))
                }
            }
            run(confirmed = false)
        },
    )
    leaving?.let { LeavingServerDialog(it) { leaving = null } }
}

/** Vlastní schránky v pořadí, v jakém se používají. */
@Composable
internal fun MailboxList(sl: ServiceLocator, onChanged: (String?) -> Unit) {
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val items by produceState<List<Mailbox>?>(null) {
        withContext(Dispatchers.IO) { sl.settings.mailboxesFlow }.collect { value = it }
    }
    EndpointList(
        items = items,
        use = rememberEndpointUse { sl.bridge.mailboxUse() },
        emptyText = R.string.connection_mailboxes_empty,
        title = { it.name ?: "${it.hash.take(8)}…${it.hash.takeLast(8)}" },
        subtitle = { null },
        onAction = { item, action ->
            scope.launch(Dispatchers.IO) {
                sl.settings.updateMailboxes { list ->
                    applyEndpointAction(list, item, action, { i, n -> i.copy(network = n) }, { i, e -> i.copy(enabled = e) })
                }
                applyLists(sl, onChanged, removedText(resources, action, R.string.connection_mailbox_removed))
            }
        },
    )
}

private fun EndpointAction.turnsOff(): Boolean = this == EndpointAction.Remove || this == EndpointAction.Enable(false)

private fun removedText(resources: Resources, action: EndpointAction, text: Int): String? =
    if (action == EndpointAction.Remove) resources.getString(text) else null

private suspend fun applyLists(sl: ServiceLocator, onChanged: (String?) -> Unit, message: String?) {
    runCatchingCancellable { sl.applyConnection() }
    withContext(Dispatchers.Main) { onChanged(message) }
}

/** Stav spojení se mění i bez zásahu uživatele, proto se po dobu zobrazení občas přečte znovu. */
@Composable
private fun rememberEndpointUse(read: () -> EndpointUse): EndpointUse {
    val use by produceState(EndpointUse(null, emptySet())) {
        while (true) {
            value = withContext(Dispatchers.IO) { runCatchingCancellable(read).getOrDefault(value) }
            delay(USE_REFRESH_MS)
        }
    }
    return use
}

@Composable
private fun <T : PreferredEndpoint> EndpointList(
    items: List<T>?,
    use: EndpointUse,
    emptyText: Int,
    title: (T) -> String,
    subtitle: (T) -> String?,
    onAction: (T, EndpointAction) -> Unit,
    testResult: ((T) -> NodeTestResult?)? = null,
    testingKey: String? = null,
) {
    if (items == null) return
    if (items.isEmpty()) {
        Text(stringResource(emptyText), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        return
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (items.size > 1) {
            Text(stringResource(R.string.connection_order_hint), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
        }
        items.forEachIndexed { index, item ->
            key(item.key) {
                EndpointCard(
                    position = index + 1,
                    count = items.size,
                    item = item,
                    status = endpointStatus(item, use),
                    title = title(item),
                    subtitle = subtitle(item),
                    test = testResult?.invoke(item),
                    onTest = if (testResult == null) null else ({ onAction(item, EndpointAction.Test) }),
                    testing = testingKey == item.key,
                    onAction = { onAction(item, it) },
                )
            }
        }
    }
}

@Composable
private fun EndpointCard(
    position: Int,
    count: Int,
    item: PreferredEndpoint,
    status: EndpointStatus,
    title: String,
    subtitle: String?,
    test: NodeTestResult?,
    onTest: (() -> Unit)?,
    testing: Boolean,
    onAction: (EndpointAction) -> Unit,
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, if (status == EndpointStatus.IN_USE) status.color.copy(alpha = 0.65f) else Color(0xFF1E293B)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1524)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(start = 12.dp, end = 6.dp, top = 8.dp, bottom = 4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("$position.", style = MaterialTheme.typography.titleSmall, color = Color(0xFF94A3B8))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    subtitle?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8)) }
                    Text(stringResource(status.label), style = MaterialTheme.typography.labelSmall, color = status.color)
                    test?.let { TestResultText(it) }
                }
                val switchLabel = stringResource(R.string.connection_enable, title)
                Switch(
                    checked = item.enabled,
                    onCheckedChange = { onAction(EndpointAction.Enable(it)) },
                    modifier = Modifier.semantics { contentDescription = switchLabel },
                )
            }
            // Na běžnou šířku telefonu se všechno do jednoho řádku nevejde; posunutí a smazání pak přejdou na další.
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    NetworkMenu(item.network) { onAction(EndpointAction.Restrict(it)) }
                    if (onTest != null) {
                        TextButton(enabled = !testing, onClick = onTest) {
                            Text(if (testing) "…" else stringResource(R.string.connection_test), maxLines = 1, softWrap = false)
                        }
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(enabled = position > 1, onClick = { onAction(EndpointAction.Move(-1)) }) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = stringResource(R.string.connection_move_up, title))
                    }
                    IconButton(enabled = position < count, onClick = { onAction(EndpointAction.Move(1)) }) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = stringResource(R.string.connection_move_down, title))
                    }
                    IconButton(onClick = { onAction(EndpointAction.Remove) }) {
                        Icon(
                            Icons.Outlined.Delete,
                            contentDescription = stringResource(R.string.connection_remove, title),
                            tint = MaterialTheme.colorScheme.error,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TestResultText(result: NodeTestResult) {
    Text(
        if (result.reachable) stringResource(R.string.connection_test_ok, result.latencyMs) else stringResource(R.string.connection_test_failed),
        style = MaterialTheme.typography.labelSmall,
        color = if (result.reachable) Color(0xFF10B981) else Color(0xFFF87171),
    )
}

@Composable
private fun NetworkMenu(selected: NetworkRestriction, onSelect: (NetworkRestriction) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        TextButton(onClick = { open = true }) {
            Text(stringResource(networkRestrictionLabel(selected)), maxLines = 1, softWrap = false)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            NetworkRestriction.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(stringResource(networkRestrictionLabel(option))) },
                    onClick = {
                        open = false
                        if (option != selected) onSelect(option)
                    },
                )
            }
        }
    }
}

private const val USE_REFRESH_MS = 2_000L
