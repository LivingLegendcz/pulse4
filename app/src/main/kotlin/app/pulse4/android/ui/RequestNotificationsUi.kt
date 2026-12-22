package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.notify.FAMILY_NOTICE_SETTING_KEYS
import app.pulse4.ui.IncomingRequestPlanner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/**
 * Změny všeho, z čeho se skládají čekající žádosti a zprávy (žádosti a souhlasy v databázi, kruhy, sdílení, kontakty,
 * žádosti o spárování, návrhy změn plánu, zprávy o náhradě zástupce a konci dohledu, změny klíče kontaktů). Hodnota
 * se mění s každou změnou; sama nic nepočítá.
 */
private fun requestInputs(sl: ServiceLocator): Flow<List<Any?>> = combine(
    listOf<Flow<Any?>>(
        sl.db.pendingRequests().all(),
        sl.db.guardianConsents().all(),
        sl.db.grants().groups(),
        sl.db.grants().all(),
        sl.db.contacts().all(),
        sl.contactPairing.requests,
        // Návrhy změn vlastního plánu (zdroj druhu PLAN_PROPOSAL se registruje u plánů).
        sl.db.plans().openProposals(),
        // Stav, ze kterého se skládají rodinné zprávy a zprávy o změně klíče kontaktu (review B-05 / I-01), je
        // v nastavení: tabulka se mění často, proto jen jeho klíče a jen skutečné změny.
        sl.db.settings().observe(FAMILY_NOTICE_SETTING_KEYS).distinctUntilChanged(),
    ),
) { it.toList() }

/**
 * H2-03: dokud je aplikace vidět, oznámení sledují, co právě čeká. Žádost vyřízená v aplikaci tak přijde o své
 * oznámení hned a nová, která dorazila při otevřené aplikaci, se ohlásí.
 */
@Composable
internal fun RequestNotificationsSync(sl: ServiceLocator) {
    val inputs by remember(sl) { requestInputs(sl) }.collectAsStateWithLifecycle(null)
    LaunchedEffect(inputs) { if (inputs != null) sl.requestNotifier.reconcileSoon() }
}

/**
 * Oznámení má smysl žádat, jakmile může přijít žádost: je spárovaný aspoň jeden kontakt, nebo už čeká žádost
 * o spárování od někoho, kdo naskenoval kód tohoto telefonu. Žádost bez pozvánky (pošle ji kdokoli, kdo zná adresu
 * telefonu ze sítě) se neohlašuje, a tak ani výzvu k oprávnění nevyvolá. Jinak se o oprávnění neptá (živé doručování
 * si ho řekne samo). `null`, dokud se kontakty načítají.
 */
@Composable
internal fun rememberRequestNotificationsUseful(sl: ServiceLocator): Boolean? {
    val hasContacts by remember(sl) { sl.db.contacts().all().map { it.isNotEmpty() } }.collectAsStateWithLifecycle<Boolean?>(null)
    val pairing by sl.contactPairing.requests.collectAsStateWithLifecycle()
    return hasContacts?.let { it || requestNotificationsUseful(pairing.pending) }
}

internal fun requestNotificationsUseful(pending: List<app.pulse4.sync.PairingRequest>): Boolean = pending.any { it.invited }

/**
 * Počet žádostí, o kterých rozhoduje uživatel na kartě „Čekající žádosti“ (souhlasy dětí, rodinné propojení,
 * spárování, noví členové kruhu, předání správy). H2-03: banner dřív počítal jen souhlasy dětí; teď počítá ze
 * stejných zdrojů jako oznámení.
 */
internal fun waitingRequestCount(sl: ServiceLocator): Flow<Int> =
    requestInputs(sl).map { IncomingRequestPlanner.bannerCount(sl.requestNotifier.waiting()) }.flowOn(Dispatchers.IO)

@Composable
internal fun rememberWaitingRequestCount(sl: ServiceLocator): Int {
    val count by remember(sl) { waitingRequestCount(sl) }.collectAsStateWithLifecycle(0)
    return count
}

/**
 * Tenký pruh na hlavních obrazovkách, dokud na uživatele čeká nějaká žádost (H2-03: dřív jen souhlasy dětí, žádost
 * o rodinné propojení ani o spárování v něm nebyla). Klepnutí otevře kartu „Čekající žádosti“.
 */
@Composable
internal fun WaitingRequestsBanner(sl: ServiceLocator, onOpen: () -> Unit) {
    val count = rememberWaitingRequestCount(sl)
    if (count == 0) return
    Surface(color = BannerBackground, modifier = Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                pluralStringResource(R.plurals.requests_waiting_banner, count, count),
                modifier = Modifier.weight(1f),
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                color = BannerText,
            )
            TextButton(onClick = onOpen) {
                Text(stringResource(R.string.ui_otevrit), color = BannerAction, fontWeight = FontWeight.Bold)
            }
        }
    }
}

private val BannerBackground = Color(0xFF0F2942)
private val BannerText = Color(0xFFE0F2FE)
private val BannerAction = Color(0xFF38BDF8)
