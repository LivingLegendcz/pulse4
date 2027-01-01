@file:Suppress("FunctionNaming", "MagicNumber")

package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.GuardianSuccessionRequiredException
import app.pulse4.android.di.IdentityKeys
import app.pulse4.android.di.InPersonOutcome
import app.pulse4.android.di.OwnRotationPhase
import app.pulse4.android.di.RotationBlock
import app.pulse4.android.di.RotationContactState
import app.pulse4.android.di.RotationProgress
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.TakeoverPhase
import app.pulse4.android.di.TakeoverState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Review I-01 / G-01: the own identity in the settings. What came of a takeover, the change of the own key (a signed
 * rotation every contact follows), and "this is the new identity of X" for a contact who lost a phone without a
 * backup and was paired again in person through the ordinary pairing.
 */

private val CardSoft = Color(0xFFCBD5E1)
private val CardMuted = Color(0xFF94A3B8)
private val CardAccent = Color(0xFF2DD4BF)
private val CardWarn = Color(0xFFF59E0B)
private val CardDanger = Color(0xFFF43F5E)
private const val SHORT_ID = 8
private const val REFRESH_MS = 5_000L
private const val DONE_NOTE_MS = 30L * 24 * 3600 * 1000

private data class IdentityCardInfo(
    val selfId: String?,
    val takeover: TakeoverState?,
    val block: RotationBlock,
    val progress: RotationProgress?,
    val switchedAtMs: Long?,
    val contacts: List<ContactRow>,
    /** A backup that moves the identity was saved and the phone uses the identity again (review G-01). */
    val moveBackupAtMs: Long? = null,
    /** After a recovery, until confirmed: whom the restored identity shares with (`null` = nothing is held). */
    val heldSharing: List<String>? = null,
)

private fun loadIdentityCard(sl: ServiceLocator): IdentityCardInfo {
    val selfId = sl.identitySecrets.seed()?.let { IdentityKeys.of(it).id }
    return IdentityCardInfo(
        selfId = selfId,
        takeover = sl.identityTransfer.takeover(),
        block = sl.identity.rotationBlock(),
        progress = sl.identity.rotationProgress(),
        switchedAtMs = sl.identity.ownRotation()?.takeIf { it.followUpDone }?.switchedAtMs,
        contacts = sl.db.contacts().allNow().filter { it.identity != selfId },
        moveBackupAtMs = app.pulse4.android.di.IdentityTransfer.moveBackupAtLarge(sl.settings::getRaw),
        heldSharing = if (!app.pulse4.android.di.IdentityTransfer.sharingHeld(sl.settings::getRaw)) null else
            app.pulse4.android.di.IdentityTransfer.restoredSharingNames(
                selfId, sl.shareService.grants(), sl.shareService.groups(), sl.db.contacts().allNow().associate { it.identity to it.displayName },
            ),
    )
}

