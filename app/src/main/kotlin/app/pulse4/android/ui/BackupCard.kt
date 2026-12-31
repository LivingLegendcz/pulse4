package app.pulse4.android.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import android.text.format.Formatter
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.BackupController
import app.pulse4.android.di.BackupOutcome
import app.pulse4.android.di.BackupProblem
import app.pulse4.android.di.BackupStep
import app.pulse4.android.di.IdentityExport
import app.pulse4.android.di.PreparedBackup
import app.pulse4.android.di.RestoreSummary
import app.pulse4.android.di.ServiceLocator
import app.pulse4.backup.BackupCodec

private const val BACKUP_FILE_NAME = "pulse4-zaloha.p4bk"
private const val BACKUP_MIME = "application/octet-stream"

private val BackupAccent = Color(color = 0xFFF59E0B)
private val BackupSurface = Color(color = 0xFF0A101B)
private val BackupBody = Color(color = 0xFFCBD5E1)
private val BackupSuccess = Color(color = 0xFF34D399)
private val BackupFailure = Color(color = 0xFFF87171)

/**
 * Karta „Šifrovaný trezor & záloha dat“. Práci i stav drží [BackupController] v rozsahu aplikace; karta si přes
 * znovuvytvoření aktivity i procesu pamatuje jen heslo a cestu k připravené záloze (G-V02), takže výsledek
 * systémového dialogu vždy najde, co má uložit nebo čím má dešifrovat.
 */
@Composable
internal fun BackupCard(sl: ServiceLocator) {
    val controller = sl.backupController
    val state by controller.state.collectAsStateWithLifecycle()
    var pass by rememberSaveable { mutableStateOf("") }
    var passRepeat by rememberSaveable { mutableStateOf("") }
    UnsavedDraft(state.outcome == null && (pass.isNotEmpty() || passRepeat.isNotEmpty()))
    var pendingPath by rememberSaveable { mutableStateOf<String?>(null) }
    // Review G-01: co záloha nese z identity; přibalení identity se před vytvořením potvrzuje.
    var identity by rememberSaveable { mutableStateOf(IdentityExport.NONE) }
    var confirmIdentity by rememberSaveable { mutableStateOf(false) }

    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument(BACKUP_MIME)) { uri: Uri? ->
        controller.locationPicked(pendingPath, uri?.toString())
        pendingPath = null
    }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        // Šestý audit, nález 15: výběr souboru zálohu jen přečte; zapíše se až po potvrzení náhledu.
        controller.preview(uri?.toString(), pass.toCharArray())
    }
    val chooseLocation: (PreparedBackup) -> Unit = { prepared ->
        controller.pickerOffered()
        pendingPath = prepared.path
        controller.launchPicker { create.launch(BACKUP_FILE_NAME) }
    }
    val prepared = state.prepared
    LaunchedEffect(prepared?.path, prepared?.offered, state.busy) {
        // Dialog se po dokončení přípravy otevře sám jen jednou; potom už jen tlačítkem „Vybrat umístění“.
        if (prepared != null && !prepared.offered && !state.busy) chooseLocation(prepared)
    }

    BackupCardFrame {
        SecureWindowEffect()
        IdentityAwayBanner(sl)
        val step = state.step
        when {
            step != null -> BackupProgress(step)
            prepared != null -> PreparedBackupActions(prepared, onChoose = { chooseLocation(prepared) }, onDiscard = { controller.discard() })
            else -> {
                BackupForm(
                    pass = pass,
                    onPassChange = { pass = it },
                    passRepeat = passRepeat,
                    onPassRepeatChange = { passRepeat = it },
                    onSave = { if (identity == IdentityExport.NONE) controller.prepare(pass.toCharArray()) else confirmIdentity = true },
                    onRestore = { controller.launchPicker { open.launch(arrayOf("*/*")) } },
                    options = { IdentityExportChooser(identity, enabled = true) { identity = it } },
                )
                Spacer(Modifier.height(8.dp))
                IdentityTakeoverButton(sl, pass, explain = true, modifier = Modifier.fillMaxWidth())
                ButtonNote(stringResource(R.string.note_backup_takeover))
            }
        }
        state.outcome?.let { BackupOutcomeText(it) }
    }
    RestorePreviewDialog(sl, pass)
    IdentityExportConfirm(identity, confirmIdentity) { confirmed ->
        confirmIdentity = false
        if (confirmed) controller.prepare(pass.toCharArray(), identity)
    }
}

private inline fun BackupController.launchPicker(launch: () -> Unit) {
    try {
        launch()
    } catch (e: ActivityNotFoundException) {
        app.pulse4.domain.PLog.w("BackupCard") { "No document picker: ${e.javaClass.simpleName}" }
        pickerUnavailable()
    }
}

@Composable
private fun BackupCardFrame(content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, BackupAccent.copy(alpha = 0.40f)),
        colors = CardDefaults.cardColors(containerColor = BackupSurface),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_sport_tactical_hero,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.24f,
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .background(Brush.verticalGradient(listOf(Color(color = 0xD9080E18), Color(color = 0xF20A101B))))
                    .padding(16.dp),
            ) {
                Text(
                    stringResource(R.string.ui_sifrovany_trezor_zaloha_dat_p4bk),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = BackupAccent,
                    letterSpacing = 0.8.sp,
                )
                Spacer(Modifier.height(6.dp))
                Text(
                    stringResource(R.string.ui_ulozi_vsechna_vase_namerena_zdravotni_data),
                    style = MaterialTheme.typography.bodySmall,
                    color = BackupBody,
                )
                Spacer(Modifier.height(10.dp))
                content()
            }
        }
    }
}

