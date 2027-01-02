@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.ui.theme.JetBrainsMonoFamily

private val Sky = Color(0xFF38BDF8)
private val Amber = Color(0xFFF59E0B)
private val Red = Color(0xFFF43F5E)
private val Muted = Color(0xFF94A3B8)

/**
 * Člen kruhu na jednom řádku jako kontakt ([PersonRow]); kontrolní kód a správa se rozbalí klepnutím. [warning] (člen
 * není spárovaný nebo ověřený) rozsvítí žlutou a v podrobnostech stojí první. Akce, kterou uživatel udělat nesmí, je `null`.
 */
@Composable
internal fun CircleMemberRow(
    name: String,
    role: String?,
    isAdmin: Boolean,
    warning: String?,
    code: String?,
    fold: DayFold,
    onPromote: (() -> Unit)?,
    onDemote: (() -> Unit)?,
    onRemove: (() -> Unit)?,
) {
    val expandable = warning != null || code != null || onPromote != null || onDemote != null || onRemove != null
    PersonRow(name, if (warning == null) Light.OK else Light.LOOK, fold.takeIf { expandable }, label = { role?.let { RoleLabel(it, isAdmin) } }, inset = 0.dp) {
        Column(Modifier.padding(start = 46.dp, bottom = 8.dp)) {
            warning?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2E8F0)) }
            code?.let { Text(it, style = MaterialTheme.typography.labelSmall, fontFamily = JetBrainsMonoFamily, color = Muted) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                onPromote?.let { MemberAction(R.string.ui_jmenovat_spravcem, Amber, it) }
                onDemote?.let { MemberAction(R.string.ui_odebrat_spravcovstvi, Color(0xFFCBD5E1), it) }
                onRemove?.let { MemberAction(R.string.ui_odebrat, Red, it) }
            }
            if (onPromote != null || onDemote != null) ButtonNote(stringResource(R.string.note_circle_roles))
        }
    }
}

@Composable
private fun RoleLabel(text: String, isAdmin: Boolean) = Text(
    text,
    Modifier.background((if (isAdmin) Amber else Sky).copy(alpha = 0.16f), RoundedCornerShape(6.dp)).padding(horizontal = 6.dp, vertical = 2.dp),
    style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = if (isAdmin) Amber else Muted,
)

@Composable
private fun MemberAction(label: Int, color: Color, onClick: () -> Unit) =
    OutlinedButton(onClick, shape = RoundedCornerShape(10.dp)) { Text(stringResource(label), style = MaterialTheme.typography.labelSmall, color = color) }
