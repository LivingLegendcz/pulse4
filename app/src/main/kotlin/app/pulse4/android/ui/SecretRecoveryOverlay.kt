package app.pulse4.android.ui

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.RecoveryCoordinator
import app.pulse4.android.di.RecoveryProblem
import app.pulse4.android.di.RecoveryStep
import app.pulse4.android.di.RecoveryUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.security.CorruptedSecretIssue
import app.pulse4.android.security.CriticalSecretKind
import app.pulse4.android.security.RecoveryPolicy
import app.pulse4.android.ui.theme.MineralOnSurfaceVariantDark
import app.pulse4.domain.PLog

/**
 * Akce dostupné na obrazovce obnovy (R3-8, G-05, G-06). „Zkusit znovu“ je k dispozici vždy. Akce, které něco mažou,
 * se nabídnou až po opakovaném selhání v dalších startech procesu; [showRetryOnly] říká, že zatím nabídnuty nejsou.
 */
internal data class SecretRecoveryActions(
    val showRetryOnly: Boolean,
    val allowBackupRestore: Boolean,
    val allowIdentityReset: Boolean,
    val allowDatabaseReset: Boolean,
)

internal fun resolveRecoveryActions(issue: CorruptedSecretIssue): SecretRecoveryActions {
    val escalated = RecoveryPolicy.destructiveAllowed(issue)
    val identity = issue.kind == CriticalSecretKind.RETICULUM_IDENTITY
    return SecretRecoveryActions(
        showRetryOnly = !escalated,
        // Záloha .p4bk identitu neobsahuje: pro selhání identity by obnova jen smazala identitu a slila starší data (G-06).
        allowBackupRestore = escalated && !identity,
        allowIdentityReset = escalated && identity,
        allowDatabaseReset = escalated && !identity,
    )
}

private val RecoveryAmber = Color(color = 0xFFF59E0B)
private val RecoveryRed = Color(color = 0xFFEF4444)
private val RecoveryDanger = Color(color = 0xFFFCA5A5)

private enum class RecoveryConfirm { RESTORE, CREATE_NEW }

/**
 * Obrazovka obnovy úložiště. Všechny akce běží v [RecoveryCoordinator] v rozsahu aplikace; obrazovka jen ukazuje
 * jeho stav a drží heslo zálohy přes znovuvytvoření aktivity (G-V01, G-V02).
 */
@Composable
fun SecretRecoveryOverlay(issue: CorruptedSecretIssue, sl: ServiceLocator) {
    SecureWindowEffect()
    val recovery = sl.recovery
    val state by recovery.state.collectAsStateWithLifecycle()
    val actions = resolveRecoveryActions(issue)
    var pass by rememberSaveable { mutableStateOf("") }
    var confirm by rememberSaveable { mutableStateOf<RecoveryConfirm?>(null) }
    // Druh selhání, pro který uživatel mazání potvrzuje; když se stav mezitím změní, potvrzení neplatí.
    var confirmFor by rememberSaveable { mutableStateOf<CriticalSecretKind?>(null) }
    val openBackup = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        recovery.restoreBackup(uri?.toString(), pass.toCharArray(), confirmed = confirmFor ?: issue.kind)
    }
    val pickBackup = {
        try {
            openBackup.launch(arrayOf("*/*"))
        } catch (e: ActivityNotFoundException) {
            PLog.w("Recovery") { "No document picker: ${e.javaClass.simpleName}" }
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Card(
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, (if (issue.recoverable) RecoveryAmber else RecoveryRed).copy(alpha = 0.55f)),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RecoveryExplanation(issue, actions)
                RetryButton(state, onRetry = { recovery.retry() })
                if (actions.allowBackupRestore) {
                    RestoreFromBackup(pass, state.busy, onPassChange = { pass = it }) {
                        // Databáze už nahrazená novou se znovu nemaže, proto bez dalšího potvrzení.
                        confirmFor = issue.kind
                        if (state.databaseReplaced) pickBackup() else confirm = RecoveryConfirm.RESTORE
                    }
                }
                if (actions.allowIdentityReset || actions.allowDatabaseReset) {
                    OutlinedButton(
                        onClick = {
                            confirmFor = issue.kind
                            confirm = RecoveryConfirm.CREATE_NEW
                        },
                        enabled = !state.busy,
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = RecoveryDanger),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        val label = when {
                            actions.allowIdentityReset -> R.string.ui_vytvorit_novou_identitu_ztrata_parovani
                            issue.kind == CriticalSecretKind.MASTER_KEY_LOST -> R.string.misc_recovery_master_key_start_over
                            else -> R.string.ui_vytvorit_novou_databazi_zachova_identitu
                        }
                        Text(stringResource(label))
                    }
                }
                RecoveryStatus(state)
            }
        }
    }

    // Dialog platí jen pro selhání, u kterého ho uživatel otevřel: text i to, co se smaže, se s druhem selhání mění.
    confirm?.takeIf { !actions.showRetryOnly && confirmFor == issue.kind }?.let { pending ->
        val masterKeyLost = issue.kind == CriticalSecretKind.MASTER_KEY_LOST
        RecoveryConfirmDialog(pending, identity = actions.allowIdentityReset, masterKeyLost = masterKeyLost, onDismiss = { confirm = null }) {
            confirm = null
            if (pending == RecoveryConfirm.RESTORE) pickBackup() else recovery.createNew(confirmed = issue.kind)
        }
    }
}

