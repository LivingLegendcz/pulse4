package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.QrCode2
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.tr
import app.pulse4.sync.RnsNodeConfig
import app.pulse4.sync.RnsNodeQr
import app.pulse4.sync.RnsTransportType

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
