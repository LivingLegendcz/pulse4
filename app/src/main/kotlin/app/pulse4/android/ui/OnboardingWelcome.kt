package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.Settings
import app.pulse4.android.di.ServiceLocator
import app.pulse4.ui.WelcomeSharingStep
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flowOn

/** Nastaví se po volbě věku při prvním spuštění; stávající uživatelé uvítání neuvidí. */
internal const val KEY_WELCOME_PENDING = "onboarding.welcome.pending"

/** Route sekce „Zdroje dat“ v nastavení. */
internal const val ROUTE_SETTINGS_SOURCES = "settings/2"

/** Uživatel skryl výzvu „Připojit zdroj“ na obrazovce Dnes. */
internal const val KEY_SOURCE_BANNER_HIDDEN = "onboarding.sourceBanner.hidden"

/** H2-12: z uvítání odešel rovnou připojit zdroj; krok „Sdílení s blízkými“ ho čeká po návratu na Dnes. */
internal const val KEY_WELCOME_SHARING_PENDING = "onboarding.welcome.sharing"

private const val SHARING_TITLE = "Sdílení s blízkými"
private const val SHARING_BODY = "Vybrané údaje můžete sdílet s rodinou nebo trenérem v kruzích. " +
    "Data jdou šifrovaně přímo mezi vašimi zařízeními, bez centrálního serveru. " +
    "Nic se nesdílí, dokud to sami nepovolíte."
private const val SHARING_PRIMARY = "Nastavit sdílení"
private const val SHARING_SKIP = "Přeskočit"

internal fun Settings.isWelcomePending(): Boolean = getRaw(KEY_WELCOME_PENDING) == "true"

internal fun Settings.markWelcomePending(pending: Boolean) = put(KEY_WELCOME_PENDING, pending.toString())

/**
 * Uvítání po volbě věku (bod 35 analýzy): 1) připojit zdroj dat, 2) sdílení s blízkými.
 * Oba kroky jdou přeskočit. [onFinish] dostane route, kam pokračovat, nebo null. Kdo v kroku 1 odejde připojit zdroj,
 * dostane krok 2 později ([WelcomeSharingReminder], H2-12).
 */
@Composable
internal fun WelcomeSetupScreen(settings: Settings, onFinish: (String?) -> Unit) {
    var step by rememberSaveable { mutableStateOf(0) }
    Column(
        Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState()).padding(24.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            "Krok ${step + 1} ze 2",
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(12.dp))
        if (step == 0) {
            WelcomeStep(
                icon = { Icon(Icons.Outlined.Sync, contentDescription = null, modifier = Modifier.size(44.dp)) },
                title = "Odkud bereme vaše data?",
                body = "Pulse4 zobrazuje spánek, tep, kroky, váhu a aktivity z vašich zařízení. " +
                    "Připojte Garmin, Withings nebo Health Connect, aby se na obrazovce Dnes objevila data.",
                primary = "Připojit zdroj dat",
                onPrimary = {
                    settings.put(KEY_WELCOME_SHARING_PENDING, WelcomeSharingStep.WAITING)
                    onFinish(ROUTE_SETTINGS_SOURCES)
                },
                secondary = "Později",
                onSecondary = { step = 1 },
            )
        } else {
            WelcomeStep(
                icon = { Icon(Icons.Outlined.Group, contentDescription = null, modifier = Modifier.size(44.dp)) },
                title = SHARING_TITLE,
                body = SHARING_BODY,
                primary = SHARING_PRIMARY,
                onPrimary = { onFinish("groups") },
                secondary = SHARING_SKIP,
                onSecondary = { onFinish(null) },
            )
        }
    }
}

/**
 * H2-12: krok 2 uvítání pro toho, kdo v kroku 1 odešel rovnou připojit zdroj dat (dřív se už neukázal). Ukáže se
 * jednou, po návratu z nastavení zdrojů na Dnes ([route] je vzor aktuální cesty); obě volby ho uzavřou.
 */
@Composable
internal fun WelcomeSharingReminder(settings: Settings, route: String?, onSetUp: () -> Unit) {
    var state by remember { mutableStateOf(settings.getRaw(KEY_WELCOME_SHARING_PENDING)) }
    LaunchedEffect(route, state) {
        val next = WelcomeSharingStep.afterRoute(state, route)
        if (next != state && next != null) {
            state = next
            settings.put(KEY_WELCOME_SHARING_PENDING, next)
        }
    }
    if (!WelcomeSharingStep.show(state, route)) return
    fun close() {
        state = WelcomeSharingStep.DONE
        settings.put(KEY_WELCOME_SHARING_PENDING, WelcomeSharingStep.DONE)
    }
    AlertDialog(
        onDismissRequest = { close() },
        icon = { Icon(Icons.Outlined.Group, contentDescription = null) },
        title = { Text(SHARING_TITLE, textAlign = TextAlign.Center) },
        text = { Text(SHARING_BODY) },
        confirmButton = {
            Button(onClick = { close(); onSetUp() }) { Text(SHARING_PRIMARY, fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onClick = { close() }) { Text(SHARING_SKIP) } },
    )
}

@Composable
private fun WelcomeStep(
    icon: @Composable () -> Unit,
    title: String,
    body: String,
    primary: String,
    onPrimary: () -> Unit,
    secondary: String,
    onSecondary: () -> Unit,
) {
    icon()
    Spacer(Modifier.height(14.dp))
    Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.ExtraBold, textAlign = TextAlign.Center)
    Spacer(Modifier.height(10.dp))
    Text(
        body,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
    )
    Spacer(Modifier.height(24.dp))
    Button(onClick = onPrimary, modifier = Modifier.fillMaxWidth()) { Text(primary, fontWeight = FontWeight.Bold) }
    Spacer(Modifier.height(8.dp))
    TextButton(onClick = onSecondary, modifier = Modifier.fillMaxWidth()) { Text(secondary) }
}

/** Prázdný stav na obrazovce Dnes, dokud není připojen žádný zdroj dat. */
@Composable
internal fun ConnectSourceBanner(onConnect: () -> Unit, onDismiss: () -> Unit) {
    Card(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
    ) {
        Column(Modifier.padding(14.dp)) {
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