@Composable
private fun BackupForm(
    pass: String,
    onPassChange: (String) -> Unit,
    passRepeat: String,
    onPassRepeatChange: (String) -> Unit,
    onSave: () -> Unit,
    onRestore: () -> Unit,
    options: @Composable () -> Unit = {},
) {
    OutlinedTextField(
        value = pass,
        onValueChange = onPassChange,
        label = { Text(stringResource(R.string.backup_passphrase_label, BackupCodec.MIN_PASSPHRASE_CHARS)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    // Nová záloha: heslo podruhé, překlep by udělal zálohu, kterou nejde otevřít (BackupPassphraseRule).
    val mismatch = app.pulse4.ui.BackupPassphraseRule.showMismatch(pass, passRepeat)
    OutlinedTextField(
        value = passRepeat,
        onValueChange = onPassRepeatChange,
        label = { Text(stringResource(R.string.ui2_backup_passphrase_repeat_label)) },
        isError = mismatch,
        supportingText = if (mismatch) { { Text(stringResource(R.string.ui2_backup_passphrase_mismatch)) } } else null,
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    Spacer(Modifier.height(8.dp))
    options()
    Spacer(Modifier.height(8.dp))
    FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
        Button(
            enabled = app.pulse4.ui.BackupPassphraseRule.canSave(pass, passRepeat, BackupCodec.MIN_PASSPHRASE_CHARS),
            onClick = onSave,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.ui_ulozit_zalohu)) }
        OutlinedButton(
            // Obnova musí jít i se starší zálohou s kratším heslem (dřívější minimum 8 znaků).
            enabled = pass.isNotEmpty(),
            onClick = onRestore,
            modifier = Modifier.fillMaxWidth(),
        ) { Text(stringResource(R.string.ui_obnovit_ze_souboru)) }
    }
    ButtonNote(stringResource(R.string.note_backup_form))
}

@Composable
private fun BackupProgress(step: BackupStep) {
    val text = when (step) {
        BackupStep.PREPARING -> R.string.backup_step_preparing
        BackupStep.SAVING -> R.string.backup_step_saving
        BackupStep.CHECKING -> R.string.backup_step_checking
        BackupStep.RESTORING -> R.string.backup_step_restoring
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = BackupAccent)
        Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = BackupBody)
    }
}

@Composable
private fun PreparedBackupActions(prepared: PreparedBackup, onChoose: () -> Unit, onDiscard: () -> Unit) {
    val size = Formatter.formatShortFileSize(LocalContext.current, prepared.bytes)
    Text(stringResource(R.string.backup_prepared, size), style = MaterialTheme.typography.bodySmall, color = BackupBody)
    Spacer(Modifier.height(8.dp))
    FitColumns(Modifier.fillMaxWidth(), spacing = 8.dp) {
        Button(onClick = onChoose, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_choose_location))
        }
        OutlinedButton(onClick = onDiscard, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.backup_discard))
        }
    }
    ButtonNote(stringResource(R.string.note_backup_discard))
}

@Composable
private fun BackupOutcomeText(outcome: BackupOutcome) {
    val text = identityOutcomeText(outcome) ?: when (outcome) {
        is BackupOutcome.Saved -> stringResource(R.string.backup_saved, Formatter.formatShortFileSize(LocalContext.current, outcome.bytes))
        is BackupOutcome.Restored -> restoredText(outcome.summary)
        is BackupOutcome.Failed -> listOfNotNull(
            stringResource(backupProblemText(outcome.problem)),
            outcome.detail?.let { stringResource(R.string.backup_detail, it) },
        ).joinToString("\n")
    }
    Spacer(Modifier.height(10.dp))
    Text(
        text,
        style = MaterialTheme.typography.bodySmall,
        color = if (outcome is BackupOutcome.Failed) BackupFailure else BackupSuccess,
    )
}

@Composable
internal fun restoredText(summary: RestoreSummary): String = listOfNotNull(
    if (summary.restored > 0) stringResource(R.string.backup_restored, summary.restored) else stringResource(R.string.backup_restored_nothing),
    summary.alreadyPresent.takeIf { it > 0 }?.let { stringResource(R.string.backup_restored_present, it) },
    summary.hiddenLocally.takeIf { it > 0 }?.let { stringResource(R.string.backup_restored_hidden, it) },
    summary.skipped.takeIf { it > 0 }?.let { stringResource(R.string.backup_restored_skipped, it) },
).joinToString("\n")

@StringRes
internal fun backupProblemText(problem: BackupProblem): Int = when (problem) {
    BackupProblem.EXPORT_FAILED -> R.string.backup_problem_export_failed
    BackupProblem.PREPARED_MISSING -> R.string.backup_problem_prepared_missing
    BackupProblem.WRITE_FAILED -> R.string.backup_problem_write_failed
    BackupProblem.COPY_MISMATCH -> R.string.backup_problem_copy_mismatch
    BackupProblem.NOT_VERIFIED -> R.string.backup_problem_not_verified
    BackupProblem.PASSPHRASE_MISSING -> R.string.backup_problem_passphrase_missing
    BackupProblem.READ_FAILED -> R.string.backup_problem_read_failed
    BackupProblem.BAD_ARCHIVE -> R.string.backup_problem_bad_archive
    BackupProblem.RESTORE_FAILED -> R.string.backup_problem_restore_failed
    BackupProblem.PICKER_UNAVAILABLE -> R.string.backup_problem_picker_unavailable
    BackupProblem.HANDOVER_REFUSED, BackupProblem.TAKEOVER_REFUSED, BackupProblem.TAKEOVER_NEEDS_CONFIRMATION,
    BackupProblem.NO_IDENTITY_IN_BACKUP,
    -> identityProblemText(problem)
}
