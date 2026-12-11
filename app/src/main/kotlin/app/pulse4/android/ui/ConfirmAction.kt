package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight

/**
 * Potvrzení destruktivní akce (bod 37 analýzy): odebrání člena, opuštění kruhu,
 * odebrání Garmin klíče, odpojení Withings, smazání kroku tréninku.
 *
 * Použití: `val confirm = rememberConfirmAction()`, `ConfirmActionHost(confirm)` a v onClick
 * `confirm.ask("Titulek", "Vysvětlení", "Odebrat") { … původní akce … }`.
 */
@Stable
class ConfirmActionState internal constructor() {
    internal var pending by mutableStateOf<PendingConfirm?>(null)

    fun ask(title: String, text: String, confirmLabel: String, action: () -> Unit) {
        pending = PendingConfirm(title, text, confirmLabel, action)
    }
}

internal data class PendingConfirm(
    val title: String,
    val text: String,
    val confirmLabel: String,
    val action: () -> Unit,
)

@Composable
fun rememberConfirmAction(): ConfirmActionState = remember { ConfirmActionState() }

@Composable
fun ConfirmActionHost(state: ConfirmActionState) {
    val p = state.pending ?: return
    AlertDialog(
        onDismissRequest = { state.pending = null },
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = { Text(p.title, fontWeight = FontWeight.ExtraBold) },
        text = { Text(p.text, style = MaterialTheme.typography.bodySmall) },
        confirmButton = {
            Button(
                colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF43F5E)),
                onClick = {
                    state.pending = null
                    p.action()
                },
            ) { Text(p.confirmLabel, fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton(onClick = { state.pending = null }) { Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8)) }
        },
    )
}
