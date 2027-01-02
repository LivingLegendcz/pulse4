package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.di.HcOrigin
import app.pulse4.android.di.HcResult
import app.pulse4.android.di.HcStatus
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.withings.HcKind
import app.pulse4.withings.HealthConnectOrigins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karty Health Connect (čisté funkce, testované bez Androidu). */
internal object HealthConnectTexts {
    const val TITLE = "Health Connect"
    val NOT_INSTALLED get() = tr(
        "Health Connect v tomto telefonu není. Na Androidu 13 a starším ho lze nainstalovat z Google Play.",
        "Health Connect is not on this phone. On Android 13 and older it can be installed from Google Play.",
    )
    val NEEDS_UPDATE get() = tr("Health Connect je potřeba aktualizovat v Google Play.", "Health Connect needs to be updated in Google Play.")
    val PERMISSION_DENIED get() = tr(
        "Health Connect nejde zapnout, dokud nepovolíte čtení aspoň jednoho údaje.",
        "Health Connect cannot be turned on until you allow reading at least one kind of data.",
    )

    fun result(r: HcResult): String = when (r) {
        is HcResult.Done -> if (r.upserts + r.deletions == 0) tr("Health Connect: nic nového.", "Health Connect: nothing new.") else tr(
            "Health Connect: ${r.upserts} nových nebo změněných, ${r.deletions} odebraných údajů.",
            "Health Connect: ${r.upserts} new or changed, ${r.deletions} removed values.",
        )
        HcResult.Unavailable -> NOT_INSTALLED
        HcResult.NoPermission -> tr(
            "Chybí oprávnění Health Connect. Povolte čtení aspoň jednoho údaje.",
            "The Health Connect permission is missing. Allow reading at least one kind of data.",
        )
        HcResult.ForegroundOnly -> tr("Health Connect se načte při příštím otevření aplikace.", "Health Connect will load the next time you open the app.")
    }

    fun kind(kind: HcKind): String = when (kind) {
        HcKind.SLEEP -> tr("spánek", "sleep")
        HcKind.HEART_RATE -> tr("tep", "heart rate")
        HcKind.RESTING_HEART_RATE -> tr("klidový tep", "resting heart rate")
        HcKind.HRV -> "HRV"
        HcKind.STEPS -> tr("kroky", "steps")
        HcKind.ACTIVITIES -> tr("aktivity", "activities")
    }

    /** Co uživatel povolil číst. */
    fun allowed(status: HcStatus): String =
        (listOfNotNull(tr("váha", "weight").takeIf { status.weight }, tr("tělesný tuk", "body fat").takeIf { status.bodyFat }) + status.kinds.sorted().map(::kind)).joinToString(", ")

    /** Co aplikace do Health Connect zapsala. */
    fun brought(origin: HcOrigin): String =
        (listOfNotNull(tr("vážení", "weigh-ins").takeIf { origin.records > 0 }) + origin.kinds.sorted().map(::kind)).joinToString(", ").replaceFirstChar { it.uppercase() }

    fun backgroundLine(enabled: Boolean, background: Boolean): String = when {
        !enabled -> tr("Vypnuto.", "Off.")
        background -> tr(
            "Synchronizuje se i na pozadí, asi jednou za hodinu; když telefon spí, Android to odkládá.",
            "It also syncs in the background, about once an hour; Android delays it when the phone sleeps.",
        )
        else -> tr(
            "Synchronizuje se jen při otevření aplikace.",
            "It syncs only when you open the app.",
        )
    }
}

/**
 * Karta „Health Connect“ v Nastavení → Zdroje dat: přepínač, žádost o oprávnění, stav a ruční synchronizace
 * (audit C-17). Všechny zápisy do nastavení a čtení stavu běží mimo hlavní vlákno.
 */
