package app.pulse4.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.PaceInput

/** Z jakých hodnot předvolby počítají cíle a kde se vzaly. */
@Composable
internal fun ThresholdsRow(thresholds: AthleteThresholds, onEdit: () -> Unit) {
    val pace = thresholds.pace
    val ftp = thresholds.ftp
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Color(0xFF090F1A))
            .cardArtwork(CardArt.Pace)
            .padding(start = 14.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.training_thresholds_title),
                style = MaterialTheme.typography.labelMedium,
                color = Color(0xFF94A3B8),
            )
            val paceText = pace?.let { stringResource(R.string.training_thresholds_pace, PaceInput.format(it.amount)) }
                ?: stringResource(R.string.training_thresholds_pace_unknown)
            val ftpText = ftp?.let { stringResource(R.string.training_thresholds_ftp, it.amount) }
                ?: stringResource(R.string.training_thresholds_ftp_unknown)
            Text("$paceText · $ftpText", style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Text(
                stringResource(
                    when {
                        pace == null && ftp == null -> R.string.training_thresholds_none
                        pace?.rough == true -> R.string.training_thresholds_rough
                        pace?.manual == true || ftp?.manual == true -> R.string.training_thresholds_from_mixed
                        else -> R.string.training_thresholds_from_estimate
                    },
                ),
                style = MaterialTheme.typography.bodySmall,
                color = Color(0xFF94A3B8),
            )
        }
        TextButton(onEdit) { Text(stringResource(R.string.training_thresholds_edit), fontWeight = FontWeight.Bold) }
    }
}

/** Ruční prahové hodnoty; prázdné pole vrátí odhad. Neplatný vstup se neuloží a řekne proč. */
@Composable
internal fun ThresholdsDialog(thresholds: AthleteThresholds, onDismiss: () -> Unit, onSave: (paceSPerKm: Int?, ftpW: Int?) -> Unit) {
    var pace by rememberSaveable { mutableStateOf(thresholds.pace?.takeIf { it.manual }?.let { PaceInput.format(it.amount) }.orEmpty()) }
    var ftp by rememberSaveable { mutableStateOf(thresholds.ftp?.takeIf { it.manual }?.amount?.toString().orEmpty()) }
    val paceValue = PaceInput.parse(pace)
    val ftpValue = ftp.toIntOrNull()
    val paceOk = pace.isBlank() || (paceValue != null && paceValue in PaceInput.PACE_RANGE)
    val ftpOk = ftp.isBlank() || (ftpValue != null && ftpValue in PaceInput.FTP_RANGE)
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = { Text(stringResource(R.string.training_thresholds_title), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.training_thresholds_dialog_text), style = MaterialTheme.typography.bodySmall)
                OutlinedTextField(
                    pace,
                    { pace = it.filter(PaceInput::allowed) },
                    label = { Text(stringResource(R.string.training_thresholds_pace_label)) },
                    placeholder = thresholds.pace?.takeUnless { it.manual }?.let { { Text(PaceInput.format(it.amount)) } },
                    isError = !paceOk,
                    supportingText = if (paceOk) null else { { Text(stringResource(R.string.training_thresholds_pace_error)) } },
                    singleLine = true,
                )
                OutlinedTextField(
                    ftp,
                    { ftp = it.filter(Char::isDigit) },
                    label = { Text(stringResource(R.string.training_thresholds_ftp_label)) },
                    placeholder = thresholds.ftp?.takeUnless { it.manual }?.let { { Text(it.amount.toString()) } },
                    isError = !ftpOk,
                    supportingText = if (ftpOk) null else { { Text(stringResource(R.string.training_thresholds_ftp_error)) } },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    singleLine = true,
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(paceValue.takeIf { pace.isNotBlank() }, ftpValue.takeIf { ftp.isNotBlank() }) },
                enabled = paceOk && ftpOk,
            ) { Text(stringResource(R.string.training_thresholds_save), fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8)) } },
    )
}
