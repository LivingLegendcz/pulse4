package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.Settings
import app.pulse4.android.di.ServiceLocator
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/** Nastaví se po volbě věku při prvním spuštění; stávající uživatelé uvítání neuvidí. */
internal const val KEY_WELCOME_PENDING = "onboarding.welcome.pending"

/** Route sekce „Zdroje dat“ v nastavení. */
internal const val ROUTE_SETTINGS_SOURCES = "settings/2"

/** Uživatel skryl výzvu „Připojit zdroj“ na obrazovce Dnes. */
internal const val KEY_SOURCE_BANNER_HIDDEN = "onboarding.sourceBanner.hidden"

internal fun Settings.isWelcomePending(): Boolean = getRaw(KEY_WELCOME_PENDING) == "true"

internal fun Settings.markWelcomePending(pending: Boolean) = put(KEY_WELCOME_PENDING, pending.toString())

/** Prázdný stav na obrazovce Dnes, dokud není připojen žádný zdroj dat. */
@Composable
internal fun ConnectSourceBanner(onConnect: () -> Unit, onDismiss: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.cardArtwork(CardArt.Watch).padding(14.dp)) {
            Text(stringResource(R.string.ui_zatim_tu_nejsou_zadna_data), fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(4.dp))
            Text(stringResource(R.string.ui_pripojte_garmin_withings_nebo_health_connect),
                style = MaterialTheme.typography.bodySmall,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                Button(onClick = onConnect) { Text(stringResource(R.string.ui_pripojit_zdroj)) }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.ui_skryt)) }
            }
        }
    }
}

/**
 * H2-12: má telefon vlastní data? Hodinky přes Bluetooth, obnova ze zálohy, import souboru ani ruční zápis stav
 * synchronizace nezapisují, výzva „Připojit zdroj“ se proto řídí i tím, co v databázi opravdu je. `null` při načítání.
 */
@Composable
internal fun rememberHasOwnData(sl: ServiceLocator): Boolean? {
    val any by remember(sl) {
        sl.db.observations().anyFlow().combine(sl.db.activities().anyFlow()) { obs, acts -> obs || acts }.flowOn(Dispatchers.IO)
    }.collectAsStateWithLifecycle<Boolean?>(null)
    return any
}
