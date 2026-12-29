package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.domain.PLog
import app.pulse4.provider.SyncArea
import app.pulse4.withings.HealthConnectOrigins
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty karty Health Connect (čisté funkce, testované bez Androidu). */
internal object HealthConnectTexts {
    const val TITLE = "Health Connect"
    const val NOT_INSTALLED = "Health Connect v tomto telefonu není. Na Androidu 13 a starším ho lze nainstalovat z Google Play."
    const val NEEDS_UPDATE = "Health Connect je potřeba aktualizovat v Google Play."
    const val PERMISSION_DENIED = "Bez oprávnění ke čtení váhy a tělesného tuku nelze Health Connect zapnout."

    fun result(r: HcResult): String = when (r) {
        is HcResult.Done -> if (r.upserts + r.deletions == 0) "Health Connect: nic nového." else "Health Connect: ${r.upserts} nových nebo změněných, ${r.deletions} odebraných záznamů."
        HcResult.Unavailable -> NOT_INSTALLED
        HcResult.NoPermission -> "Chybí oprávnění Health Connect. Povolte čtení váhy a tělesného tuku."
        HcResult.ForegroundOnly -> "Health Connect se načte při příštím otevření aplikace."
    }

    fun backgroundLine(enabled: Boolean, background: Boolean): String = when {
        !enabled -> "Vypnuto."
        background -> "Synchronizuje se i na pozadí, asi jednou za hodinu; když telefon spí, Android to odkládá."
        else -> "Synchronizuje se při otevření aplikace. Pro synchronizaci na pozadí povolte v Health Connect „Přístup na pozadí“."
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
        val area = RoomAreaStateStore(sl.db, "hc.").get(SyncArea.WEIGHT)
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
                        "Synchronizace Health Connect selhala: ${e.message ?: e.javaClass.simpleName}"
                    }
            }
            busy = false
            notice = msg
            refresh++
        }
    }

    val permissionLauncher = rememberLauncherForActivityResult(PermissionController.createRequestPermissionResultContract()) { granted ->
        scope.launch {
            val ok = granted.containsAll(sl.healthConnect.permissions)
            withContext(Dispatchers.IO) { sl.settings.healthConnectEnabled = ok }
            if (ok) syncNow() else notice = HealthConnectTexts.PERMISSION_DENIED
            refresh++
        }
    }

    val (status, enabled, area, origins) = snapshot ?: return
    val accent = if (enabled && status.granted) Color(0xFF10B981) else Color(0xFF38BDF8)
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, accent.copy(alpha = 0.38f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    HealthConnectTexts.TITLE,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    modifier = Modifier.weight(1f),
                )
                Switch(
                    checked = enabled && status.granted,
                    enabled = status.available && !busy,
                    onCheckedChange = { on ->
                        if (on) {
                            if (status.granted) {
                                scope.launch {
                                    withContext(Dispatchers.IO) { sl.settings.healthConnectEnabled = true }
                                    syncNow()
                                }
                            } else {
                                runCatchingCancellable { permissionLauncher.launch(sl.healthConnect.requestedPermissions) }
                                    .onFailure { notice = HealthConnectTexts.NOT_INSTALLED }
                            }
                        } else {
                            scope.launch {
                                withContext(Dispatchers.IO) { sl.settings.healthConnectEnabled = false }
                                notice = null
                                refresh++
                            }
                        }
                    },
                )
            }
            Text(stringResource(R.string.hc_intro), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
            when {
                status.needsProviderUpdate -> {
                    Text(HealthConnectTexts.NEEDS_UPDATE, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
                    OutlinedButton(onClick = { openHealthConnectInPlay(ctx) }) { Text("Otevřít Google Play") }
                }
                !status.available -> {
                    Text(HealthConnectTexts.NOT_INSTALLED, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                    OutlinedButton(onClick = { openHealthConnectInPlay(ctx) }) { Text("Nainstalovat Health Connect") }
                }
                else -> {
                    Text(
                        HealthConnectTexts.backgroundLine(enabled && status.granted, status.backgroundGranted),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8),
                    )
                    area.lastSuccessMs?.let {
                        Text("Naposledy načteno: ${activeFmt.time(it)}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                    }
                    area.lastError?.takeIf { enabled }?.let {
                        Text("Poslední chyba: $it", style = MaterialTheme.typography.bodySmall, color = Color(0xFFF87171))
                    }
                    if (enabled && status.granted) {
                        HealthConnectOriginsSection(
                            origins = origins,
                            everRead = area.lastSuccessMs != null,
                            enabled = !busy,
                            onToggle = { packageName, counted ->
                                scope.launch {
                                    withContext(Dispatchers.IO) { sl.healthConnect.setOriginCounted(packageName, counted) }
                                    refresh++
                                }
                            },
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (enabled && status.granted) {
                            Button(onClick = { syncNow() }, enabled = !busy) { Text(if (busy) "Načítám…" else "Synchronizovat") }
                        }
                        OutlinedButton(onClick = {
                            runCatchingCancellable { ctx.startActivity(Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)) }
                        }) { Text("Oprávnění") }
                    }
                    if (enabled && status.granted) ButtonNote(stringResource(R.string.note_hc_sync))
                    ButtonNote(stringResource(R.string.note_hc_permissions))
                }
            }
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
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
private fun HealthConnectOriginsSection(
    origins: List<Pair<HcOrigin, String>>,
    everRead: Boolean,
    enabled: Boolean,
    onToggle: (packageName: String, counted: Boolean) -> Unit,
) {
    if (origins.isEmpty()) {
        if (everRead) {
            Text(stringResource(R.string.hc_no_records), style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))
        }
        return
    }
    Text(
        stringResource(R.string.hc_origins_title),
        style = MaterialTheme.typography.labelMedium,
        fontWeight = FontWeight.Bold,
        color = Color.White,
    )
    Text(stringResource(R.string.hc_origins_hint), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
    origins.forEach { (origin, label) ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.bodyMedium, color = Color.White)
                Text(
                    stringResource(R.string.hc_origin_records, origin.records),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                )
            }
            Switch(
                checked = origin.counted,
                enabled = enabled,
                onCheckedChange = { onToggle(origin.packageName, it) },
            )
        }
    }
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
    const val TITLE = "Jak Pulse4 používá data z Health Connect"
    val PARAGRAPHS = listOf(
        "Pulse4 z Health Connect jen čte váhu a podíl tělesného tuku. Nic do Health Connect nezapisuje.",
        "Data se ukládají pouze do šifrované databáze v tomto telefonu. Neodesílají se na žádný server Pulse4 ani třetím stranám.",
        "Se členy rodiny nebo kruhu se sdílí jen to, co sami výslovně povolíte ve sdílení, a to šifrovaně přímo mezi telefony.",
        "Oprávnění ke čtení na pozadí je volitelné: s ním se nová vážení načtou i bez otevření aplikace, bez něj při každém otevření.",
        "Přístup můžete kdykoli odebrat v aplikaci Health Connect nebo vypnout v Nastavení → Health Connect. Už načtená data zůstávají jen v tomto telefonu.",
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
                    Button(onClick = { finish() }) { Text("Rozumím") }
                }
            }
        }
    }
}
