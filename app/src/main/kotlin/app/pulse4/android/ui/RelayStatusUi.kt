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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.RelayChoice
import app.pulse4.ui.RelayLine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val ReminderBackground = Color(0xFF1A150A)
private val ReminderLine = Color(0xFFF59E0B)
private val LineBackground = Color(0xFF0E1524)
private val LineBorder = Color(0xFF334155)

/**
 * Kruhy bez propojovacího serveru: řádek, že se posílá jen na společné Wi-Fi, a jednorázová karta, když data čekají
 * déle než den. Se serverem, bez kontaktů a s vypnutou sítí nekreslí nic.
 *
 * @param refreshKey mění se po zavření párování, kde mohl uživatel server vybrat
 */
@Composable
internal fun RelayStatusSection(sl: ServiceLocator, hasContacts: Boolean, refreshKey: Any?, modifier: Modifier = Modifier) {
    val mode by sl.settings.networkModeFlow.collectAsStateWithLifecycle()
    var choosing by rememberSaveable { mutableStateOf(false) }
    // Karta zůstane do odpovědi i po otočení obrazovky; příště už se neukáže, ani když ji uživatel přešel.
    var reminding by rememberSaveable { mutableStateOf(false) }
    val line by io(listOf(mode, hasContacts, refreshKey, choosing)) { RelayChoice.line(sl.relaySelection.state(), hasContacts) }
    LaunchedEffect(line) {
        if (reminding || line != RelayLine.UNDECIDED) return@LaunchedEffect
        reminding = withContext(Dispatchers.IO) { reminderDue(sl) }
    }
    if (choosing) RelayChoiceDialog(sl, RelayPage.WHERE) { choosing = false }
    if (line == null || line == RelayLine.NONE) return

    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Card(
            Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(14.dp),
            border = BorderStroke(1.dp, LineBorder),
            colors = CardDefaults.cardColors(containerColor = LineBackground),
        ) {
            ContentWithActions(
                Modifier.cardArtwork(CardArt.Connection).fillMaxWidth().padding(start = 14.dp, end = 4.dp),
                actions = {
                    TextButton(onClick = { choosing = true }) {
                        Text(stringResource(if (line == RelayLine.UNDECIDED) R.string.relay_line_set_up else R.string.relay_line_change), color = PairingTeal, fontWeight = FontWeight.Bold)
                    }
                },
            ) {
                Text(stringResource(R.string.relay_line_wifi), style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White)
            }
        }
        if (reminding && line == RelayLine.UNDECIDED) WaitingDataCard(onSetUp = { reminding = false; choosing = true }, onWait = { reminding = false })
    }
}

/** Je čas na jednorázovou kartu? Když ano, rovnou se poznamená, že už byla. */
private fun reminderDue(sl: ServiceLocator): Boolean {
    val oldest = sl.db.outbox().oldestWaitingInPhone()
    val due = RelayChoice.remind(RelayLine.UNDECIDED, oldest, sl.relaySelection.reminded, System.currentTimeMillis())
    if (due) sl.relaySelection.markReminded()
    return due
}

@Composable
private fun WaitingDataCard(onSetUp: () -> Unit, onWait: () -> Unit) {
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        border = BorderStroke(1.dp, ReminderLine),
        colors = CardDefaults.cardColors(containerColor = ReminderBackground),
    ) {
        Column(Modifier.cardArtwork(CardArt.Connection).padding(14.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.relay_remind_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            Text(stringResource(R.string.relay_remind_note), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
            Button(onClick = onSetUp, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.relay_line_set_up), fontWeight = FontWeight.Bold) }
            TextButton(onClick = onWait, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.relay_remind_wait), color = PairingTeal) }
        }
    }
}