@Composable
private fun RecoveryExplanation(issue: CorruptedSecretIssue, actions: SecretRecoveryActions) {
    val masterKeyLost = issue.kind == CriticalSecretKind.MASTER_KEY_LOST
    val title = when {
        issue.kind == CriticalSecretKind.DB_UNREADABLE -> R.string.recovery_db_unreadable_title
        masterKeyLost -> R.string.misc_recovery_master_key_title
        issue.recoverable -> R.string.ui_uloziste_klicu_je_docasne_nedostupne
        else -> R.string.ui_obnova_poskozeneho_sifrovaciho_klice
    }
    val text = recoveryText(issue)
    val hint = when {
        RecoveryPolicy.waitingForReboot(issue) -> R.string.misc_recovery_restart_phone_hint
        actions.showRetryOnly -> R.string.recovery_wait_hint
        actions.allowIdentityReset -> R.string.recovery_identity_options_hint
        masterKeyLost -> R.string.misc_recovery_master_key_options_hint
        else -> R.string.recovery_db_options_hint
    }
    Text(stringResource(title), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MineralOnSurfaceVariantDark)
    Text(stringResource(hint), style = MaterialTheme.typography.bodyMedium, color = MineralOnSurfaceVariantDark)
}

@Composable
private fun recoveryText(issue: CorruptedSecretIssue): String = when {
    issue.kind == CriticalSecretKind.DB_UNREADABLE -> stringResource(R.string.recovery_db_unreadable_text, issue.detail ?: issue.error)
    issue.kind == CriticalSecretKind.MASTER_KEY_LOST -> stringResource(R.string.misc_recovery_master_key_text)
    issue.recoverable -> stringResource(R.string.recovery_transient_text, issue.secretName, issue.error)
    issue.kind == CriticalSecretKind.DB_KEY -> stringResource(R.string.recovery_db_key_text, issue.secretName, issue.error)
    else -> stringResource(R.string.recovery_identity_text, issue.secretName, issue.error)
}

@Composable
private fun RetryButton(state: RecoveryUiState, onRetry: () -> Unit) {
    val label = when {
        state.step == RecoveryStep.RETRYING -> R.string.recovery_checking
        state.step == RecoveryStep.RESTORING -> R.string.recovery_step_restoring
        state.step == RecoveryStep.RESETTING -> R.string.recovery_step_resetting
        state.databaseReplaced -> R.string.recovery_continue_without_restore
        else -> R.string.ui_zkusit_znovu
    }
    Button(onClick = onRetry, enabled = !state.busy, modifier = Modifier.fillMaxWidth()) { Text(stringResource(label)) }
}

@Composable
private fun RestoreFromBackup(pass: String, busy: Boolean, onPassChange: (String) -> Unit, onRestore: () -> Unit) {
    OutlinedTextField(
        value = pass,
        onValueChange = onPassChange,
        label = { Text(stringResource(R.string.ui_heslo_k_zaloze_p4bk)) },
        visualTransformation = PasswordVisualTransformation(),
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, autoCorrectEnabled = false),
        singleLine = true,
        enabled = !busy,
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedButton(onClick = onRestore, enabled = !busy && pass.isNotEmpty(), modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.recovery_restore_into_new_db))
    }
}

@Composable
private fun RecoveryStatus(state: RecoveryUiState) {
    val problem = state.problem ?: return
    val text = listOfNotNull(
        stringResource(recoveryProblemText(problem)),
        state.detail?.let { stringResource(R.string.backup_detail, it) },
    ).joinToString("\n")
    Text(text, style = MaterialTheme.typography.bodySmall, color = RecoveryDanger)
}

@StringRes
internal fun recoveryProblemText(problem: RecoveryProblem): Int = when (problem) {
    RecoveryProblem.STILL_FAILING -> R.string.recovery_problem_still_failing
    RecoveryProblem.NOT_ALLOWED -> R.string.recovery_problem_not_allowed
    RecoveryProblem.PASSPHRASE_MISSING -> R.string.backup_problem_passphrase_missing
    RecoveryProblem.BACKUP_UNREADABLE -> R.string.recovery_problem_backup_unreadable
    RecoveryProblem.BACKUP_REJECTED -> R.string.recovery_problem_backup_rejected
    RecoveryProblem.RESTORE_FAILED -> R.string.recovery_problem_restore_failed
    RecoveryProblem.RESET_FAILED -> R.string.recovery_problem_reset_failed
    RecoveryProblem.KEYSTORE_UNAVAILABLE -> R.string.misc_recovery_problem_keystore_unavailable
}

@Composable
private fun RecoveryConfirmDialog(
    pending: RecoveryConfirm,
    identity: Boolean,
    masterKeyLost: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    val (title, text, action) = when {
        pending == RecoveryConfirm.RESTORE && masterKeyLost ->
            Triple(R.string.recovery_restore_confirm_title, R.string.misc_recovery_master_key_restore_confirm_text, R.string.recovery_choose_backup)
        pending == RecoveryConfirm.RESTORE ->
            Triple(R.string.recovery_restore_confirm_title, R.string.recovery_restore_confirm_text, R.string.recovery_choose_backup)
        masterKeyLost ->
            Triple(R.string.misc_recovery_master_key_start_over_title, R.string.misc_recovery_master_key_start_over_text, R.string.recovery_new_db_confirm)
        identity ->
            Triple(R.string.recovery_new_identity_confirm_title, R.string.recovery_new_identity_confirm_text, R.string.recovery_new_identity_confirm)
        else -> Triple(R.string.recovery_new_db_confirm_title, R.string.recovery_new_db_confirm_text, R.string.recovery_new_db_confirm)
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(title)) },
        text = { Text(stringResource(text)) },
        confirmButton = {
            TextButton(onClick = onConfirm) { Text(stringResource(action), color = RecoveryDanger, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_zrusit)) } },
    )
}
