@file:Suppress("FunctionNaming", "MagicNumber", "TooManyFunctions")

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
import androidx.compose.material3.Text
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.MajorityNotice
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.SuccessionNotice
import app.pulse4.android.di.SuccessionRefusedException
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.MajorityState
import app.pulse4.sharing.MajorityStatus
import app.pulse4.sharing.MinorityEndPolicy
import app.pulse4.sharing.SuccessionCheck
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.ui.GivenNames
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/*
 * Review B-05 in Settings → Family. The child's phone: the hint to add a second guardian, replacing a guardian who lost
 * the phone (in person, with a veto period) and the end of the supervision by the birth date. The guardian's phone:
 * the notices of both, with "refuse" and "object".
 */

private val FcSoft = Color(0xFFCBD5E1)
private val FcMuted = Color(0xFF94A3B8)
private val FcAccent = Color(0xFF2DD4BF)
private val FcWarn = Color(0xFFF59E0B)
private val FcDanger = Color(0xFFF43F5E)
private const val FC_SHORT_ID = 8
private const val FC_REFRESH_MS = 20_000L
private const val DAY_MS = 24L * 3600 * 1000

/** Finished successions and settled notices stay visible this long; the system notification about one lives as long. */
private const val RECENT_MS = app.pulse4.android.notify.FAMILY_NOTICE_RECENT_MS

private data class FamilyContinuityInfo(
    val selfId: String,
    val secondPrompt: Boolean,
    /** Child: the guardians a succession can replace. */
    val guardians: List<String>,
    val successions: List<GuardianSuccession>,
    val majority: MajorityState?,
    /** Child: the guardians whose phones have to confirm the claim before the objection period can run out. */
    val majorityGuardians: Set<String>,
    val successionNotices: List<SuccessionNotice>,
    val majorityNotices: List<MajorityNotice>,
    val contacts: List<ContactRow>,
) {
    fun name(id: String, hint: String? = null): String =
        contacts.firstOrNull { it.identity == id }?.displayName?.takeIf { it.isNotBlank() }
            ?: hint?.takeIf { it.isNotBlank() }
            ?: id.take(FC_SHORT_ID)
}

private fun loadFamilyContinuity(sl: ServiceLocator, ageState: AgeState): FamilyContinuityInfo {
    val fc = sl.familyContinuity
    val self = sl.bridge.ensureStarted().deliveryHash
    val minor = ageState == AgeState.MINOR
    return FamilyContinuityInfo(
        selfId = self,
        secondPrompt = minor && fc.secondGuardianPromptVisible(),
        guardians = if (minor) fc.guardianLinks(self).map { it.parentId }.distinct() else emptyList(),
        successions = fc.successions(),
        majority = fc.majority(),
        majorityGuardians = if (minor) fc.majorityGuardians(self) else emptySet(),
        successionNotices = fc.successionNotices(),
        majorityNotices = fc.majorityNotices(),
        contacts = sl.db.contacts().allNow(),
    )
}

private fun daysLeft(ms: Long): Int = ((ms + DAY_MS - 1) / DAY_MS).toInt()

