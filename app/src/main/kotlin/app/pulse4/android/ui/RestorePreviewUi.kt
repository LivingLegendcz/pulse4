@file:Suppress("FunctionNaming")

package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.IdentityTakeover
import app.pulse4.android.di.RestorePreview
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.TakeoverCheck

private val PreviewSurface = Color(0xFF0A101B)
private val PreviewSoft = Color(0xFFCBD5E1)
private val PreviewMuted = Color(0xFF94A3B8)
private val PreviewDanger = Color(0xFFF43F5E)
private const val PREVIEW_SHORT_ID = 8

/** How a confirmed preview is restored: a plain restore never takes an identity over. */
internal fun restoreModeOf(preview: RestorePreview): IdentityTakeover = when {
    !preview.takeover -> IdentityTakeover.NONE
    preview.plan.takeover == TakeoverCheck.OLD_PHONE_NOT_CONFIRMED -> IdentityTakeover.OLD_PHONE_GONE
    else -> IdentityTakeover.MOVED
}

/**
 * Sixth security audit, finding 15: the chosen backup used to be written into the database the moment the file was
 * picked. Now the card first shows what the backup holds and what restoring it does to the data on this phone, and
 * nothing is written before the user confirms. One dialog per screen that can start a restore; [pass] is the
 * passphrase field of that screen.
 */
@Composable
internal fun RestorePreviewDialog(sl: ServiceLocator, pass: String) {
    val controller = sl.backupController
    val state by controller.state.collectAsStateWithLifecycle()
    val preview = state.preview?.takeIf { !state.busy } ?: return
    val mode = restoreModeOf(preview)
    val gone = mode == IdentityTakeover.OLD_PHONE_GONE
    AlertDialog(
        onDismissRequest = { controller.cancelRestore() },
        containerColor = PreviewSurface,
        titleContentColor = Color.White,
        textContentColor = PreviewSoft,
        title = {
            val title = when (mode) {
                IdentityTakeover.NONE -> R.string.restore_preview_title
                IdentityTakeover.MOVED -> R.string.restore_preview_title_takeover
                IdentityTakeover.OLD_PHONE_GONE -> R.string.identity_old_phone_title
            }
            Text(stringResource(title), fontWeight = FontWeight.ExtraBold)
        },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                restorePreviewLines(preview).forEach { line ->
                    Text(line, style = MaterialTheme.typography.bodySmall)
                    Spacer(Modifier.height(6.dp))
                }
                restorePreviewWarning(preview)?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = PreviewDanger) }
            }
        },
        confirmButton = {
            Button(
                enabled = pass.isNotEmpty(),
                onClick = { controller.confirmRestore(pass.toCharArray(), mode) },
                colors = if (gone) ButtonDefaults.buttonColors(containerColor = PreviewDanger) else ButtonDefaults.buttonColors(),
            ) {
                val label = when (mode) {
                    IdentityTakeover.NONE -> R.string.restore_preview_confirm
                    IdentityTakeover.MOVED -> R.string.restore_preview_confirm_takeover
                    IdentityTakeover.OLD_PHONE_GONE -> R.string.identity_old_phone_confirm
                }
                Text(stringResource(label), fontWeight = FontWeight.Bold)
            }
        },
        dismissButton = { TextButton(onClick = { controller.cancelRestore() }) { Text(stringResource(R.string.ui_zrusit), color = PreviewMuted) } },
    )
}

/** What the backup holds and what its restore does here, one fact per line. */
@Composable
private fun restorePreviewLines(preview: RestorePreview): List<String> {
    val info = preview.plan.info
    val changes = preview.plan.changes
    val identity = info.identity
    val who = identity?.let { it.displayName?.takeIf(String::isNotBlank) ?: it.identityId.take(PREVIEW_SHORT_ID) }
    return listOfNotNull(
        info.createdAtMs?.let { stringResource(R.string.restore_preview_created, formatIdentityDate(it), info.appVersion.orEmpty()) },
        info.counts.takeIf { it.isNotEmpty() }?.let {
            stringResource(R.string.restore_preview_holds, it["observations"] ?: 0, it["activities"] ?: 0)
        },
        if (changes.restored > 0) stringResource(R.string.restore_preview_adds, changes.restored) else stringResource(R.string.restore_preview_adds_nothing),
        changes.alreadyPresent.takeIf { it > 0 }?.let { stringResource(R.string.restore_preview_present, it) },
        stringResource(R.string.restore_preview_keeps),
        changes.hiddenLocally.takeIf { it > 0 }?.let { stringResource(R.string.restore_preview_hides, it) },
        changes.skipped.takeIf { it > 0 }?.let { stringResource(R.string.restore_preview_skips, it) },
        identity?.takeIf { preview.takeover }?.let {
            stringResource(R.string.restore_preview_identity, who.orEmpty(), it.identityId.take(PREVIEW_SHORT_ID), it.contacts, it.familyLinks)
        },
        who?.takeIf { !preview.takeover }?.let { stringResource(R.string.restore_preview_identity_ignored, it) },
    )
}

/** Two phones must never share one identity: what the user has to be sure of before taking it over. */
@Composable
private fun restorePreviewWarning(preview: RestorePreview): String? = when (restoreModeOf(preview)) {
    IdentityTakeover.NONE -> null
    IdentityTakeover.MOVED -> stringResource(R.string.restore_preview_handed_over)
    IdentityTakeover.OLD_PHONE_GONE -> stringResource(R.string.identity_old_phone_text)
}
