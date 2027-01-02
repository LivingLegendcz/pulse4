package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DragHandle
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.analytics.TrainingChoice
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.domain.tr
import app.pulse4.ui.ChoiceOrder

/** Pořadí ikon na kartě „Dnešní trénink“: podržet a přetáhnout. První dostupný druh je na kartě rovnou vybraný. */
@Suppress("FunctionNaming")
@Composable
internal fun ChoiceOrderCard(settings: Settings) {
    io(Unit) { settings.trainingChoiceOrder } // naplní tok uloženou hodnotou
    val saved by settings.trainingChoiceOrderFlow.collectAsStateWithLifecycle()
    val own = ChoiceOrder.parse(saved)
    val order = own ?: ChoiceOrder.ALL
    fun move(i: Int, by: Int): Boolean {
        val next = ChoiceOrder.move(order, i, by)
        if (next != order) settings.trainingChoiceOrder = ChoiceOrder.format(next)
        return next != order
    }
    SettingsExpandableCard(stringResource(R.string.settings_order_title), stringResource(if (own == null) R.string.settings_order_auto else R.string.settings_order_own), artwork = CardArt.Plan) {
        Text(stringResource(R.string.settings_order_how), style = MaterialTheme.typography.bodySmall, color = SettingsSoft)
        MovableColumn(order, onMove = { i, by -> move(i, by) }) { i, choice ->
            val actions = listOfNotNull(
                CustomAccessibilityAction(tr("Posunout nahoru", "Move up")) { move(i, -1) }.takeIf { i > 0 },
                CustomAccessibilityAction(tr("Posunout dolů", "Move down")) { move(i, 1) }.takeIf { i < order.lastIndex },
            )
            ChoiceRow(choice, Modifier.semantics(mergeDescendants = true) { customActions = actions })
        }
        if (own != null) TextButton({ settings.trainingChoiceOrder = null }) { Text(stringResource(R.string.settings_order_reset)) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun ChoiceRow(choice: TrainingChoice, modifier: Modifier) {
    val look = choiceLook(choice)
    Surface(modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), color = Color(0xFF141D2E)) {
        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Icon(look.icon, contentDescription = null, tint = look.accent)
            Text(choiceName(choice), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold, color = Color.White)
            Icon(Icons.Outlined.DragHandle, contentDescription = null, tint = SettingsMuted)
        }
    }
}