/** Settings → Family: everything of review B-05 on this phone, child or guardian. */
@Composable
internal fun FamilyContinuitySections(sl: ServiceLocator, ageState: AgeState, onNotice: (String) -> Unit) {
    var tick by remember { mutableStateOf(0) }
    val info by io(tick to ageState) { runCatchingCancellable { loadFamilyContinuity(sl, ageState) }.getOrNull() }
    LaunchedEffect(Unit) {
        while (true) {
            delay(FC_REFRESH_MS)
            tick++
        }
    }
    val current = info ?: return
    val refresh: (String?) -> Unit = { text ->
        text?.let(onNotice)
        tick++
    }
    val now = System.currentTimeMillis()
    if (ageState == AgeState.MINOR) {
        if (current.secondPrompt) SecondGuardianCard(sl, refresh)
        if (current.guardians.isNotEmpty() || current.successions.isNotEmpty()) SuccessionCard(sl, current, now, refresh)
    }
    MajorityChildCard(current, ageState, now)
    SuccessionNoticesCard(sl, current, now, refresh)
    MajorityNoticesCard(sl, current, now, refresh)
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: second guardian
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun SecondGuardianCard(sl: ServiceLocator, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    IdentityPanel(FcWarn.copy(alpha = 0.45f)) {
        Title(R.string.second_guardian_title)
        Text(stringResource(R.string.second_guardian_text), style = MaterialTheme.typography.bodySmall, color = FcSoft)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { sl.familyContinuity.snoozeSecondGuardianPrompt() }
                    refresh(null)
                }
            }) { Text(stringResource(R.string.second_guardian_later), color = FcAccent) }
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { sl.familyContinuity.dismissSecondGuardianPrompt() }
                    refresh(null)
                }
            }) { Text(stringResource(R.string.second_guardian_dismiss), color = FcMuted) }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: replacing a guardian
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun SuccessionCard(sl: ServiceLocator, info: FamilyContinuityInfo, now: Long, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var choosing by rememberSaveable { mutableStateOf(false) }
    val vetoDays = daysLeft(GuardianSuccessionPolicy.VETO_WINDOW_MS)
    val shown = info.successions.filter { it.status == SuccessionStatus.WAITING || now - (it.finishedAtMs ?: 0L) < RECENT_MS }
    IdentityPanel {
        Title(R.string.succession_title)
        Text(pluralStringResource(R.plurals.succession_text, vetoDays, vetoDays), style = MaterialTheme.typography.bodySmall, color = FcSoft)
        shown.forEach { s ->
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(
                        stringResource(R.string.succession_row, info.name(s.oldGuardianId, s.oldGuardianName), info.name(s.newGuardianId, s.newGuardianName)),
                        style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White,
                    )
                    SuccessionStatusText(s)
                }
                if (s.status == SuccessionStatus.WAITING) {
                    TextButton(onClick = {
                        scope.launch {
                            withContext(Dispatchers.IO) { sl.familyContinuity.cancelSuccession(s.id) }
                            refresh(null)
                        }
                    }) { Text(stringResource(R.string.succession_cancel), color = FcMuted) }
                }
            }
        }
        if (info.guardians.isNotEmpty()) {
            Spacer(Modifier.height(6.dp))
            OutlinedButton(onClick = { choosing = true }) { Text(stringResource(R.string.succession_action)) }
        }
    }
    if (choosing) SuccessionDialog(sl, info, onClose = { choosing = false }, refresh = refresh)
}

@Composable
private fun SuccessionStatusText(s: GuardianSuccession) {
    val (text, color) = when (s.status) {
        SuccessionStatus.WAITING -> {
            val left = GuardianSuccessionPolicy.remainingMs(s)
            val days = daysLeft(left)
            val daysText = pluralStringResource(R.plurals.succession_days_left, days, days)
            when {
                // Audit 10 (4): the period is over, but the guardian who confirmed has not been heard from since.
                left == 0L && GuardianSuccessionPolicy.waitingToHearMs(s, s.delivery?.watch?.keys.orEmpty()) > 0L ->
                    stringResource(R.string.succession_status_hearing) to FcWarn
                left == 0L -> stringResource(R.string.succession_status_confirming) to FcWarn
                // No guardian's phone confirmed the notice yet: the wait is the long one, and the child should know why.
                s.delivery?.informedAtMs == null -> stringResource(R.string.succession_status_unconfirmed, daysText) to FcWarn
                else -> stringResource(R.string.succession_status_waiting, daysText) to FcWarn
            }
        }
        SuccessionStatus.COMPLETED -> stringResource(R.string.succession_status_completed) to FcAccent
        SuccessionStatus.VETOED -> stringResource(R.string.succession_status_vetoed) to FcDanger
        SuccessionStatus.CANCELLED -> stringResource(R.string.succession_status_cancelled) to FcMuted
    }
    Text(text, style = MaterialTheme.typography.labelSmall, color = color)
}

