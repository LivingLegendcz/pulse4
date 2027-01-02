@file:Suppress("FunctionNaming", "MagicNumber", "TooManyFunctions")

package app.pulse4.android.ui

import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.BackupOutcome
import app.pulse4.android.di.BackupProblem
import app.pulse4.android.di.HandoverCheck
import app.pulse4.android.di.IdentityExport
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.TakeoverCheck
import app.pulse4.android.di.TakeoverPhase
import app.pulse4.domain.PLog
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Review G-01: moving an identity to another phone through the `.p4bk` backup. The backup card offers what the backup
 * carries of the identity and a restore that takes the identity over; the root of the app shows a screen while a
 * takeover waits for the restart and, once per start, on a phone that handed its identity over.
 */

private val IdSurface = Color(0xFF0A101B)
private val IdBorder = Color(0xFF232A3B)
private val IdAccent = Color(0xFFF59E0B)
private val IdSoft = Color(0xFFCBD5E1)
private val IdMuted = Color(0xFF94A3B8)
private val IdDanger = Color(0xFFF43F5E)

/** Restarts the app: a switch of the identity happens at the start, before anything reads it. */
internal fun restartApp(context: Context, settings: app.pulse4.android.data.Settings) {
    settings.flushPendingWrites()
    val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return
    context.startActivity(Intent.makeRestartActivityTask(launch.component))
    PLog.i("IdentityUi") { "Restarting the app to put the identity in use" }
    Runtime.getRuntime().exit(0)
}

internal fun formatIdentityDate(ms: Long): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(ms))

// ---------------------------------------------------------------------------------------------------------------------
// Backup card: what the backup carries of the identity
// ---------------------------------------------------------------------------------------------------------------------

/** The choice under the passphrase: data only (default), moving now, or kept for a lost phone. */
@Composable
internal fun IdentityExportChooser(selected: IdentityExport, enabled: Boolean, onSelect: (IdentityExport) -> Unit) {
    Text(
        stringResource(R.string.identity_export_title),
        style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White,
    )
    ExportOption(IdentityExport.NONE, selected, enabled, R.string.identity_export_none, R.string.identity_export_none_note, onSelect)
    ExportOption(IdentityExport.MOVE, selected, enabled, R.string.identity_export_move, R.string.identity_export_move_note, onSelect)
    ExportOption(IdentityExport.RECOVERY, selected, enabled, R.string.identity_export_recovery, R.string.identity_export_recovery_note, onSelect)
}

@Composable
private fun ExportOption(
    option: IdentityExport,
    selected: IdentityExport,
    enabled: Boolean,
    @StringRes label: Int,
    @StringRes note: Int,
    onSelect: (IdentityExport) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().selectable(selected = option == selected, enabled = enabled, role = Role.RadioButton) { onSelect(option) }.padding(vertical = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = option == selected, onClick = null, enabled = enabled, modifier = Modifier.padding(top = 2.dp, end = 8.dp))
        Column(Modifier.weight(1f)) {
            Text(stringResource(label), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(note), style = MaterialTheme.typography.labelSmall, color = IdMuted)
        }
    }
}

/**
 * Asks before a backup carries the identity, and then for the phone's screen lock ([OwnerCheck]): the file lets
 * whoever knows its passphrase become this person. [onDone] gets `true` only after both.
 */
@Composable
internal fun IdentityExportConfirm(identity: IdentityExport, asking: Boolean, onDone: (confirmed: Boolean) -> Unit) {
    var checking by rememberSaveable { mutableStateOf(false) }
    OwnerCheck(checking, R.string.identity_owner_check_backup) { confirmed ->
        checking = false
        onDone(confirmed)
    }
    if (!asking || checking || identity == IdentityExport.NONE) return
    val moving = identity == IdentityExport.MOVE
    IdentityDialog(
        title = if (moving) R.string.identity_export_move_confirm_title else R.string.identity_export_recovery_confirm_title,
        text = stringResource(if (moving) R.string.identity_export_move_confirm_text else R.string.identity_export_recovery_confirm_text),
        confirm = if (moving) R.string.identity_export_move_confirm else R.string.identity_export_recovery_confirm,
        danger = moving,
        onConfirm = { checking = true },
        onDismiss = { onDone(false) },
    )
}

/**
 * The outcome of the backup card in the words of the identity: a backup that carries it, a takeover, or why the
 * identity was refused. `null` for everything else.
 */
