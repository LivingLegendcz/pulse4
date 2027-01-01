@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.WorkspacePremium
import androidx.compose.material.icons.outlined.WorkspacePremium
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.di.GivenPraise
import app.pulse4.android.di.PraiseService
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.sync.ActivityPraise
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

private val Praise = Color(0xFFFBBF24)
private val OnPraise = Color(0xFF1C1302)
private const val SHARED = "shared:"

/**
 * Pochvaly pro seznam nebo detail aktivit.
 *
 * @property given co uživatel pochválil, podle klíče karty (`shared:<autor>:<aktivita>`)
 * @property praisable lidé, které pochválit smí
 * @property received jména těch, kdo pochválili vlastní aktivitu, podle jejího id
 */
internal class PraiseBoard(
    val given: Map<String, GivenPraise>,
    val praisable: Set<String>,
    val received: Map<String, List<String>>,
    val names: Map<String, String>,
    val set: (author: String, activityId: String, on: Boolean) -> Unit,
)

@Composable
internal fun rememberPraises(sl: ServiceLocator): PraiseBoard? {
    val scope = rememberCoroutineScope()
    val words = PassedOnWords.of(LocalResources.current)
    val settings by remember(sl) { sl.db.settings().observe(listOf(PraiseService.KEY, PeerCapabilityExchange.KEY, CircleMemberKeys.KEY)) }
        .collectAsStateWithLifecycle(emptyList())
    val rows by remember(sl) { sl.db.inbox().objects(ActivityPraise.OBJECT_TYPE) }.collectAsStateWithLifecycle(emptyList())
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val groups by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val board by io(listOf(settings, rows, contacts, groups)) {
        val self = sl.bridge.ensureStarted().deliveryHash
        val names = withPassedOnMembers(contacts, sl.shareService.circleKeys.byIdentity().values, words).associate { it.identity to it.displayName }
        PraiseBoard(
            given = sl.praises.given().associateBy { "$SHARED${it.to}:${it.activityId}" },
            praisable = names.keys.filterTo(HashSet()) { sl.praises.mayPraise(self, it) },
            received = rows.groupBy({ it.objectId }) { names[it.author] ?: it.author.take(SHORT_ID) },
            names = names,
        ) { author, id, on -> scope.launch(Dispatchers.IO) { sl.praises.set(self, author, id, on) } }
    }
    return board
}

private const val SHORT_ID = 8

/**
 * U cizí aktivity tlačítko „Pochválit“, u vlastní kdo ji pochválil; jinak nic. [explained] přidá větu, co klepnutí
 * udělá (v detailu; v seznamu by se opakovala u každé karty).
 */
@Composable
internal fun PraiseLine(board: PraiseBoard?, key: String, explained: Boolean = false, modifier: Modifier = Modifier) {
    if (board == null) return
    if (!key.startsWith(SHARED)) {
        board.received[key]?.let { PraisedBy(it, modifier) }
        return
    }
    val (author, activityId) = key.removePrefix(SHARED).split(":", limit = 2).takeIf { it.size == 2 } ?: return
    val given = board.given[key]
    if (given == null && author !in board.praisable) return
    val name = board.names[author] ?: author.take(SHORT_ID)
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        PraiseButton(given != null) { board.set(author, activityId, given == null) }
        val note = when {
            given?.waitsForUpdate == true -> R.string.praise_waits
            !explained -> null
            given == null -> R.string.praise_note
            else -> R.string.praise_given_note
        }
        note?.let { Text(stringResource(it, name), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1)) }
    }
}

@Composable
private fun PraiseButton(given: Boolean, onClick: () -> Unit) = OutlinedButton(
    onClick = onClick,
    border = BorderStroke(1.dp, Praise),
    colors = ButtonDefaults.outlinedButtonColors(containerColor = if (given) Praise else Color(0xB8060B13), contentColor = if (given) OnPraise else Praise),
) {
    Icon(if (given) Icons.Filled.WorkspacePremium else Icons.Outlined.WorkspacePremium, contentDescription = null, modifier = Modifier.size(20.dp))
    Spacer(Modifier.width(8.dp))
    Text(stringResource(if (given) R.string.praise_given else R.string.praise_give), fontWeight = FontWeight.Bold)
}

@Composable
private fun PraisedBy(names: List<String>, modifier: Modifier) = Row(
    modifier.fillMaxWidth().padding(vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Icon(Icons.Filled.WorkspacePremium, contentDescription = null, tint = Praise, modifier = Modifier.size(20.dp))
    Text(stringResource(R.string.praise_received, names.sorted().joinToString(", ")), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold, color = Praise)
}