private fun successionCheckText(check: SuccessionCheck): Int? = when (check) {
    SuccessionCheck.OK -> null
    SuccessionCheck.NOT_A_MINOR -> R.string.succession_check_not_a_minor
    SuccessionCheck.NOT_A_GUARDIAN -> R.string.succession_check_not_a_guardian
    SuccessionCheck.INVALID_SUCCESSOR -> R.string.succession_check_invalid_successor
    SuccessionCheck.PREVIOUSLY_REMOVED -> R.string.succession_check_previously_removed
    SuccessionCheck.ALREADY_WAITING -> R.string.succession_check_already_waiting
    SuccessionCheck.RECENTLY_REFUSED -> R.string.succession_check_recently_refused
    SuccessionCheck.REFUSED_AS_GUARDIAN -> R.string.succession_check_refused_as_guardian
}

@Composable
private fun SuccessionDialog(sl: ServiceLocator, info: FamilyContinuityInfo, onClose: () -> Unit, refresh: (String?) -> Unit) {
    val scope = rememberCoroutineScope()
    var oldId by rememberSaveable { mutableStateOf<String?>(null) }
    var newId by rememberSaveable { mutableStateOf<String?>(null) }
    val olds = remember(info) { info.guardians.map { it to info.name(it) } }
    val news = remember(info, oldId) {
        info.contacts
            .filter { it.verifiedAtMs > 0 && it.identity != info.selfId && it.identity != oldId }
            .sortedByDescending { it.verifiedAtMs }
            .map { it.identity to info.name(it.identity) }
    }
    // The answer is kept with the pair it is for: a changed pick never shows the previous pair's answer.
    val checked by io(oldId to newId) {
        val o = oldId
        val n = newId
        val answer = if (o == null || n == null) null else sl.familyContinuity.checkSuccession(o, n)
        (o to n) to answer
    }
    val check = checked?.takeIf { it.first == (oldId to newId) }?.second
    val texts = SuccessionTexts(
        started = stringResource(R.string.succession_started),
        failed = stringResource(R.string.identity_action_failed, "%s"),
        refused = SuccessionCheck.entries.associateWith { c -> successionCheckText(c)?.let { stringResource(it) } },
    )
    AlertDialog(
        onDismissRequest = onClose,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = FcSoft,
        title = { Text(stringResource(R.string.succession_title), fontWeight = FontWeight.ExtraBold) },
        text = {
            SuccessionChoices(
                olds = olds,
                news = news,
                oldId = oldId,
                newId = newId,
                check = check,
                onOld = { picked ->
                    oldId = picked
                    if (newId == picked) newId = null
                },
                onNew = { newId = it },
            )
        },
        confirmButton = {
            Button(enabled = check == SuccessionCheck.OK, onClick = {
                val o = oldId
                val n = newId
                onClose()
                if (o != null && n != null) {
                    scope.launch {
                        val result = withContext(Dispatchers.IO) { sl.familyContinuity.startSuccession(o, n) }
                        refresh(texts.describe(result.map { }))
                    }
                }
            }) { Text(stringResource(R.string.succession_start)) }
        },
        dismissButton = { TextButton(onClick = onClose) { Text(stringResource(R.string.ui_zrusit), color = FcMuted) } },
    )
}

@Composable
private fun SuccessionChoices(
    olds: List<Pair<String, String>>,
    news: List<Pair<String, String>>,
    oldId: String?,
    newId: String?,
    check: SuccessionCheck?,
    onOld: (String) -> Unit,
    onNew: (String) -> Unit,
) {
    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
        IdChoice(R.string.succession_old, olds, oldId, onOld)
        Spacer(Modifier.height(8.dp))
        if (news.isEmpty()) {
            Text(stringResource(R.string.identity_inperson_none), style = MaterialTheme.typography.bodySmall, color = FcWarn)
        } else {
            IdChoice(R.string.succession_new, news, newId, onNew)
        }
        check?.let(::successionCheckText)?.let {
            Spacer(Modifier.height(6.dp))
            Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = FcDanger)
        }
    }
}

