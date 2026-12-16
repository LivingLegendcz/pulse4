package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.DiagnosticsSelection

/** Co uživatel s hotovým balíčkem udělá. */
internal enum class DiagnosticsAction { SHARE, SAVE }

/** Řádky „balíček bude obsahovat" podle výběru; prázdný seznam = nic vybráno, není co vytvářet. */
internal fun diagnosticsContentLines(selection: DiagnosticsSelection): List<Int> = buildList {
    if (selection.bleTraffic) add(R.string.play_diag_consent_ble)
    if (selection.rawFit) add(R.string.play_diag_consent_fit)
    if (selection.appLog) add(R.string.play_diag_consent_log)
    if (selection.deviceInfo) add(R.string.play_diag_consent_device)
}

/**
 * Výslovný souhlas před vytvořením diagnostického balíčku. Balíček nese údaje o zdraví (GDPR čl. 9) a kdo ho
 * pošle vývojáři, dělá z něj správce těch údajů; právním základem je výslovný souhlas (čl. 9 odst. 2 písm. a).
 * Dialog proto vyjmenuje obsah podle výběru, řekne účel, dobu uložení a jak souhlas odvolat, a bez zaškrtnutí
 * nepustí dál. Stejný text jde do balíčku jako doklad souhlasu.
 */
@Composable
internal fun DiagnosticsConsentDialog(selection: DiagnosticsSelection, onConfirm: () -> Unit, onDismiss: () -> Unit) {
    var agreed by remember { mutableStateOf(false) }
    val lines = diagnosticsContentLines(selection)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.play_diag_consent_title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.play_diag_consent_contents), style = MaterialTheme.typography.bodyMedium)
                if (lines.isEmpty()) Text(stringResource(R.string.play_diag_consent_nothing), style = MaterialTheme.typography.bodySmall)
                lines.forEach { Text(stringResource(it), style = MaterialTheme.typography.bodySmall) }
                Text(stringResource(R.string.play_diag_consent_controller), style = MaterialTheme.typography.bodySmall)
                PrivacyPolicyLink()
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(checked = agreed, onCheckedChange = { agreed = it }, enabled = lines.isNotEmpty())
                    Text(stringResource(R.string.play_diag_consent_check), style = MaterialTheme.typography.bodySmall)
                }
            }
        },
        confirmButton = {
            Button(onClick = onConfirm, enabled = agreed && lines.isNotEmpty()) {
                Text(stringResource(R.string.play_diag_consent_continue))
            }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.play_diag_consent_cancel)) } },
    )
}
