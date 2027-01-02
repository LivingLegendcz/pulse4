package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.CircleInvitation
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleDoubt
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val InvitationAccent = Color(0xFF38BDF8)
private val InvitationBackground = Color(0xFF14161F)
private val InvitationText = Color(0xFFE2E8F0)
private const val INVITER_ID_CHARS = 8

/**
 * Sixth audit (2): invitations to circles that the phone cannot verify (a circle from before circles had a signed
 * history, one whose admin took it over, or one whose sender has no history to show). The user sees who invites
 * and joins or declines; nothing of the circle is stored or shared before that. An invitation that would replace a
 * circle the phone already keeps says so.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun CircleInvitationSection(sl: ServiceLocator, contacts: List<ContactRow>, onJoined: (circleId: String) -> Unit) {
    val rows by remember(sl) { sl.db.pendingRequests().all() }.collectAsStateWithLifecycle(emptyList())
    val circles by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    // Whether an invitation replaces a circle depends on the circles the phone keeps: read again when either changes.
    var invitations by remember { mutableStateOf<List<CircleInvitation>>(emptyList()) }
    LaunchedEffect(rows, circles) { invitations = withContext(Dispatchers.IO) { waitingInvitations(sl) } }
    var message by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val gone = stringResource(R.string.circles_invitation_gone)
    for (invitation in invitations) {
        val inviter = contacts.firstOrNull { it.identity == invitation.inviterId }?.displayName ?: invitation.inviterId.take(INVITER_ID_CHARS)
        InvitationCard(
            invitation = invitation,
            inviter = inviter,
            onAccept = {
                scope.launch {
                    val joined = withContext(Dispatchers.IO) { sl.shareService.acceptCircleInvitation(invitation.id) }
                    joined.fold(onSuccess = { message = null; onJoined(it.id) }, onFailure = { message = gone })
                }
            },
            onDecline = { scope.launch(Dispatchers.IO) { sl.shareService.declineCircleInvitation(invitation.id) } },
        )
    }
    message?.let { Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error) }
}

private fun waitingInvitations(sl: ServiceLocator): List<CircleInvitation> {
    val read: Result<List<CircleInvitation>> = runCatchingCancellable { sl.shareService.circleInvitations() }
    return read.getOrNull() ?: emptyList()
}

/** Why the phone cannot verify the circle, in the user's words. */
@Composable
private fun doubtText(doubt: CircleDoubt, inviter: String): String = when (doubt) {
    CircleDoubt.LEGACY -> stringResource(R.string.circles_invitation_legacy_text)
    CircleDoubt.TAKEOVER -> stringResource(R.string.circles_invitation_takeover_text, inviter)
    CircleDoubt.UNPROVEN -> stringResource(R.string.circles_invitation_unproven_text, inviter)
}

@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
private fun InvitationCard(invitation: CircleInvitation, inviter: String, onAccept: () -> Unit, onDecline: () -> Unit) {
    Card(
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, InvitationAccent.copy(alpha = 0.6f)),
        colors = CardDefaults.cardColors(containerColor = InvitationBackground),
        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
    ) {
        Column(Modifier.cardArtwork(CardArt.People).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(
                stringResource(R.string.circles_invitation_title, inviter, invitation.circleName),
                style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White,
            )
            Text(doubtText(invitation.doubt, inviter), style = MaterialTheme.typography.bodySmall, color = InvitationText)
            if (invitation.replaces) {
                Text(stringResource(R.string.circles_invitation_replaces_text), style = MaterialTheme.typography.bodySmall, color = InvitationText)
            }
            Text(
                pluralStringResource(R.plurals.circles_invitation_members, invitation.memberCount, invitation.memberCount),
                style = MaterialTheme.typography.labelSmall, color = InvitationText,
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onAccept) { Text(stringResource(R.string.circles_invitation_accept), fontWeight = FontWeight.Bold) }
                TextButton(onClick = onDecline) { Text(stringResource(R.string.circles_invitation_decline), color = InvitationAccent) }
            }
            ButtonNote(stringResource(R.string.note_circle_invitation))
        }
    }
}