private class SuccessionTexts(val started: String, val failed: String, val refused: Map<SuccessionCheck, String?>) {
    fun describe(result: Result<Unit>): String = result.fold(
        onSuccess = { started },
        onFailure = { e -> (e as? SuccessionRefusedException)?.let { refused[it.check] } ?: failed.format(e.message.orEmpty()) },
    )
}

/** A short list of identities (id to name) to pick one from. */
@Composable
private fun IdChoice(label: Int, options: List<Pair<String, String>>, selected: String?, onSelect: (String) -> Unit) {
    Text(stringResource(label), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color.White)
    options.forEach { (id, name) ->
        Row(
            Modifier.fillMaxWidth().selectable(selected = id == selected, role = Role.RadioButton) { onSelect(id) },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            RadioButton(selected = id == selected, onClick = null, modifier = Modifier.padding(end = 8.dp))
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.bodySmall, color = FcSoft)
                Text(id.take(FC_SHORT_ID), style = MaterialTheme.typography.labelSmall, color = FcMuted)
            }
        }
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Child: end of the supervision by the birth date
// ---------------------------------------------------------------------------------------------------------------------

private enum class MajorityChildState { CLAIMED, OBJECTED, RELEASED }

/** What the child's phone shows of its claim: a release only for a while after it, the rest while still a minor. */
private fun majorityChildState(state: MajorityState, ageState: AgeState, now: Long): MajorityChildState? = when {
    state.claim.status == MajorityStatus.RELEASED ->
        MajorityChildState.RELEASED.takeIf { ageState == AgeState.ADULT && now - state.elapsed.lastWallMs < RECENT_MS }
    ageState != AgeState.MINOR -> null
    state.objectedBy != null -> MajorityChildState.OBJECTED
    else -> MajorityChildState.CLAIMED
}

@Composable
private fun MajorityChildCard(info: FamilyContinuityInfo, ageState: AgeState, now: Long) {
    val state = info.majority
    val shown = state?.let { majorityChildState(it, ageState, now) }
    if (state == null || shown == null) return
    val (text, color) = when (shown) {
        MajorityChildState.RELEASED -> stringResource(R.string.majority_released) to FcAccent
        MajorityChildState.OBJECTED -> stringResource(R.string.majority_objected) to FcWarn
        MajorityChildState.CLAIMED -> {
            // The period runs only once every guardian's phone confirmed the claim; until then the card names who is missing.
            val left = MinorityEndPolicy.remainingMs(state, info.majorityGuardians)
            if (left == 0L && MinorityEndPolicy.waitingToHearMs(state, info.majorityGuardians) > 0L) {
                // Audit 10 (27): the period is over, but a guardian's phone has not been heard from since.
                stringResource(R.string.majority_hearing) to FcWarn
            } else if (left == null) {
                val missing = MinorityEndPolicy.waitingFor(state, info.majorityGuardians).joinToString(", ") { info.name(it) }
                stringResource(R.string.majority_waiting_for, missing) to FcWarn
            } else {
                val days = daysLeft(left)
                pluralStringResource(R.plurals.majority_claimed, days, days) to FcSoft
            }
        }
    }
    IdentityPanel {
        Title(R.string.majority_notice_title)
        Text(text, style = MaterialTheme.typography.bodySmall, color = color)
    }
}

// ---------------------------------------------------------------------------------------------------------------------
// Guardian: notices of a child's phone
// ---------------------------------------------------------------------------------------------------------------------

