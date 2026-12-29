package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ConnectionLists
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.DeliveryState
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.Status
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Jak se data dostanou k blízkým: způsob připojení, propojovací server, čekající zprávy a předání zblízka. */
@Composable
internal fun ConnectionSettings(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val outbox by remember(sl) { sl.db.outbox().recent() }.collectAsStateWithLifecycle(emptyList())
    var tick by remember { mutableStateOf(0) }
    var feedback by remember { mutableStateOf<String?>(null) }
    var showAdvancedP2p by remember { mutableStateOf(false) }
    var showOnboarding by remember { mutableStateOf(false) }
    var showRelayChoice by rememberSaveable { mutableStateOf(false) }
    var showQrShare by remember { mutableStateOf(false) }
    var showQrImport by remember { mutableStateOf(false) }
    val nodeTestResults = remember { mutableStateMapOf<String, app.pulse4.android.reticulum.NodeTestResult>() }
    var testingNodeKey by remember { mutableStateOf<String?>(null) }
    var syncingCircle by remember { mutableStateOf(false) }
    var resendingAllCircle by remember { mutableStateOf(false) }

    val netData by io(tick) {
        listOf(
            sl.settings.networkMode.name,
            sl.settings.gatewayHost,
            sl.settings.gatewayPort.toString(),
            sl.settings.propagationNode,
            sl.settings.relayServers.size.toString(),
            sl.settings.rnsOnboardingCompleted.toString(),
            sl.settings.rnsAdvancedMode.toString(),
        )
    }
    val myInfo by io(tick) {
        sl.bridge.ensureStarted()
    }

    var mode by remember(netData) {
        mutableStateOf(netData?.getOrNull(0)?.let { runCatchingCancellable { NetworkMode.valueOf(it) }.getOrNull() } ?: NetworkMode.AUTO)
    }
    var host by remember(netData) { mutableStateOf(netData?.getOrNull(1) ?: "") }
    var port by remember(netData) { mutableStateOf(netData?.getOrNull(2) ?: "4242") }
    val propagationNode = netData?.getOrNull(3) ?: ""
    var newMailbox by remember { mutableStateOf("") }
    val relayCount = netData?.getOrNull(4)?.toIntOrNull() ?: 0
    val resources = LocalResources.current
    val onboardingCompleted = netData?.getOrNull(5)?.toBooleanStrictOrNull() ?: true
    var advancedMode by remember(netData) {
        mutableStateOf(netData?.getOrNull(6)?.toBooleanStrictOrNull() ?: false)
    }
    var newNodeHost by remember { mutableStateOf("") }
    var newNodePort by remember { mutableStateOf("4242") }

    SettingsPageColumn {
        // Dokud uživatel nerozhodl, kam data posílat, je tu jen tahle otázka; podrobná volba by se ptala na totéž.
        if (!onboardingCompleted || showOnboarding) {
            RelayChoiceCard(sl) {
                showOnboarding = false
                tick++
            }
        } else SettingsCard(stringResource(R.string.connection_mode_title)) {
            Text(stringResource(R.string.ui_vyberte_jak_si_vas_uzel_vymenuje),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFFCBD5E1)
            )
            val modesInfo = listOf(
                Triple(
                    NetworkMode.AUTO,
                    "Automaticky (Doporučeno)",
                    stringResource(if (host.isBlank()) R.string.relay_mode_auto_no_relay else R.string.relay_mode_auto)
                ),
                Triple(
                    NetworkMode.LOCAL_ONLY,
                    "Pouze doma na stejné Wi-Fi",
                    "Data nikdy neopustí vaši domácí Wi-Fi síť. Funguje zcela bez internetu."
                ),
                Triple(
                    NetworkMode.OWN_NODE,
                    "Jen přes můj server",
                    "Jen přes propojovací server, který si sami vyberete nebo přidáte. Telefony na stejné Wi-Fi se přímo nehledají."
                )
            )

            modesInfo.forEach { (m, title, desc) ->
                val selected = mode == m
                Card(
                    shape = RoundedCornerShape(14.dp),
                    border = BorderStroke(1.dp, if (selected) Color(0xFF38BDF8) else Color(0xFF1E293B)),
                    colors = CardDefaults.cardColors(
                        containerColor = if (selected) Color(0xFF0F2942) else Color(0xFF0E1524)
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .selectable(selected, role = Role.RadioButton) {
                            mode = m
                            scope.launch(Dispatchers.IO) {
                                sl.settings.networkMode = m
                                runCatchingCancellable { sl.bridge.applyPropagationNode() }
                                feedback = connectionModeFeedback(title, m, sl.settings.gatewayHost)
                                tick++
                            }
                        }
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                            Text(desc, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                        }
                        Text(
                            if (selected) "Vybráno" else "Vybrat",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            fontWeight = FontWeight.Bold,
                            color = if (selected) Color(0xFF38BDF8) else MutedText,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(start = 8.dp)
                        )
                    }
                }
            }

            Button(
                enabled = !syncingCircle && !resendingAllCircle,
                onClick = {
                    syncingCircle = true
                    feedback = "Synchronizuji s kruhem (odesílám čekající zprávy a vybírám schránku)…"
                    scope.launch {
                        val res = withContext(Dispatchers.IO) {
                            runCatchingCancellable { sl.syncCircleNow(forceResendAll = false) }
                        }
                        syncingCircle = false
                        feedback = res.fold(
                            onSuccess = { formatCircleSyncFeedback(it, mode, forceResendAll = false) },
                            onFailure = { "Synchronizace s kruhem selhala: ${it.message ?: it.javaClass.simpleName}" },
                        )
                        tick++
                    }
                },
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(if (syncingCircle) "Synchronizuji s kruhem…" else "Synchronizovat s kruhem hned teď")
            }
            ButtonNote(stringResource(R.string.note_sync_now))
            if (advancedMode) {
                Spacer(Modifier.height(6.dp))
                OutlinedButton(
                    enabled = !syncingCircle && !resendingAllCircle,
                    onClick = {
                        resendingAllCircle = true
                        feedback = "Připravuji a znovu odesílám sdílená data do kruhu…"
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                runCatchingCancellable { sl.syncCircleNow(forceResendAll = true) }
                            }
                            resendingAllCircle = false
                            feedback = res.fold(
                                onSuccess = { formatCircleSyncFeedback(it, mode, forceResendAll = true) },
                                onFailure = { "Znovuodeslání do kruhu selhalo: ${it.message ?: it.javaClass.simpleName}" },
                            )
                            tick++
                        }
                    },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(if (resendingAllCircle) "Znovu odesílám do kruhu…" else "Znovu odeslat vše do kruhu")
                }
                ButtonNote(stringResource(R.string.note_resend_all))
            }
        }

        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }

        if (!advancedMode) {
            // ─── BĚŽNÝ REŽIM ───
            // H2-07: vlastní uzel bez vybraného uzlu není „místní Wi-Fi“ (ta se v tom režimu nepoužívá).
            val ownNodeMissing = mode == NetworkMode.OWN_NODE && host.isBlank()
            val activeNodeText = if (ownNodeMissing) {
                stringResource(R.string.ui_net_zadny_uzel_neni_vybran)
            } else if (mode == NetworkMode.LOCAL_ONLY || host.isBlank()) {
                "Pouze místní Wi-Fi"
            } else {
                "$host:$port"
            }
            val statusBadge = when {
                ownNodeMissing -> stringResource(R.string.ui_net_bez_uzlu)
                mode == NetworkMode.LOCAL_ONLY || host.isBlank() -> "Lokální Wi-Fi"
                sl.bridge.isGatewayOnline -> "Připojeno"
                else -> "Nepřipojeno"
            }
            val statusColor = when (statusBadge) {
                "Připojeno" -> Color(0xFF10B981)
                "Lokální Wi-Fi" -> Color(0xFF38BDF8)
                else -> Color(0xFFF59E0B)
            }

            SettingsCard(stringResource(R.string.ui_pripojovaci_uzel)) {
                Text(statusBadge, style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = statusColor)

                Text(
                    activeNodeText,
                    style = MaterialTheme.typography.bodyMedium,
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Bold,
                    color = Color.White
                )

                Text(
                    "Schránka pro zprávy: ${if (propagationNode.isBlank()) "Nenastaveno" else "Aktivní"}",
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )

                RelayConnectionActions(
                    sl = sl,
                    scope = scope,
                    host = host,
                    port = port,
                    testResults = nodeTestResults,
                    testingNodeKey = testingNodeKey,
                    onTestingNodeKey = { testingNodeKey = it },
                    onPick = { showRelayChoice = true },
                    onShare = { showQrShare = true },
                    onImport = { showQrImport = true },
                )

                // Pořadí a stav záložních serverů; jediný server už popisuje text nahoře.
                if (relayCount > 1) {
                    RelayServerList(
                        sl = sl,
                        testResults = nodeTestResults,
                        onChanged = { message ->
                            feedback = message
                            tick++
                        },
                    )
                }
            }

            val localQueueCount = outbox.count {
                val st = runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull()
                st == DeliveryState.QUEUED || st == DeliveryState.HANDED_TO_TRANSPORT
            }
            val storedOnNodeCount = outbox.count {
                runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull() == DeliveryState.STORED_IN_PROPAGATION
            }
            val deliveredCount = outbox.count {
                runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull() == DeliveryState.ACKED
            }

            SettingsCard(stringResource(R.string.ui_cekajici_zpravy)) {
                Text("V telefonu (čeká na spojení): $localQueueCount", style = MaterialTheme.typography.bodySmall, color = Color.White)
                Text("Ve schránce (čeká na vyzvednutí): $storedOnNodeCount", style = MaterialTheme.typography.bodySmall, color = Color(0xFF38BDF8))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "Vyzvednuto a potvrzeno: $deliveredCount",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF10B981),
                        modifier = Modifier.weight(1f)
                    )
                    if (deliveredCount > 0) {
                        TextButton(
                            onClick = {
                                scope.launch {
                                    val removed = withContext(Dispatchers.IO) { sl.shareService.clearAckedOutbox() }
                                    feedback = if (removed > 0) "Vyčištěno $removed vyzvednutých zpráv." else "Žádné vyzvednuté zprávy k vyčištění."
                                }
                            }
                        ) {
                            Text(stringResource(R.string.ui_vycistit_vyzvednute), fontSize = 11.sp)
                        }
                    }
                }
                if (deliveredCount > 0) ButtonNote(stringResource(R.string.note_clear_delivered))

                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.ui_moje_sitova_identita),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF94A3B8),
                    letterSpacing = 0.8.sp
                )
                Text(
                    myInfo?.let { app.pulse4.sync.Pairing.fingerprint(it.publicKeyB64) } ?: "Načítání…",
                    style = MaterialTheme.typography.bodySmall,
                    fontFamily = JetBrainsMonoFamily,
                    color = Color(0xFF38BDF8)
                )
            }
        } else {
            // ─── POKROČILÝ REŽIM ───
            // 2. Správa P2P uzlů (seznam uzlů s možností přepnout, přidat nový nebo ODEBRAT)
            Card(
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                stringResource(R.string.connection_relays_title, relayCount),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF38BDF8),
                                letterSpacing = 0.8.sp
                            )
                            Text(
                                if (host.isBlank()) "Používaný server: žádný (jen stejná Wi-Fi)" else "Používaný server: $host:$port",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = Color(0xFF2DD4BF),
                                fontWeight = FontWeight.Bold
                            )
                        }
                        TextButton(onClick = { showOnboarding = !showOnboarding }) {
                            Text(stringResource(R.string.ui_pruvodce), style = MaterialTheme.typography.labelSmall, maxLines = 1, softWrap = false)
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    RelayConnectionActions(
                        sl = sl,
                        scope = scope,
                        host = host,
                        port = port,
                        testResults = nodeTestResults,
                        testingNodeKey = testingNodeKey,
                        onTestingNodeKey = { testingNodeKey = it },
                        onPick = { showRelayChoice = true },
                        onShare = { showQrShare = true },
                        onImport = { showQrImport = true },
                    )

                    Spacer(Modifier.height(8.dp))

                    RelayServerList(
                        sl = sl,
                        testResults = nodeTestResults,
                        onChanged = { message ->
                            feedback = message
                            tick++
                        },
                    )

                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.ui_pridat_novy_uzel_do_seznamu), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                    Spacer(Modifier.height(4.dp))
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        OutlinedTextField(
                            value = newNodeHost,
                            onValueChange = { newNodeHost = it },
                            label = { Text(stringResource(R.string.ui_adresa_ip_uzlu)) },
                            singleLine = true,
                            modifier = Modifier.weight(1.8f)
                        )
                        OutlinedTextField(
                            value = newNodePort,
                            onValueChange = { newNodePort = it.filter(Char::isDigit) },
                            label = { Text(stringResource(R.string.ui_port)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            modifier = Modifier.weight(0.9f)
                        )
                        Button(
                            enabled = newNodeHost.isNotBlank(),
                            onClick = {
                                val h = newNodeHost.trim()
                                val p = newNodePort.toIntOrNull() ?: 4242
                                val combined = "$h:$p"
                                scope.launch(Dispatchers.IO) {
                                    // Nový server je záloha na konci seznamu; první se používá hned, protože žádný jiný není.
                                    sl.settings.addRelayServer(h, p, first = false)
                                    sl.settings.rnsOnboardingCompleted = true
                                    if (sl.settings.networkMode == NetworkMode.LOCAL_ONLY) {
                                        sl.settings.networkMode = NetworkMode.AUTO
                                    }
                                    runCatchingCancellable { sl.bridge.applyPropagationNode() }
                                    newNodeHost = ""
                                    feedback = resources.getString(R.string.connection_relay_added, combined)
                                    tick++
                                }
                            }
                        ) {
                            Text(stringResource(R.string.ui_pridat), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }

            // 3. Pokročilé detaily (Moje P2P adresa, Offline schránka s možností odebrat, Fronta zpráv)
            Card(
                shape = RoundedCornerShape(22.dp),
                border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.35f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val advPendingRows = outbox.filter {
                            val st = runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull()
                            st == DeliveryState.QUEUED || st == DeliveryState.HANDED_TO_TRANSPORT || st == DeliveryState.STORED_IN_PROPAGATION
                        }
                        val advPendingCount = advPendingRows.size
                        Text(
                            "MOJE ADRESA A ČEKAJÍCÍ ZPRÁVY ($advPendingCount)",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF2DD4BF),
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = { showAdvancedP2p = !showAdvancedP2p }) {
                            Text(if (showAdvancedP2p) "Skrýt ▲" else "Zobrazit ▼", maxLines = 1, softWrap = false)
                        }
                    }

                    if (showAdvancedP2p) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.ui_moje_adresa_pro_prijem_dat), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                myInfo?.deliveryHash ?: "Načítání…",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF38BDF8),
                                modifier = Modifier.weight(1f)
                            )
                            TextButton(
                                onClick = {
                                    myInfo?.deliveryHash?.let {
                                        copyPlainText(ctx, it)
                                        feedback = "Adresa zkopírována do schránky"
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.ui_kopirovat), maxLines = 1, softWrap = false)
                            }
                        }

                        Spacer(Modifier.height(6.dp))
                        Text(
                            "Propojovací server: ${if (sl.bridge.isGatewayOnline) "připojeno" else "nepřipojeno"}",
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            color = Color(0xFF94A3B8)
                        )

                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.connection_mailboxes_title), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                        MailboxList(
                            sl = sl,
                            onChanged = { message ->
                                feedback = message
                                tick++
                            },
                        )
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            OutlinedTextField(
                                value = newMailbox,
                                onValueChange = { newMailbox = it.trim().lowercase() },
                                label = { Text(stringResource(R.string.connection_mailbox_address)) },
                                singleLine = true,
                                modifier = Modifier.weight(1f)
                            )
                            Button(
                                enabled = ConnectionLists.isMailboxHash(newMailbox),
                                onClick = {
                                    val hash = newMailbox
                                    scope.launch(Dispatchers.IO) {
                                        sl.settings.addMailbox(hash, first = false)
                                        runCatchingCancellable { sl.bridge.applyPropagationNode() }
                                        newMailbox = ""
                                        feedback = resources.getString(R.string.connection_mailbox_added)
                                        tick++
                                    }
                                }
                            ) {
                                Text(stringResource(R.string.ui_pridat), maxLines = 1, softWrap = false)
                            }
                        }

                        val localPendingRows = outbox.filter {
                            val st = runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull()
                            st == DeliveryState.QUEUED || st == DeliveryState.HANDED_TO_TRANSPORT
                        }
                        val storedOnNodeRows = outbox.filter {
                            runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull() == DeliveryState.STORED_IN_PROPAGATION
                        }
                        val ackedRows = outbox.filter {
                            runCatchingCancellable { DeliveryState.valueOf(it.state) }.getOrNull() == DeliveryState.ACKED
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "Zprávy: ${localPendingRows.size} v telefonu · ${storedOnNodeRows.size} ve schránce · ${ackedRows.size} vyzvednuto",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF94A3B8),
                                modifier = Modifier.weight(1f)
                            )
                            if (ackedRows.isNotEmpty()) {
                                TextButton(
                                    onClick = {
                                        scope.launch {
                                            val removed = withContext(Dispatchers.IO) { sl.shareService.clearAckedOutbox() }
                                            feedback = if (removed > 0) "Vyčištěno $removed vyzvednutých zpráv." else "Žádné vyzvednuté zprávy k vyčištění."
                                        }
                                    }
                                ) {
                                    Text(stringResource(R.string.ui_vycistit_vyzvednute), fontSize = 11.sp)
                                }
                            }
                        }
                        if (ackedRows.isNotEmpty()) ButtonNote(stringResource(R.string.note_clear_delivered))
                        if (localPendingRows.isEmpty() && storedOnNodeRows.isEmpty()) {
                            Text(stringResource(R.string.ui_zadne_zpravy_necekaji_na_odeslani_ani), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                        }
                        if (storedOnNodeRows.isNotEmpty()) {
                            Text(stringResource(R.string.ui_na_nodu_ceka_na_vyzvednuti), style = MaterialTheme.typography.labelSmall, color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
                            storedOnNodeRows.take(10).forEach { o ->
                                val line = Status.outboxLine(o.kind, "${o.objectType}/${o.objectId}", o.recipient, DeliveryState.valueOf(o.state), o.attempts, o.lastError)
                                Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                    Text(line.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                    Text(line.state + (line.detail?.let { " · $it" } ?: ""), style = MaterialTheme.typography.labelSmall, color = Color(0xFF38BDF8))
                                }
                            }
                        }
                        if (localPendingRows.isNotEmpty()) {
                            Text(stringResource(R.string.ui_v_telefonu_ceka_predano_siti), style = MaterialTheme.typography.labelSmall, color = Color(0xFFFBBF24), fontWeight = FontWeight.Bold)
                            localPendingRows.take(10).forEach { o ->
                                val line = Status.outboxLine(o.kind, "${o.objectType}/${o.objectId}", o.recipient, DeliveryState.valueOf(o.state), o.attempts, o.lastError)
                                Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                    Text(line.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                    Text(line.state + (line.detail?.let { " · $it" } ?: ""), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                        if (ackedRows.isNotEmpty()) {
                            Text("Nedávno vyzvednuto (${ackedRows.size}):", style = MaterialTheme.typography.labelSmall, color = Color(0xFF10B981), fontWeight = FontWeight.Bold)
                            ackedRows.take(5).forEach { o ->
                                val line = Status.outboxLine(o.kind, "${o.objectType}/${o.objectId}", o.recipient, DeliveryState.valueOf(o.state), o.attempts, o.lastError)
                                Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
                                    Text(line.title, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.SemiBold)
                                    Text(stringResource(R.string.ui_vyzvednuto_a_potvrzeno_prijemcem), style = MaterialTheme.typography.labelSmall, color = Color(0xFF10B981))
                                }
                            }
                        }
                    }
                }
            }
        }

        NearbyHandoffCard(sl)
        SettingsCard {
            SettingsSwitch(
                stringResource(R.string.settings_advanced_title),
                stringResource(R.string.settings_advanced_body),
                advancedMode,
            ) { on ->
                advancedMode = on
                scope.launch(Dispatchers.IO) {
                    sl.settings.rnsAdvancedMode = on
                    tick++
                }
            }
        }
    }

    if (showRelayChoice) {
        RelayChoiceDialog(sl, RelayPage.SOURCES) {
            showRelayChoice = false
            tick++
        }
    }

    if (showQrShare) {
        RnsQrShareDialog(
            nodeName = host,
            host = host,
            port = port.toIntOrNull() ?: 4242,
            propagationNode = propagationNode,
            onDismiss = { showQrShare = false }
        )
    }

    if (showQrImport) {
        RnsQrImportDialog(
            sl = sl,
            onImported = { cfg ->
                showQrImport = false
                feedback = "Načteno nastavení serveru ${cfg.name} (${cfg.host}:${cfg.port})."
                tick++
            },
            onDismiss = { showQrImport = false }
        )
    }
}

/** Práce na pozadí, volitelné živé doručování a uspávání nepoužívané aplikace (revize I-04, G-08, G-09, G-V03). */
@Composable
internal fun BackgroundSettings(sl: ServiceLocator, onOpen: (SettingsPage) -> Unit) {
    var feedback by remember { mutableStateOf<String?>(null) }
    SettingsPageColumn {
        BackgroundWorkCard(sl, onOpen) { feedback = it }
        SettingsNotice(feedback) { feedback = null }
    }
}
