package app.pulse4.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.graphics.Color
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.di.ServiceLocator
import app.pulse4.garmin.ble.NotificationOutcome

internal object WatchNotificationTexts {
    const val BUTTON = "Poslat zkušební upozornění"
    const val BODY = "Zkouška, jestli hodinky přijmou upozornění od Pulse4 i vedle Garmin Connect. Pošle se jedna pevná věta. " +
        "Vaše skutečná upozornění Pulse4 nečte a přístup k nim nemá."
    const val SENDING = "Posílám do hodinek, může to trvat asi minutu. Můžete zatím odejít, výsledek tu zůstane."
    const val SAMPLE_TITLE = "Pulse4"
    const val SAMPLE_TEXT = "Zkušební upozornění. Když ho čtete na hodinkách, funguje to."

    fun outcome(o: NotificationOutcome): String = when (o) {
        NotificationOutcome.FETCHED -> "Hodinky si upozornění vyzvedly i s textem. Podívejte se, jestli ho ukázaly."
        NotificationOutcome.ACKNOWLEDGED -> "Hodinky upozornění potvrdily, ale o text si neřekly. Podívejte se, jestli něco ukázaly."
        NotificationOutcome.NOT_SUBSCRIBED -> "Hodinky o upozornění od Pulse4 nestojí. Vedle Garmin Connect je nejspíš berou jen od něj."
        NotificationOutcome.REFUSED -> "Hodinky upozornění odmítly. Vedle Garmin Connect ho od Pulse4 nejspíš neberou."
        NotificationOutcome.NO_ANSWER -> "Hodinky na upozornění neodpověděly."
    }
}

/** Jednorázová zkouška před tím, než by Pulse4 žádal o citlivý přístup k upozorněním v telefonu. */
@Composable
internal fun WatchNotificationTrial(sl: ServiceLocator, enabled: Boolean) {
    val result by sl.garminDirect.trialResult.collectAsStateWithLifecycle()
    Text(WatchNotificationTexts.BODY, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
    OutlinedButton(enabled = enabled && result != WatchNotificationTexts.SENDING, onClick = { sl.garminDirect.startTrialNotification() }) { Text(WatchNotificationTexts.BUTTON) }
    result?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
}
