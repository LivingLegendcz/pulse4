package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.android.R

/** Poznámka u párování hodinek Suunto, [pair] je tlačítko: o aplikaci Suunto musí člověk vědět dřív, než klepne. */
@Composable
internal fun SuuntoPairingNote(pair: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        StateHeading(stringResource(R.string.suunto_pairing_title), SettingsWarn)
        CardLead(stringResource(R.string.suunto_pairing_note))
        Text(stringResource(R.string.suunto_pairing_before), style = MaterialTheme.typography.titleSmall, color = SettingsAccent)
        HelpBox(stringResource(R.string.suunto_pairing_steps).lines(), pair)
        MoreInfo(stringResource(R.string.suunto_pairing_more))
    }
}