@Composable
internal fun identityOutcomeText(outcome: BackupOutcome): String? = when (outcome) {
    is BackupOutcome.Saved -> when (outcome.identity) {
        IdentityExport.NONE -> null
        else -> stringResource(R.string.backup_saved, android.text.format.Formatter.formatShortFileSize(LocalContext.current, outcome.bytes)) +
            "\n" + stringResource(
                if (outcome.identity == IdentityExport.MOVE) R.string.identity_backup_saved_moved else R.string.identity_backup_saved_recovery,
            )
    }
    is BackupOutcome.Restored -> outcome.summary.identityTakenOver?.let {
        restoredText(outcome.summary) + "\n" + stringResource(R.string.identity_restored_taken_over)
    }
    is BackupOutcome.Failed -> identityReason(outcome.problem, outcome.detail)?.let { reason ->
        stringResource(backupProblemText(outcome.problem)) + "\n" + stringResource(reason)
    }
}

/** The problems of moving an identity, as the backup card names them. */
@StringRes
internal fun identityProblemText(problem: BackupProblem): Int = when (problem) {
    BackupProblem.HANDOVER_REFUSED -> R.string.identity_backup_problem_handover_refused
    BackupProblem.TAKEOVER_REFUSED -> R.string.identity_backup_problem_takeover_refused
    BackupProblem.TAKEOVER_NEEDS_CONFIRMATION -> R.string.identity_backup_problem_needs_confirmation
    else -> R.string.identity_backup_problem_no_identity
}

@StringRes
private fun identityReason(problem: BackupProblem, detail: String?): Int? = when (problem) {
    BackupProblem.HANDOVER_REFUSED -> when (detail) {
        HandoverCheck.ROTATION_IN_PROGRESS.name -> R.string.identity_handover_rotation
        HandoverCheck.TAKEOVER_PENDING.name -> R.string.identity_handover_takeover
        HandoverCheck.ALREADY_HANDED_OVER.name -> R.string.identity_handover_already
        HandoverCheck.IN_USE_AGAIN.name -> R.string.identity_handover_in_use_again
        else -> R.string.identity_handover_no_identity
    }
    BackupProblem.TAKEOVER_REFUSED -> when (detail) {
        TakeoverCheck.ROTATION_IN_PROGRESS.name -> R.string.identity_takeover_rotation
        TakeoverCheck.TAKEOVER_PENDING.name -> R.string.identity_takeover_pending
        TakeoverCheck.HANDED_OVER.name -> R.string.identity_takeover_handed_over
        else -> R.string.identity_takeover_not_clean
    }
    else -> null
}

// ---------------------------------------------------------------------------------------------------------------------
// Restore that takes the identity over
// ---------------------------------------------------------------------------------------------------------------------

/**
 * "Restore and take over identity": explains, lets the user pick the backup and restores it with the identity. A
 * backup the old phone kept using needs the confirmation that the old phone is gone; the restore then runs again.
 */
@Composable
internal fun IdentityTakeoverButton(sl: ServiceLocator, pass: String, explain: Boolean, modifier: Modifier = Modifier) {
    val controller = sl.backupController
    val state by controller.state.collectAsStateWithLifecycle()
    var explaining by rememberSaveable { mutableStateOf(false) }
    val open = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        // Sixth audit, finding 15: the file is only read here. Whose identity it is, what comes with it and whether the
        // old phone has to be confirmed gone is shown by RestorePreviewDialog; nothing is taken over before that.
        controller.preview(uri?.toString(), pass.toCharArray(), takeover = true)
    }
    val pick = {
        try {
            open.launch(arrayOf("*/*"))
        } catch (e: android.content.ActivityNotFoundException) {
            PLog.w("IdentityUi") { "No document picker: ${e.javaClass.simpleName}" }
            controller.pickerUnavailable()
        }
    }
    OutlinedButton(
        enabled = pass.isNotEmpty() && !state.busy,
        onClick = { if (explain) explaining = true else pick() },
        modifier = modifier,
    ) { Text(stringResource(R.string.identity_restore_takeover), maxLines = 1) }

    if (explaining) {
        IdentityDialog(
            title = R.string.identity_restore_takeover_title,
            text = stringResource(R.string.identity_restore_takeover_text),
            confirm = R.string.identity_restore_takeover_confirm,
            onConfirm = {
                explaining = false
                pick()
            },
            onDismiss = { explaining = false },
        )
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Old phone: the identity is away
// ---------------------------------------------------------------------------------------------------------------------

/** Inside the backup and identity cards: this phone handed its identity over; it can take it back. */
@Composable
internal fun IdentityAwayBanner(sl: ServiceLocator, onResumed: () -> Unit = {}) {
    val state by sl.backupController.state.collectAsStateWithLifecycle()
    var tick by rememberSaveable { mutableStateOf(0) }
    val away by io(state.outcome to tick) { sl.identityTransfer.handedOverAtMs() }
    val since = away ?: return
    if (state.prepared?.identity == IdentityExport.MOVE) return
    Card(
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, IdAccent.copy(alpha = 0.5f)),
        colors = CardDefaults.cardColors(containerColor = IdSurface),
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp),
    ) {
        Column(Modifier.cardArtwork(CardArt.Identity).padding(12.dp)) {
            Text(stringResource(R.string.identity_away_title), fontWeight = FontWeight.ExtraBold, color = IdAccent)
            Text(stringResource(R.string.identity_away_text, formatIdentityDate(since)), style = MaterialTheme.typography.bodySmall, color = IdSoft)
            ResumeIdentityButton(sl) {
                tick++
                onResumed()
            }
        }
    }
}