@Composable
private fun SuccessionNoticesCard(sl: ServiceLocator, info: FamilyContinuityInfo, now: Long, refresh: (String?) -> Unit) {
    val shown = info.successionNotices.filter { successionNoticeShown(it, now) }
    if (shown.isEmpty()) return
    // Audit 10 (26): the notice the dialog is about is named by its child and its id, never by the id alone.
    var vetoing by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.identity_action_failed, "%s")
    val target = shown.firstOrNull { successionNoticeKey(it) == vetoing }?.succession
    // The proposed identity declines ("not me"); a guardian refuses ("this must not happen").
    val declining = target?.newGuardianId == info.selfId
    IdentityPanel(FcWarn.copy(alpha = 0.45f)) {
        Title(R.string.succession_notice_title)
        shown.forEach { n ->
            Spacer(Modifier.height(6.dp))
            SuccessionNoticeRow(info, n, onVeto = { vetoing = successionNoticeKey(n) })
        }
    }
    target?.let { refused ->
        IdentityDialog(
            title = if (declining) R.string.succession_decline_title else R.string.succession_veto_title,
            text = stringResource(if (declining) R.string.succession_decline_text else R.string.succession_veto_text),
            confirm = R.string.succession_veto,
            danger = true,
            onConfirm = {
                vetoing = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) { sl.familyContinuity.vetoSuccession(refused.childId, refused.id) }
                    refresh(result.exceptionOrNull()?.let { failed.format(it.message.orEmpty()) })
                }
            },
            onDismiss = { vetoing = null },
        )
    }
}

/**
 * Is the notice [n] on the guardian's screen at [now]: while the succession waits, and for a month after it ended.
 * Where this phone knows when it learnt of a completion, the month counts from then (tenth audit, follow-up to
 * finding 4): the date the child's phone wrote says nothing about when the replaced guardian's phone took the
 * notice, and that phone has to show why the child is no longer among the ones it supervises.
 */
internal fun successionNoticeShown(n: SuccessionNotice, now: Long): Boolean =
    n.succession.status == SuccessionStatus.WAITING ||
        now - (n.completedSeenAtMs ?: n.succession.finishedAtMs ?: n.receivedAtMs) < RECENT_MS

/**
 * Names one stored notice on the screen (audit 10, finding 26): the child that sent it and the id it chose. The
 * child's identity is the checked sender's address, which has no `/` in it, so two notices never share a key.
 */
internal fun successionNoticeKey(n: SuccessionNotice): String = "${n.succession.childId}/${n.succession.id}"

/** How a guardian's phone names an identity of a succession notice: [hint] is the name the child's phone wrote. */
internal fun successionNameLabel(contacts: List<ContactRow>, id: String, hint: String?): GivenNames.Label =
    GivenNames.label(id, contacts.associate { it.identity to it.displayName }, hint)

@Composable
private fun givenByChild(info: FamilyContinuityInfo, id: String, hint: String): String {
    // This phone's own identity needs no warning: the sentence is about the person reading it.
    if (id == info.selfId) return info.name(id, hint)
    return when (val l = successionNameLabel(info.contacts, id, hint)) {
        is GivenNames.Own -> l.name
        is GivenNames.Given -> stringResource(R.string.succession_name_from_child, l.name, l.shortId)
        is GivenNames.Unknown -> stringResource(R.string.succession_name_unknown, l.shortId)
    }
}