/** Settings → privacy and backup: the own identity. */
@Composable
internal fun IdentityCard(sl: ServiceLocator) {
    var tick by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val info by io(tick) { loadIdentityCard(sl) }
    val current = info ?: return
    LaunchedEffect(current.progress?.phase) {
        while (current.progress?.phase == OwnRotationPhase.SENDING) {
            delay(REFRESH_MS)
            tick++
        }
    }
    val refresh: (String?) -> Unit = { text ->
        notice = text
        tick++
    }
    IdentityPanel {
        Text(stringResource(R.string.identity_card_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        current.selfId?.let {
            Text(stringResource(R.string.identity_card_text, it.take(SHORT_ID)), style = MaterialTheme.typography.bodySmall, color = CardSoft)
        }
        Spacer(Modifier.height(8.dp))
        IdentityAwayBanner(sl) { refresh(null) }
        current.moveBackupAtMs?.let { MoveBackupAdvice(sl, it, canRotate = current.block == RotationBlock.NONE) { refresh(null) } }
        current.heldSharing?.let { names -> current.takeover?.let { RestoredSharingCheck(sl, it, names, refresh) } }
        current.takeover?.takeIf { it.phase == TakeoverPhase.DONE && !it.acknowledged }?.let { TakeoverAdvice(sl, it, current.block, refresh) }
        RotationSection(sl, current, refresh)
        notice?.let {
            Spacer(Modifier.height(6.dp))
            Text(it, style = MaterialTheme.typography.bodySmall, color = CardAccent)
        }
    }
    InPersonPanel(sl, current.contacts, refresh)
}

/** After a recovery: nothing shared leaves the phone until the user has seen whom the backup shares with. */
@Composable
private fun RestoredSharingCheck(sl: ServiceLocator, takeover: TakeoverState, names: List<String>, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    val day = remember(takeover.backupCreatedAtMs) {
        java.time.format.DateTimeFormatter.ofLocalizedDate(java.time.format.FormatStyle.MEDIUM)
            .format(java.time.Instant.ofEpochMilli(takeover.backupCreatedAtMs).atZone(java.time.ZoneId.systemDefault()).toLocalDate())
    }
    Text(stringResource(R.string.identity_recovery_sharing_held, day), style = MaterialTheme.typography.bodySmall, color = CardWarn)
    Text(
        if (names.isEmpty()) stringResource(R.string.identity_recovery_sharing_none)
        else stringResource(R.string.identity_recovery_sharing_list, names.joinToString(", ")),
        style = MaterialTheme.typography.bodySmall,
        color = CardSoft,
    )
    TextButton(onClick = {
        scope.launch {
            withContext(Dispatchers.IO) { sl.identityTransfer.confirmRestoredSharing() }
            refresh(null)
        }
    }) { Text(stringResource(R.string.identity_recovery_sharing_confirm), color = CardAccent) }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun TakeoverAdvice(sl: ServiceLocator, takeover: TakeoverState, block: RotationBlock, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    Text(
        stringResource(if (takeover.recovered) R.string.identity_after_recovery else R.string.identity_after_move),
        style = MaterialTheme.typography.bodySmall,
        color = if (takeover.recovered) CardWarn else CardSoft,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        TextButton(onClick = {
            scope.launch {
                withContext(Dispatchers.IO) { sl.identityTransfer.acknowledgeTakeover() }
                refresh(null)
            }
        }) { Text(stringResource(R.string.identity_ok), color = CardMuted) }
        if (takeover.recovered && block == RotationBlock.NONE) StartRotationButton(sl, refresh)
    }
    Spacer(Modifier.height(6.dp))
}

@Composable
private fun RotationSection(sl: ServiceLocator, info: IdentityCardInfo, refresh: (String?) -> Unit) {
    val progress = info.progress
    when {
        progress == null -> when (info.block) {
            RotationBlock.NONE -> if (info.takeover?.let { it.recovered && !it.acknowledged } != true) StartRotationButton(sl, refresh)
            RotationBlock.SUPERVISED_CHILD -> Note(R.string.identity_rotation_blocked_child)
            RotationBlock.HANDED_OVER -> Note(R.string.identity_rotation_blocked_away)
            RotationBlock.NO_IDENTITY, RotationBlock.IN_PROGRESS -> Unit
        }
        progress.phase == OwnRotationPhase.SENDING -> RotationProgressView(sl, progress, refresh)
        progress.phase == OwnRotationPhase.SWITCH_REQUESTED -> {
            Note(R.string.identity_rotation_restart)
            val context = LocalContext.current
            Button(onClick = { restartApp(context, sl.settings) }) { Text(stringResource(R.string.identity_restart_now)) }
        }
        info.switchedAtMs == null -> Note(R.string.identity_rotation_finishing)
        System.currentTimeMillis() - info.switchedAtMs < DONE_NOTE_MS -> Note(R.string.identity_rotation_done)
    }
}

@Composable
private fun Note(text: Int, color: Color = CardSoft) {
    Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = color)
}

@Composable
private fun StartRotationButton(sl: ServiceLocator, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var asking by rememberSaveable { mutableStateOf(false) }
    var checking by rememberSaveable { mutableStateOf(false) }
    val failed = stringResource(R.string.identity_action_failed, "%s")
    OutlinedButton(onClick = { asking = true }) { Text(stringResource(R.string.identity_rotate)) }
    ButtonNote(stringResource(R.string.note_key_change))
    // Every contact follows the new key: the phone's screen lock is asked before anything starts.
    OwnerCheck(checking, R.string.identity_owner_check_rotation) { confirmed ->
        checking = false
        if (confirmed) {
            scope.launch {
                val result = withContext(Dispatchers.IO) { sl.identity.startRotation() }
                refresh(result.exceptionOrNull()?.let { failed.format(it.message.orEmpty()) })
            }
        }
    }
    if (asking) {
        IdentityDialog(
            title = R.string.identity_rotate_title,
            text = stringResource(R.string.identity_rotate_text),
            confirm = R.string.identity_rotate_confirm,
            onConfirm = {
                asking = false
                checking = true
            },
            onDismiss = { asking = false },
        )
    }
}

@Composable
private fun RotationProgressView(sl: ServiceLocator, progress: RotationProgress, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var forcing by rememberSaveable { mutableStateOf(false) }
    val total = progress.contacts.size
    Text(
        pluralStringResource(R.plurals.identity_rotation_progress, total, progress.applied, total),
        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White,
    )
    progress.contacts.forEach { c ->
        val (label, color) = when (c.state) {
            RotationContactState.APPLIED -> R.string.identity_rotation_applied to CardAccent
            RotationContactState.WAITING -> R.string.identity_rotation_waiting to CardMuted
            RotationContactState.REFUSED -> R.string.identity_rotation_refused to CardDanger
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            val ward = if (c.ward) " (" + stringResource(R.string.identity_rotation_ward) + ")" else ""
            Text(c.name.ifBlank { c.id.take(SHORT_ID) } + ward, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = CardSoft)
            Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = color)
        }
    }
    if (progress.wardBehind) Note(R.string.identity_rotation_ward_behind, CardWarn)
    // Review H2-V01: members of shared circles reached through an admin's keys are told too; the switch does not wait for them.
    if (progress.circleMembers > 0) {
        val told = pluralStringResource(R.plurals.identity_rotation_circle_members, progress.circleMembers, progress.circleMembers)
        Text(told, style = MaterialTheme.typography.bodySmall, color = CardMuted)
    }
    val switch: (Boolean) -> Unit = { force ->
        scope.launch {
            withContext(Dispatchers.IO) { sl.identity.requestSwitch(force) }
            refresh(null)
        }
    }
    // Nothing has left the phone yet: the change can still be cancelled, and a switch would throw the notices away.
    val waitingToSend = progress.cancellableUntilMs?.takeIf { progress.cancellable && progress.recipients > 0 }
    CancelWindowNote(waitingToSend)
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        when {
            waitingToSend != null -> Unit
            progress.complete -> Button(onClick = { switch(false) }) { Text(stringResource(R.string.identity_rotation_switch)) }
            else -> OutlinedButton(onClick = { forcing = true }) { Text(stringResource(R.string.identity_rotation_force)) }
        }
        if (progress.cancellable) {
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { sl.identity.cancelRotation() }
                    refresh(null)
                }
            }) { Text(stringResource(R.string.identity_rotation_cancel), color = CardMuted) }
        }
    }
    if (waitingToSend == null) ButtonNote(stringResource(R.string.note_key_switch))
    if (forcing) {
        IdentityDialog(
            title = R.string.identity_rotation_force_title,
            text = stringResource(R.string.identity_rotation_force_text),
            confirm = R.string.identity_rotation_force,
            danger = true,
            onConfirm = { forcing = false; switch(true) },
            onDismiss = { forcing = false },
        )
    }
}