@Composable
private fun ResumeIdentityButton(sl: ServiceLocator, onResumed: () -> Unit) {
    val scope = rememberCoroutineScope()
    var asking by rememberSaveable { mutableStateOf(false) }
    var checking by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { asking = true }) { Text(stringResource(R.string.identity_away_resume), color = IdAccent) }
    // A phone the identity left must not start using it again in somebody else's hands.
    OwnerCheck(checking, R.string.identity_owner_check_resume) { confirmed ->
        checking = false
        if (confirmed) {
            scope.launch {
                // Through the backup controller: a prepared backup that moves the identity is deleted first.
                sl.backupController.resumeIdentity().join()
                onResumed()
            }
        }
    }
    if (asking) {
        IdentityDialog(
            title = R.string.identity_away_resume_title,
            text = stringResource(R.string.identity_away_resume_text),
            confirm = R.string.identity_away_resume_confirm,
            danger = true,
            onConfirm = {
                asking = false
                checking = true
            },
            onDismiss = { asking = false },
        )
    }
}

/**
 * Review G-01: a backup that moves the identity was saved and the phone took the identity back. The file still lets
 * another phone take the identity over without a question; only a new key (offered right below the advice when
 * [canRotate]) ends that.
 */
@Composable
internal fun MoveBackupAdvice(sl: ServiceLocator, savedAtMs: Long, canRotate: Boolean, onRead: () -> Unit) {
    val scope = rememberCoroutineScope()
    val text = if (canRotate) R.string.identity_move_backup_at_large else R.string.identity_move_backup_at_large_no_rotation
    Text(stringResource(text, formatIdentityDate(savedAtMs)), style = MaterialTheme.typography.bodySmall, color = IdAccent)
    TextButton(onClick = {
        scope.launch {
            withContext(Dispatchers.IO) { sl.identityTransfer.acknowledgeMoveBackup() }
            onRead()
        }
    }) { Text(stringResource(R.string.identity_ok), color = IdMuted) }
    Spacer(Modifier.height(6.dp))
}

// ---------------------------------------------------------------------------------------------------------------------
// Root: a takeover waiting for the restart, a failed one, and a phone whose identity is away
// ---------------------------------------------------------------------------------------------------------------------

/**
 * Called first in the root of the app. Returns `true` when it shows a screen of its own: a takeover waiting for the
 * restart (nothing else may run under the phone's previous identity meanwhile), a failed takeover, or, once per start
 * until the user goes on, a phone that handed its identity over.
 */
@Composable
internal fun IdentityStateGate(sl: ServiceLocator): Boolean {
    val state by sl.backupController.state.collectAsStateWithLifecycle()
    val phase by io(state.outcome) { sl.identityTransfer.takeover()?.phase }
    // Decided once per start of the screen and kept across its recreation: a phone that hands its identity over in
    // this session (the system file dialog may recreate the activity meanwhile) is not covered by this screen.
    var awayGate by rememberSaveable { mutableStateOf<Boolean?>(null) }
    var retrying by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        if (awayGate == null) awayGate = withContext(Dispatchers.IO) { sl.identityTransfer.handedOverAtMs() != null }
    }
    val awaySince by io(awayGate) { sl.identityTransfer.handedOverAtMs() }
    val context = LocalContext.current
    return when {
        phase == TakeoverPhase.PENDING -> {
            GateScreen(R.string.identity_gate_title, stringResource(R.string.identity_gate_text)) {
                Button(onClick = { restartApp(context, sl.settings) }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.identity_restart_now), fontWeight = FontWeight.Bold)
                }
            }
            true
        }
        phase == TakeoverPhase.FAILED && retrying -> {
            IdentityMoveInScreen(sl, onBack = { retrying = false })
            true
        }
        phase == TakeoverPhase.FAILED -> {
            GateScreen(R.string.identity_gate_failed_title, stringResource(R.string.identity_gate_failed_text)) {
                Button(onClick = { retrying = true }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.identity_gate_failed_retry), fontWeight = FontWeight.Bold)
                }
            }
            true
        }
        awayGate == true && awaySince != null -> {
            GateScreen(R.string.identity_away_title, stringResource(R.string.identity_away_text, formatIdentityDate(awaySince ?: 0L))) {
                Button(onClick = { awayGate = false }, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.identity_away_continue), fontWeight = FontWeight.Bold)
                }
                ButtonNote(stringResource(R.string.note_identity_view_only))
                ResumeIdentityButton(sl) { awayGate = false }
            }
            true
        }
        else -> false
    }
}