@Composable
internal fun HealthConnectCard(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }

    val snapshot by io(refresh) {
        val status = kotlinx.coroutines.runBlocking { sl.healthConnect.status() }
        val area = sl.healthConnect.areaState()
        val origins = sl.healthConnect.origins().map { it to healthConnectOriginLabel(ctx, it.packageName) }
        HealthConnectCardSnapshot(status, sl.settings.healthConnectEnabled, area, origins)
    }

    fun syncNow() {
        busy = true
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    val result = sl.healthConnect.sync(System.currentTimeMillis(), background = false)
                    val skipped = (result as? HcResult.Done)?.skipped ?: 0
                    HealthConnectTexts.result(result) +
                        if (skipped > 0) " " + resources.getString(R.string.hc_skipped_invalid, skipped) else ""
                }
                    .getOrElse { e ->
                        if (e is kotlinx.coroutines.CancellationException) throw e
                        PLog.w("HealthConnectCard", e) { "manual sync failed" }
                        tr("Synchronizace Health Connect selhala: ${e.message ?: e.javaClass.simpleName}", "Health Connect sync failed: ${e.message ?: e.javaClass.simpleName}")
                    }
            }
            busy = false
            notice = msg
            refresh++
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        scope.launch {
            // Dialog vrací jen právě udělená oprávnění; dřívější souhlas s váhou platí dál.
            val ok = withContext(Dispatchers.IO) { sl.healthConnect.canRead(granted) || sl.healthConnect.status().granted }
            withContext(Dispatchers.IO) { sl.settings.healthConnectEnabled = ok }
            if (ok) syncNow() else notice = HealthConnectTexts.PERMISSION_DENIED
            refresh++
        }
    }

    val (status, enabled, area, origins) = snapshot ?: return
    val reading = enabled && status.granted
    fun askFor(permissions: Set<String>) {
        runCatchingCancellable { permissionLauncher.launch(permissions) }.onFailure { notice = HealthConnectTexts.NOT_INSTALLED }
    }
    SettingsCard {
        SettingsSwitch(
            HealthConnectTexts.TITLE,
            stringResource(R.string.hc_intro),
            checked = reading,
            enabled = status.available && !busy,
        ) { on ->
            if (on && !status.granted) return@SettingsSwitch askFor(sl.healthConnect.requestedPermissions)
            scope.launch {
                withContext(Dispatchers.IO) { sl.settings.healthConnectEnabled = on }
                if (on) syncNow() else {
                    notice = null
                    refresh++
                }
            }
        }
        when {
            status.needsProviderUpdate -> {
                CardLead(HealthConnectTexts.NEEDS_UPDATE, SettingsWarn)
                OutlinedButton(onClick = { openHealthConnectInPlay(ctx) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Otevřít Google Play", "Open Google Play")) }
            }
            !status.available -> {
                CardLead(HealthConnectTexts.NOT_INSTALLED)
                OutlinedButton(onClick = { openHealthConnectInPlay(ctx) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Nainstalovat Health Connect", "Install Health Connect")) }
            }
            reading -> {
                area.lastSuccessMs?.let { CardLead(tr("Naposledy načteno: ${activeFmt.time(it)}", "Last loaded: ${activeFmt.time(it)}"), SettingsGood) }
                area.lastError?.let { Text(tr("Poslední chyba: $it", "Last error: $it"), style = MaterialTheme.typography.bodySmall, color = SettingsBad) }
                if (origins.isEmpty() && area.lastSuccessMs != null) Text(stringResource(R.string.hc_no_records), style = MaterialTheme.typography.bodySmall, color = SettingsWarn)
                Button(onClick = { syncNow() }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) tr("Načítám…", "Loading…") else tr("Synchronizovat", "Sync")) }
                ButtonNote(HealthConnectTexts.backgroundLine(enabled = true, status.backgroundGranted))
            }
        }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
    if (!status.available || status.needsProviderUpdate) return

    if (reading && origins.isNotEmpty()) HealthConnectOriginsCard(origins, enabled = !busy) { packageName, counted ->
        scope.launch {
            withContext(Dispatchers.IO) { sl.healthConnect.setOriginCounted(packageName, counted) }
            syncNow()
        }
    }
    SettingsExpandableCard(tr("Co smí Pulse4 číst", "What Pulse4 may read"), if (status.granted) HealthConnectTexts.allowed(status) else tr("Zatím nic", "Nothing yet"), artwork = CardArt.Privacy) {
        if (reading && status.missing) WithNote(stringResource(R.string.note_hc_allow_more)) {
            OutlinedButton(enabled = !busy, onClick = { askFor(sl.healthConnect.requestedPermissions) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.hc_allow_more)) }
        }
        if (reading && !status.backgroundGranted && !status.missing) {
            OutlinedButton(enabled = !busy, onClick = { askFor(sl.healthConnect.optionalPermissions) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Načítat i na pozadí", "Load in the background too")) }
        }
        WithNote(stringResource(R.string.note_hc_permissions)) {
            OutlinedButton(onClick = {
                runCatchingCancellable { ctx.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) }
            }, modifier = Modifier.fillMaxWidth()) { Text(tr("Oprávnění", "Permissions")) }
        }
    }
}

private data class HealthConnectCardSnapshot(
    val status: app.pulse4.android.di.HcStatus,
    val enabled: Boolean,
    val area: app.pulse4.provider.AreaState,
    val origins: List<Pair<HcOrigin, String>>,
)

/**
 * Aplikace, jejichž záznamy jsou z Health Connect načtené. Započítávají se všechny; uživatel může vypnout ty,
 * které ve svých grafech nechce (např. druhou kopii téhož vážení z jiné služby).
 */
@Composable
private fun HealthConnectOriginsCard(origins: List<Pair<HcOrigin, String>>, enabled: Boolean, onToggle: (packageName: String, counted: Boolean) -> Unit) =
    SettingsExpandableCard(stringResource(R.string.hc_origins_title), origins.filter { it.first.counted }.joinToString(", ") { it.second }.ifEmpty { stringResource(R.string.settings_off) }, artwork = CardArt.Storage) {
        CardLead(stringResource(R.string.hc_origins_lead))
        origins.forEach { (origin, label) ->
            SettingsSwitch(label, HealthConnectTexts.brought(origin), origin.counted, enabled) { onToggle(origin.packageName, it) }
        }
        MoreInfo(stringResource(R.string.hc_origins_hint))
    }

/** Název aplikace z telefonu, je-li pro Pulse4 viditelná; jinak známý název nebo jméno balíčku. */
private fun healthConnectOriginLabel(ctx: android.content.Context, packageName: String): String =
    runCatchingCancellable {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(packageName, 0)).toString().takeIf { it.isNotBlank() }
    }.getOrNull() ?: HealthConnectOrigins.label(packageName)

private fun openHealthConnectInPlay(ctx: android.content.Context) {
    val uri = Uri.parse("market://details?id=com.google.android.apps.healthdata&url=healthconnect%3A%2F%2Fonboarding")
    runCatchingCancellable {
        ctx.startActivity(Intent(Intent.ACTION_VIEW, uri).setPackage("com.android.vending").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }.onFailure {
        runCatchingCancellable {
            ctx.startActivity(
                Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=com.google.android.apps.healthdata"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            )
        }
    }
}

/** Texty obrazovky se zdůvodněním oprávnění Health Connect (vyžaduje Health Connect i Google Play). */
internal object HealthConnectRationaleTexts {
    val TITLE get() = tr("Jak Pulse4 používá data z Health Connect", "How Pulse4 uses data from Health Connect")
    val PARAGRAPHS get() = listOf(
        tr(
            "Pulse4 z Health Connect jen čte a jen to, co povolíte. Nic do Health Connect nezapisuje.",
            "Pulse4 only reads from Health Connect, and only what you allow. It writes nothing to Health Connect.",
        ),
        tr(
            "Váha a tělesný tuk: vývoj v Metrikách. Spánek, klidový tep a HRV: přehled dne a připravenost na trénink. Tep a kroky: přehled dne a grafy. Aktivity, jejich vzdálenost a kalorie: seznam aktivit a tréninkové přehledy.",
            "Weight and body fat: trends in Metrics. Sleep, resting heart rate and HRV: the day overview and training readiness. Heart rate and steps: the day overview and charts. Activities with their distance and calories: the activity list and training overviews.",
        ),
        tr(
            "Připojíte-li také Garmin nebo Withings, mají jejich údaje přednost a totéž z Health Connect se nezapočítá podruhé.",
            "If you also connect Garmin or Withings, their data takes priority and the same data from Health Connect is not counted twice.",
        ),
        tr(
            "Data se ukládají pouze do šifrované databáze v tomto telefonu. Neodesílají se na žádný server Pulse4 ani třetím stranám.",
            "Data is stored only in the encrypted database on this phone. It is not sent to any Pulse4 server or to third parties.",
        ),
        tr(
            "Se členy rodiny nebo kruhu se sdílí jen to, co sami výslovně povolíte ve sdílení, a to šifrovaně přímo mezi telefony.",
            "Only what you explicitly allow in sharing is shared with family or circle members, encrypted and directly between phones.",
        ),
        tr(
            "Oprávnění ke čtení na pozadí je volitelné: s ním se nové údaje načtou i bez otevření aplikace, bez něj při každém otevření.",
            "The background read permission is optional: with it new data loads without opening the app, without it each time you open it.",
        ),
        tr(
            "Přístup můžete kdykoli odebrat v aplikaci Health Connect nebo vypnout v Nastavení → Health Connect. Už načtená data zůstávají jen v tomto telefonu.",
            "You can remove access at any time in the Health Connect app or turn it off in Settings → Health Connect. Data already loaded stays on this phone only.",
        ),
    )
}

/**
 * Zdůvodnění oprávnění pro Health Connect (`ACTION_SHOW_PERMISSIONS_RATIONALE`, na Androidu 14+ i
 * `VIEW_PERMISSION_USAGE`). Dřív intent jen otevřel domovskou obrazovku aplikace (audit C-17).
 */
class HealthConnectRationaleActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableDarkEdgeToEdge()
        setContent {
            Pulse4Theme {
                Column(
                    Modifier
                        .fillMaxSize()
                        .background(Color(0xFF060A12))
                        .safeDrawingPadding()
                        .verticalScroll(rememberScrollState())
                        .padding(20.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        HealthConnectRationaleTexts.TITLE,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                    )
                    HealthConnectRationaleTexts.PARAGRAPHS.forEach {
                        Text(it, style = MaterialTheme.typography.bodyMedium, color = Color(0xFFCBD5E1))
                    }
                    PrivacyPolicyLink()
                    Button(onClick = { finish() }) { Text(tr("Rozumím", "Got it")) }
                }
            }
        }
    }
}
