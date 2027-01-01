package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.qr.QrScanButton
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.tr
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.RnsNodeConfig
import app.pulse4.sync.RnsNodeQr
import app.pulse4.sync.RnsTransportType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@Composable
fun RnsQrShareDialog(
    nodeName: String,
    host: String,
    port: Int,
    propagationNode: String,
    onDismiss: () -> Unit,
) {
    val ctx = LocalContext.current
    var copied by remember { mutableStateOf(false) }

    val cleanHost = host.trim()
    val cleanProp = propagationNode.trim().lowercase().ifBlank { null }
    val encodedResult = remember(nodeName, cleanHost, port, cleanProp) {
        runCatchingCancellable {
            val cfg = RnsNodeConfig(
                name = nodeName.trim().ifBlank { cleanHost },
                host = cleanHost,
                port = port,
                transport = RnsTransportType.TCP_CLIENT,
                propagationNode = cleanProp,
            )
            RnsNodeQr.encode(cfg)
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.QrCode2, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_sdilet_pripojeni), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                encodedResult.fold(
                    onSuccess = { payload ->
                        val bmp = remember(payload) { qrBitmap(payload) }
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = androidx.compose.ui.graphics.Color.White,
                            modifier = Modifier.padding(4.dp)
                        ) {
                            Image(
                                bitmap = bmp.asImageBitmap(),
                                contentDescription = tr("QR kód s nastavením serveru", "QR code with the server settings"),
                                modifier = Modifier
                                    .size(220.dp)
                                    .padding(8.dp),
                                filterQuality = androidx.compose.ui.graphics.FilterQuality.None
                            )
                        }
                        Text(
                            "Server: $cleanHost:$port",
                            style = MaterialTheme.typography.bodySmall,
                            fontFamily = JetBrainsMonoFamily,
                            fontWeight = FontWeight.SemiBold
                        )
                        Text(stringResource(R.string.ui_qr_kod_obsahuje_pouze_verejnou_adresu),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        OutlinedButton(
                            onClick = {
                                copyPlainText(ctx, payload)
                                copied = true
                            },
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(if (copied) tr("Zkopírováno", "Copied") else tr("Kopírovat jako text", "Copy as text"))
                        }
                    },
                    onFailure = {
                        Text(stringResource(R.string.ui_nelze_vygenerovat_qr_kod_nejprve_nastavte),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_zavrit_2))
            }
        }
    )
}

@Composable
fun RnsQrImportDialog(
    sl: ServiceLocator,
    onImported: (RnsNodeConfig) -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    var rawText by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }
    var previewConfig by remember { mutableStateOf<RnsNodeConfig?>(null) }
    var saving by remember { mutableStateOf(false) }

    fun validateRaw(input: String) {
        val result = RnsNodeQr.decodeAndValidate(input.trim())
        result.fold(
            onSuccess = { cfg ->
                previewConfig = cfg
                errorMsg = null
            },
            onFailure = { err ->
                previewConfig = null
                errorMsg = tr(
                    "QR kód neobsahuje platné nastavení serveru: ${err.message ?: "neznámá chyba"}",
                    "The QR code does not contain valid server settings: ${err.message ?: "unknown error"}",
                )
            }
        )
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.QrCodeScanner, contentDescription = null)
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_nacist_qr_kod_uzlu), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
            }
        },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                QrScanButton(
                    // Konfigurace uzlu (i neplatná: důvod pak ukáže náhled níže); jiný QR čtečku nezavře.
                    accepts = { RnsNodeQr.CONFIG_TYPE in it },
                    rejectedHint = stringResource(R.string.pairing_scan_wrong_node_code),
                    onScanned = { scanned ->
                        rawText = scanned
                        validateRaw(scanned)
                    },
                )

                OutlinedTextField(
                    value = rawText,
                    onValueChange = {
                        rawText = it
                        previewConfig = null
                        errorMsg = null
                    },
                    label = { Text(stringResource(R.string.ui_vlozit_text_konfigurace)) },
                    minLines = 2,
                    maxLines = 4,
                    modifier = Modifier.fillMaxWidth()
                )

                OutlinedButton(
                    enabled = rawText.isNotBlank(),
                    onClick = { validateRaw(rawText) },
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(stringResource(R.string.ui_overit_konfiguraci))
                }

                errorMsg?.let { err ->
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.errorContainer),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Outlined.ErrorOutline, contentDescription = null, tint = MaterialTheme.colorScheme.onErrorContainer)
                            Spacer(Modifier.width(8.dp))
                            Text(err, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onErrorContainer)
                        }
                    }
                }

                previewConfig?.let { cfg ->
                    Card(
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.45f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_nahled_konfigurace_uzlu), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(tr("Název: ${cfg.name}", "Name: ${cfg.name}"), style = MaterialTheme.typography.bodySmall)
                            Text(tr("Adresa: ${cfg.host}", "Address: ${cfg.host}"), style = MaterialTheme.typography.bodySmall, fontFamily = JetBrainsMonoFamily)
                            Text("Port: ${cfg.port}", style = MaterialTheme.typography.bodySmall, fontFamily = JetBrainsMonoFamily)
                            Text(
                                tr(
                                    "Typ připojení: ${if (cfg.transport == RnsTransportType.TCP_CLIENT) "přes internet (TCP)" else cfg.transport.name}",
                                    "Connection type: ${if (cfg.transport == RnsTransportType.TCP_CLIENT) "over the internet (TCP)" else cfg.transport.name}",
                                ),
                                style = MaterialTheme.typography.bodySmall
                            )
                            Text(
                                tr("Schránka: ${cfg.propagationNode ?: "Nenastaveno"}", "Mailbox: ${cfg.propagationNode ?: "Not set"}"),
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = JetBrainsMonoFamily
                            )
                            Spacer(Modifier.height(6.dp))
                            Button(
                                enabled = !saving,
                                onClick = {
                                    saving = true
                                    scope.launch(Dispatchers.IO) {
                                        RelayAddress.of(cfg.host, cfg.port)?.let { sl.relaySelection.use(it, cfg.propagationNode, cfg.name) }
                                        withContext(Dispatchers.Main) {
                                            saving = false
                                            onImported(cfg)
                                        }
                                    }
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.ui_potvrdit_a_ulozit))
                            }
                            ButtonNote(stringResource(R.string.note_server_save))
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_zavrit_2))
            }
        }
    )
}
