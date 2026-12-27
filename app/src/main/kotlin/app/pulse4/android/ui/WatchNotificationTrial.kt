package app.pulse4.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import app.pulse4.android.di.ServiceLocator
import app.pulse4.garmin.ble.NotificationOutcome
import kotlinx.coroutines.launch

internal object WatchNotificationTexts {
    const val BUTTON = "Poslat zkušební upozornění"
    const val BODY = "Zkouška, jestli hodinky přijmou upozornění od Pulse4 i vedle Garmin Connect. Pošle se jedna pevná věta. " +
        "Vaše skutečná upozornění Pulse4 nečte a přístup k nim nemá."
    const val SENDING = "Posílám do hodinek, může to trvat půl minuty…"
    const val SAMPLE_TITLE = "Pulse4"
    const val SAMPLE_TEXT = "Zkušební upozornění. Když ho čtete na hodinkách, funguje to."

    fun outcome(o: NotificationOutcome): String = when (o) {
        NotificationOutcome.FETCHED -> "Hodinky si upozornění vyzvedly i s textem. Podívejte se, jestli ho ukázaly."
        NotificationOutcome.ACKNOWLEDGED -> "Hodinky upozornění potvrdily, ale o text si neřekly. Podívejte se, jestli něco ukázaly."
        NotificationOutcome.REFUSED -> "Hodinky upozornění odmítly. Vedle Garmin Connect ho od Pulse4 nejspíš neberou."
        NotificationOutcome.NO_ANSWER -> "Hodinky na upozornění neodpověděly."
    }
}

/** Jednorázová zkouška před tím, než by Pulse4 žádal o citlivý přístup k upozorněním v telefonu. */
@Composable
internal fun WatchNotificationTrial(sl: ServiceLocator, enabled: Boolean) {
    val scope = rememberCoroutineScope()
    var result by remember { mutableStateOf<String?>(null) }
    var sending by remember { mutableStateOf(false) }
    Text(WatchNotificationTexts.BODY, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
    OutlinedButton(enabled = enabled && !sending, onClick = {
        scope.launch {
            sending = true
            result = WatchNotificationTexts.SENDING
            try {
                result = sl.garminDirect.sendTrialNotification()
            } finally {
                sending = false
            }
        }
    }) { Text(WatchNotificationTexts.BUTTON) }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
}
