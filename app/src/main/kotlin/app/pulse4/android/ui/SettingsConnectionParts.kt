
package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.reticulum.ReticulumBridge.EndpointUse
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.tr
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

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
                    " (není vybraný propojovací server a na místní Wi-Fi nikdo není — vyberte ho v Nastavení → Připojení)",
                    " (no relay server is selected and nobody is on the local Wi-Fi — choose one in Settings → Connection)",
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

/** Tlačítka k používanému serveru (výběr, sdílení, načtení, zkouška) a výsledek poslední zkoušky. */
@Composable
internal fun RelayConnectionActions(
    sl: ServiceLocator,
    scope: CoroutineScope,
    host: String,
    port: String,
    use: EndpointUse,
    testResults: MutableMap<String, app.pulse4.android.reticulum.NodeTestResult>,
    testingNodeKey: String?,
    onTestingNodeKey: (String?) -> Unit,
    onPick: () -> Unit,
    onShare: () -> Unit,
    onImport: () -> Unit,
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        WithNote(stringResource(R.string.note_server_pick)) {
            OutlinedButton(onClick = onPick) { Text(stringResource(R.string.relay_settings_pick)) }
        }
        WithNote(stringResource(R.string.note_server_share)) {
            OutlinedButton(onClick = onShare, enabled = host.isNotBlank()) { Text(stringResource(R.string.ui_sdilet_pripojeni)) }
        }
        WithNote(stringResource(R.string.note_server_import)) {
            OutlinedButton(onClick = onImport) { Text(stringResource(R.string.ui_nacist_qr_kod)) }
        }
        if (host.isNotBlank()) {
            val activePortInt = port.toIntOrNull() ?: 4242
            val key = "$host:$activePortInt"
            WithNote(stringResource(R.string.note_server_test)) {
                OutlinedButton(
                    enabled = testingNodeKey != key,
                    onClick = {
                        onTestingNodeKey(key)
                        scope.launch(Dispatchers.IO) {
                            testServer(sl, host, activePortInt, testResults)
                            onTestingNodeKey(null)
                        }
                    }
                ) {
                    Text(if (testingNodeKey == key) tr("Testuji…", "Testing…") else tr("Test serveru", "Test server"))
                }
            }
        }
    }

    if (host.isNotBlank()) {
        val activePortInt = port.toIntOrNull() ?: 4242
        val res = testResults["$host:$activePortInt"]
        // Úspěch je vidět ve stavu serveru; tady jen důvod neúspěchu, dokud se telefon nepřipojí.
        if (res?.reachable == false && use.activeKey == null) {
            Text(
                tr("✕ Server neodpověděl: ${res.detail}", "✕ The server did not respond: ${res.detail}"),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFF87171),
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}