@Composable
private fun SuccessionNoticeRow(info: FamilyContinuityInfo, n: SuccessionNotice, onVeto: () -> Unit) {
    val s = n.succession
    val child = info.name(s.childId)
    // Ninth audit (14): the two names in the notice were written by the child's phone. Whoever holds that phone
    // could call the new identity "Mom"; next to the button that refuses the replacement, a name this phone does
    // not know from its own contacts is marked as the child's and shown with the start of the address.
    val old = givenByChild(info, s.oldGuardianId, s.oldGuardianName)
    val new = givenByChild(info, s.newGuardianId, s.newGuardianName)
    val status = when (s.status) {
        SuccessionStatus.WAITING -> null
        SuccessionStatus.COMPLETED -> R.string.succession_status_completed
        SuccessionStatus.VETOED -> R.string.succession_status_vetoed
        SuccessionStatus.CANCELLED -> R.string.succession_status_cancelled
    }
    val text = when {
        n.unexpected -> stringResource(R.string.succession_notice_completed_unexpected, child, old, new)
        status != null -> stringResource(R.string.succession_notice_finished, child, old, new, stringResource(status))
        info.selfId == s.newGuardianId -> stringResource(R.string.succession_notice_you_new, child, old)
        info.selfId == s.oldGuardianId -> stringResource(R.string.succession_notice_you_old, child, new)
        else -> stringResource(R.string.succession_notice_waiting, child, old, new)
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = if (n.unexpected) FcWarn else FcSoft)
    LinkEndedLine(n, child)
    when {
        status != null -> Unit
        n.vetoedAtMs != null -> Text(stringResource(R.string.succession_vetoed_by_you), style = MaterialTheme.typography.labelSmall, color = FcMuted)
        else -> TextButton(onClick = onVeto) { Text(stringResource(R.string.succession_veto), color = FcDanger) }
    }
}

/**
 * Tenth audit, follow-up to finding 4: on the replaced guardian's phone the link to the child ended with the
 * completion, and the child is gone from the list of supervised children. The notice says why.
 */
@Composable
private fun LinkEndedLine(n: SuccessionNotice, child: String) {
    if (n.linkEndedAtMs != null) {
        Text(stringResource(R.string.succession_notice_link_ended, child), style = MaterialTheme.typography.bodySmall, color = if (n.unexpected) FcWarn else FcSoft)
    }
}

@Composable
private fun MajorityNoticesCard(sl: ServiceLocator, info: FamilyContinuityInfo, now: Long, refresh: (String?) -> Unit) {
    val shown = info.majorityNotices.filter { n ->
        val settled = n.releasedAtMs ?: n.objectedAtMs
        settled == null || now - settled < RECENT_MS
    }
    if (shown.isEmpty()) return
    var objecting by rememberSaveable { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val failed = stringResource(R.string.identity_action_failed, "%s")
    IdentityPanel(FcWarn.copy(alpha = 0.45f)) {
        Title(R.string.majority_notice_title)
        shown.forEach { n ->
            val child = info.name(n.claim.childId)
            Spacer(Modifier.height(6.dp))
            when {
                n.releasedAtMs != null && n.unexpected ->
                    Text(stringResource(R.string.majority_notice_released_unexpected, child), style = MaterialTheme.typography.bodySmall, color = FcWarn)
                n.releasedAtMs != null ->
                    Text(stringResource(R.string.majority_notice_released, child), style = MaterialTheme.typography.bodySmall, color = FcSoft)
                n.objectedAtMs != null ->
                    Text(stringResource(R.string.majority_notice_objected, child), style = MaterialTheme.typography.bodySmall, color = FcSoft)
                else -> {
                    // The earliest end: the child's phone counts the period from this phone's confirmation, by its own clock.
                    val deadline = formatIdentityDate(n.receivedAtMs + n.claim.objectionWindowMs)
                    Text(stringResource(R.string.majority_notice_claimed, child, deadline), style = MaterialTheme.typography.bodySmall, color = FcSoft)
                    TextButton(onClick = { objecting = n.claim.childId }) { Text(stringResource(R.string.majority_object), color = FcDanger) }
                }
            }
        }
    }
    objecting?.let { childId ->
        IdentityDialog(
            title = R.string.majority_object_title,
            text = stringResource(R.string.majority_object_text),
            confirm = R.string.majority_object,
            danger = true,
            onConfirm = {
                objecting = null
                scope.launch {
                    val result = withContext(Dispatchers.IO) { sl.familyContinuity.objectToMajority(childId) }
                    refresh(result.exceptionOrNull()?.let { failed.format(it.message.orEmpty()) })
                }
            },
            onDismiss = { objecting = null },
        )
    }
}

@Composable
private fun Title(text: Int) {
    Text(stringResource(text), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
}
