package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.SuccessionRefusal
import app.pulse4.android.di.SuccessionRefused
import app.pulse4.android.di.SuccessionView
import app.pulse4.sharing.Group
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Amber = Color(0xFFF59E0B)
private val Sky = Color(0xFF38BDF8)
private val CardBackground = Color(0xFF14161F)
private val BodyText = Color(0xFFE2E8F0)
private const val SHORT_ID_CHARS = 8

/**
 * Review B-13: who runs the circle when its admins went silent. A member may claim the circle, the admins see the
 * claim and can keep their role, everybody sees when the claimant takes over; a sole admin is asked to name a
 * co-admin.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun CircleSuccessionSection(sl: ServiceLocator, group: Group, meId: String, contacts: List<ContactRow>, full: Boolean) {
    var reload by remember { mutableIntStateOf(0) }
    val view by io(Triple(group, meId, reload)) { sl.shareService.succession.view(group, meId, System.currentTimeMillis()) }
    var message by remember { mutableStateOf<String?>(null) }
    var confirmClaim by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val nameOf = { id: String -> contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(SHORT_ID_CHARS) }
    val refusals = mapOf(
        SuccessionRefusal.NOT_ADULT to stringResource(R.string.circles_succession_refused_adult),
        SuccessionRefusal.NO_CIRCLE to stringResource(R.string.circles_succession_refused_no_circle),
        SuccessionRefusal.NOT_NOW to stringResource(R.string.circles_succession_refused_not_now),
        SuccessionRefusal.CLAIM_OVER to stringResource(R.string.circles_succession_refused_claim_over),
    )
    val failed = stringResource(R.string.circles_succession_failed)
    val run = { action: () -> Result<Group>, done: String ->
        scope.launch {
            message = withContext(Dispatchers.IO) {
                action().fold(onSuccess = { done }, onFailure = { e -> refusals[(e as? SuccessionRefused)?.reason] ?: failed })
            }
            reload++
        }
        Unit
    }
    val doneClaim = stringResource(R.string.circles_succession_claim_sent)
    val doneKeep = stringResource(R.string.circles_succession_kept)
    when (val v = view) {
        is SuccessionView.MayClaim -> SuccessionCard(
            title = stringResource(R.string.circles_succession_silent_title),
            text = listOfNotNull(
                v.silentDays?.let { pluralStringResource(R.plurals.circles_succession_silent_days, it.toInt(), it.toInt()) },
                stringResource(R.string.circles_succession_silent_text),
            ).joinToString(" "),
            action = stringResource(R.string.circles_succession_claim_button),
            onAction = { confirmClaim = true },
        )
        is SuccessionView.Claimed -> ClaimCard(v, nameOf(v.claim.claimantId)) {
            run({ sl.shareService.succession.keep(group.id, meId, System.currentTimeMillis()) }, doneKeep)
        }
        // Jen doporučení, odkazuje na seznam členů: mimo jejich záložku ([full]) by odsouvalo obsah.
        SuccessionView.NameCoAdmin -> if (full) SuccessionCard(
            title = stringResource(R.string.circles_coadmin_prompt_title),
            text = stringResource(R.string.circles_coadmin_prompt_text),
            action = stringResource(R.string.circles_coadmin_prompt_dismiss),
            accent = Sky,
            onAction = { run({ Result.success(group.also { sl.shareService.succession.dismissCoAdminPrompt(it.id) }) }, "") },
        )
        SuccessionView.None, null -> Unit
    }
    message?.takeIf { it.isNotBlank() }?.let {
        Text(it, style = MaterialTheme.typography.bodySmall, color = Sky, modifier = Modifier.padding(vertical = 4.dp))
    }
    if (confirmClaim) {
        ClaimConfirmDialog(onDismiss = { confirmClaim = false }) {
            confirmClaim = false
            run({ sl.shareService.succession.claim(group.id, meId, System.currentTimeMillis()) }, doneClaim)
        }
    }
}

/** An open claim: the admins can keep their role, the others see when the claimant takes over. */
@Suppress("FunctionNaming")
@Composable
private fun ClaimCard(v: SuccessionView.Claimed, claimant: String, onKeep: () -> Unit) {
    val date = dateOf(v.claim.effectiveAtMs)
    val follows = v.followsAtMs
    when {
        // Tenth audit, follow-up: an admin's phone that is there answers the claim by itself, and says so. The role
        // passes only after a takeover that found the phone away, from the day the phone itself counts.
        v.canKeep -> SuccessionCard(
            title = stringResource(R.string.circles_succession_claimed_admin_title, claimant),
            text = if (follows == null) {
                stringResource(R.string.circles_succession_claimed_admin_present_text, claimant)
            } else {
                stringResource(R.string.circles_succession_claimed_admin_text, claimant, dateOf(follows))
            },
            action = stringResource(R.string.circles_succession_keep_button),
            onAction = onKeep,
        )
        v.byMe -> SuccessionCard(text = stringResource(R.string.circles_succession_claimed_mine, date))
        else -> SuccessionCard(text = stringResource(R.string.circles_succession_claimed_other, claimant, date))
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ClaimConfirmDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.circles_succession_confirm_title)) },
        text = { DialogText(stringResource(R.string.circles_succession_confirm_text)) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(stringResource(R.string.circles_succession_claim_button)) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.circles_succession_cancel)) } },
    )
}

@Suppress("FunctionNaming")
@Composable
private fun SuccessionCard(
    text: String,
    title: String? = null,
    action: String? = null,
    accent: Color = Amber,
    onAction: () -> Unit = {},
) {
    Card(
        shape = RoundedCornerShape(16.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.7f)),
        colors = CardDefaults.cardColors(containerColor = CardBackground),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.cardArtwork(CardArt.People).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            title?.let { Text(it, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White) }
            Text(text, style = MaterialTheme.typography.bodySmall, color = BodyText)
            action?.let {
                Row {
                    Button(
                        onClick = onAction,
                        colors = ButtonDefaults.buttonColors(containerColor = accent, contentColor = Color.Black),
                    ) { Text(it, fontWeight = FontWeight.Bold) }
                }
            }
        }
    }
}

private fun dateOf(ms: Long): String =
    Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDate().format(DateTimeFormatter.ofLocalizedDate(FormatStyle.LONG))
