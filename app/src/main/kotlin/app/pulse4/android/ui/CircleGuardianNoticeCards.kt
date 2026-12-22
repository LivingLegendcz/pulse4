package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.CircleGuardianNotices
import app.pulse4.android.di.ServiceLocator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val NoticeAccent = Color(0xFFF59E0B)
private val NoticeBackground = Color(0xFF1B1A14)
private val NoticeText = Color(0xFFE2E8F0)
private const val NOTICE_ID_CHARS = 8

/**
 * Review B-08: on the guardian's phone, who joined a circle of [childId] after the guardian approved it. Members an
 * admin adds need no new approval; the guardian sees them here and can revoke the circle's approval below.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun CircleMembersNoticeCards(sl: ServiceLocator, childId: String, contacts: List<ContactRow>) {
    val rows by remember(sl) { sl.db.pendingRequests().all() }.collectAsStateWithLifecycle(emptyList())
    val notices = remember(rows, childId) { CircleGuardianNotices.unseenIn(rows, childId) }
    val scope = rememberCoroutineScope()
    for (n in notices) {
        val names = n.notice.added.joinToString(", ") { m ->
            contacts.firstOrNull { it.identity == m.id }?.displayName ?: m.name ?: m.id.take(NOTICE_ID_CHARS)
        }
        Card(
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, NoticeAccent.copy(alpha = 0.6f)),
            colors = CardDefaults.cardColors(containerColor = NoticeBackground),
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
        ) {
            Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    stringResource(R.string.circles_guardian_notice_title, n.notice.circleName),
                    style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White,
                )
                Text(stringResource(R.string.circles_guardian_notice_text, names), style = MaterialTheme.typography.bodySmall, color = NoticeText)
                Text(
                    pluralStringResource(R.plurals.circles_guardian_notice_count, n.notice.memberCount, n.notice.memberCount),
                    style = MaterialTheme.typography.labelSmall, color = NoticeText,
                )
                TextButton(onClick = { scope.launch(Dispatchers.IO) { sl.shareService.guardianNotices.dismiss(n.id) } }) {
                    Text(stringResource(R.string.circles_guardian_notice_dismiss), color = NoticeAccent)
                }
            }
        }
    }
}