@Composable
private fun GateScreen(@StringRes title: Int, text: String, actions: @Composable () -> Unit) {
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            stringResource(title), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold,
            color = Color.White, textAlign = TextAlign.Center,
        )
        Spacer(Modifier.height(12.dp))
        Text(text, style = MaterialTheme.typography.bodyMedium, color = IdSoft, textAlign = TextAlign.Center)
        Spacer(Modifier.height(20.dp))
        actions()
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// First start: coming from another phone
// ---------------------------------------------------------------------------------------------------------------------

/** The first-run screen with a way to take over the identity of the old phone instead. */
@Composable
internal fun IdentityMoveInHost(sl: ServiceLocator, content: @Composable () -> Unit) {
    var moving by rememberSaveable { mutableStateOf(false) }
    if (moving) {
        IdentityMoveInScreen(sl, onBack = { moving = false })
        return
    }
    Box(Modifier.fillMaxSize()) {
        content()
        IdentityMoveInLink(Modifier.align(Alignment.BottomCenter).systemBarsPadding().padding(bottom = 8.dp)) { moving = true }
    }
}

@Composable
internal fun IdentityMoveInLink(modifier: Modifier = Modifier, onOpen: () -> Unit) {
    TextButton(onClick = onOpen, modifier = modifier) {
        Text(stringResource(R.string.identity_move_in_link), color = IdAccent, textAlign = TextAlign.Center)
    }
}

/** Restore of a backup with the identity before anything else is set up on this phone. */
@Composable
internal fun IdentityMoveInScreen(sl: ServiceLocator, onBack: () -> Unit) {
    val state by sl.backupController.state.collectAsStateWithLifecycle()
    var pass by rememberSaveable { mutableStateOf("") }
    androidx.activity.compose.BackHandler(onBack = onBack)
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            stringResource(R.string.identity_move_in_title), style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.ExtraBold, color = Color.White,
        )
        Spacer(Modifier.height(10.dp))
        Text(stringResource(R.string.identity_move_in_text), style = MaterialTheme.typography.bodyMedium, color = IdSoft)
        Spacer(Modifier.height(16.dp))
        OutlinedTextField(
            value = pass,
            onValueChange = { pass = it },
            label = { Text(stringResource(R.string.backup_passphrase_label, app.pulse4.backup.BackupCodec.MIN_PASSPHRASE_CHARS)) },
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
            singleLine = true,
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(10.dp))
        if (state.busy) {
            CircularProgressIndicator(Modifier.align(Alignment.CenterHorizontally), color = IdAccent)
        } else {
            IdentityTakeoverButton(sl, pass, explain = false, modifier = Modifier.fillMaxWidth())
        }
        RestorePreviewDialog(sl, pass)
        state.outcome?.let { outcome ->
            Spacer(Modifier.height(10.dp))
            val failed = outcome is BackupOutcome.Failed
            Text(
                identityOutcomeText(outcome) ?: if (outcome is BackupOutcome.Failed) stringResource(backupProblemText(outcome.problem)) else "",
                style = MaterialTheme.typography.bodySmall,
                color = if (failed) IdDanger else IdSoft,
            )
        }
        TextButton(onClick = onBack, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.identity_move_in_back), color = IdMuted)
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------

@Composable
internal fun IdentityDialog(
    @StringRes title: Int,
    text: String,
    @StringRes confirm: Int,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    danger: Boolean = false,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = IdSurface,
        titleContentColor = Color.White,
        textContentColor = IdSoft,
        title = { Text(stringResource(title), fontWeight = FontWeight.ExtraBold) },
        text = { DialogText(text, style = MaterialTheme.typography.bodySmall) },
        confirmButton = {
            Button(
                onClick = onConfirm,
                colors = if (danger) androidx.compose.material3.ButtonDefaults.buttonColors(containerColor = IdDanger)
                else androidx.compose.material3.ButtonDefaults.buttonColors(),
            ) { Text(stringResource(confirm), fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_zrusit), color = IdMuted) } },
    )
}

/** A dark card in the style of the settings. */
@Composable
internal fun IdentityPanel(accent: Color = IdBorder, content: @Composable () -> Unit) {
    Card(
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, accent),
        colors = CardDefaults.cardColors(containerColor = IdSurface),
        modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
    ) {
        Column(Modifier.cardArtwork(LocalCardArtwork.current ?: CardArt.Identity).fillMaxWidth().padding(16.dp)) { content() }
    }
}