/** Until when the started change of the key can still be cancelled (the notices leave the phone then); nothing once they left. */
@Composable
private fun CancelWindowNote(untilMs: Long?) {
    if (untilMs == null) return
    val time = java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(untilMs))
    Text(stringResource(R.string.identity_rotation_cancel_until, time), style = MaterialTheme.typography.bodySmall, color = CardWarn)
}

// ---------------------------------------------------------------------------------------------------------------------
// "This is the new identity of X"
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun InPersonPanel(sl: ServiceLocator, contacts: List<ContactRow>, refresh: (String?) -> Unit) {
    if (contacts.size < 2) return
    var choosing by rememberSaveable { mutableStateOf(false) }
    IdentityPanel {
        Text(stringResource(R.string.identity_inperson_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        Text(stringResource(R.string.identity_inperson_text), style = MaterialTheme.typography.bodySmall, color = CardSoft)
        OutlinedButton(onClick = { choosing = true }) { Text(stringResource(R.string.identity_inperson_action)) }
    }
    if (choosing) InPersonDialog(sl, contacts, onClose = { choosing = false }, refresh = refresh)
}

@Composable
private fun InPersonDialog(sl: ServiceLocator, contacts: List<ContactRow>, onClose: () -> Unit, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var newId by rememberSaveable { mutableStateOf<String?>(null) }
    var oldId by rememberSaveable { mutableStateOf<String?>(null) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var checking by rememberSaveable { mutableStateOf(false) }
    val paired = remember(contacts) { contacts.filter { it.verifiedAtMs > 0 }.sortedByDescending { it.verifiedAtMs } }
    val nameOf: (String?) -> String = { id -> contacts.firstOrNull { it.identity == id }?.displayName?.ifBlank { null } ?: id.orEmpty().take(SHORT_ID) }
    val texts = InPersonTexts(
        done = stringResource(R.string.identity_inperson_done),
        doneChild = stringResource(R.string.identity_inperson_done_child),
        guardian = stringResource(R.string.identity_inperson_guardian),
        failed = stringResource(R.string.identity_action_failed, "%s"),
    )
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = CardSoft,
        title = { Text(stringResource(R.string.identity_inperson_title), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                if (paired.isEmpty()) {
                    Note(R.string.identity_inperson_none)
                    AddContactButton()
                }
                ContactChoice(R.string.identity_inperson_new, paired, newId) { newId = it; if (oldId == it) oldId = null }
                Spacer(Modifier.height(8.dp))
                ContactChoice(R.string.identity_inperson_old, contacts.filter { it.identity != newId }, oldId) { oldId = it }
            }
        },
        confirmButton = {
            Button(enabled = newId != null && oldId != null, onClick = { confirming = true }) {
                Text(stringResource(R.string.identity_inperson_confirm))
            }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.ui_zrusit), color = CardMuted) } },
    )
    // Audit 2026-12-22 (9, finding 40): moving a contact to another identity asks for the screen lock, as the key
    // rotation and the identity resume do.
    OwnerCheck(checking, R.string.identity_owner_check_merge) { confirmed ->
        checking = false
        val n = newId
        val o = oldId
        if (confirmed && n != null && o != null) {
            onClose()
            scope.launch {
                val result = withContext(Dispatchers.IO) { sl.identity.confirmNewIdentity(o, n) }
                refresh(texts.describe(result))
            }
        }
    }
    if (confirming) {
        val n = newId
        val o = oldId
        AlertDialog(
            onDismissRequest = { confirming = false },
            containerColor = Color(0xFF0A101B),
            titleContentColor = Color.White,
            textContentColor = CardSoft,
            title = { Text(stringResource(R.string.identity_inperson_confirm_title, nameOf(n), nameOf(o)), fontWeight = FontWeight.ExtraBold) },
            text = { DialogText(stringResource(R.string.identity_inperson_confirm_text, nameOf(o)), style = MaterialTheme.typography.bodySmall) },
            confirmButton = {
                Button(onClick = {
                    confirming = false
                    if (n != null && o != null) checking = true
                }) { Text(stringResource(R.string.identity_inperson_confirm)) }
            },
            dismissButton = { TextButton(onClick = { confirming = false }) { Text(stringResource(R.string.ui_zrusit), color = CardMuted) } },
        )
    }
}

private class InPersonTexts(val done: String, val doneChild: String, val guardian: String, val failed: String) {
    fun describe(result: Result<InPersonOutcome>): String = result.fold(
        onSuccess = { if (it == InPersonOutcome.MERGED_CHILD_LINK_ENDED) doneChild else done },
        onFailure = { if (it is GuardianSuccessionRequiredException) guardian else failed.format(it.message.orEmpty()) },
    )
}

/** A short list of contacts to pick one from. */
@Composable
internal fun ContactChoice(label: Int, contacts: List<ContactRow>, selected: String?, onSelect: (String) -> Unit) {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White)
    contacts.forEach { c ->
        Row(
            Modifier.fillMaxWidth().selectable(selected = c.identity == selected, role = Role.RadioButton) { onSelect(c.identity) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = c.identity == selected, onClick = null, modifier = Modifier.padding(end = 8.dp))
            Column(Modifier.weight(1f)) {
                Text(c.displayName.ifBlank { c.identity.take(SHORT_ID) }, style = MaterialTheme.typography.bodySmall, color = CardSoft)
                Text(c.identity.take(SHORT_ID), style = MaterialTheme.typography.labelSmall, color = CardMuted)
            }
        }
    }
}
