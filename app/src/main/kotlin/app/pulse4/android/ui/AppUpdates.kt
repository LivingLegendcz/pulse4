package app.pulse4.android.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.InAppUpdatePolicy
import com.google.android.play.core.appupdate.AppUpdateInfo
import com.google.android.play.core.appupdate.AppUpdateManager
import com.google.android.play.core.install.InstallStateUpdatedListener
import com.google.android.play.core.install.model.AppUpdateType
import com.google.android.play.core.install.model.InstallStatus
import com.google.android.play.core.install.model.UpdateAvailability
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Co aplikace ví o nové verzi v Google Play. */
internal sealed interface AppUpdateState {
    /** Ještě se nezjistilo, nebo Google Play neodpověděl (bez sítě, aplikace nainstalovaná jinudy). */
    data object Unknown : AppUpdateState
    data object UpToDate : AppUpdateState

    /** [hidden] = uživatel pruh pro tuto verzi zavřel; [failed] = poslední stažení se nepovedlo. */
    data class Available(val versionCode: Int, val hidden: Boolean = false, val failed: Boolean = false) : AppUpdateState
    data class Downloading(val percent: Int?) : AppUpdateState
    data object Downloaded : AppUpdateState
}

/** Stav z odpovědi Google Play; stahování a stažená verze mají přednost před nabídkou. */
internal fun appUpdateState(availability: Int, installStatus: Int, versionCode: Int, doneBytes: Long, totalBytes: Long): AppUpdateState = when {
    installStatus == InstallStatus.DOWNLOADED -> AppUpdateState.Downloaded
    installStatus == InstallStatus.PENDING || installStatus == InstallStatus.DOWNLOADING || installStatus == InstallStatus.INSTALLING ->
        AppUpdateState.Downloading(if (totalBytes > 0) (doneBytes * 100 / totalBytes).toInt().coerceIn(0, 100) else null)
    availability == UpdateAvailability.UPDATE_AVAILABLE || availability == UpdateAvailability.DEVELOPER_TRIGGERED_UPDATE_IN_PROGRESS ->
        AppUpdateState.Available(versionCode)
    availability == UpdateAvailability.UPDATE_NOT_AVAILABLE -> AppUpdateState.UpToDate
    else -> AppUpdateState.Unknown
}

/** Přežije otočení obrazovky, aby pruh neproblikl. */
private val sharedState = MutableStateFlow<AppUpdateState>(AppUpdateState.Unknown)

/**
 * Nová verze v Google Play. Ptá se při každém otevření aplikace i návratu do ní ([check]): dřív jen při úplně novém
 * spuštění, takže kdo se vracel do aplikace otevřené na pozadí, se o nové verzi nedozvěděl. Nic samo nevyskakuje;
 * ukáže se [AppUpdateBar] a okno Google Play otevře až klepnutí.
 *
 * [settings] vrací `null`, dokud úložiště není připravené (obnova klíče): pak se nabízí bez paměti, aktualizace
 * může být právě oprava. [startFlow] otevře okno Google Play, [openStore] stránku aplikace v obchodě.
 */
internal class AppUpdates(
    createManager: () -> AppUpdateManager,
    private val scope: CoroutineScope,
    private val settings: suspend () -> Settings?,
    private val startFlow: (AppUpdateManager, AppUpdateInfo) -> Boolean,
    private val openStore: () -> Unit,
    private val states: MutableStateFlow<AppUpdateState> = sharedState,
) {
    private val manager by lazy { createManager().also { it.registerListener(listener) } }
    private val listener = InstallStateUpdatedListener { s ->
        when (val now = appUpdateState(UpdateAvailability.UNKNOWN, s.installStatus(), 0, s.bytesDownloaded(), s.totalBytesToDownload())) {
            is AppUpdateState.Downloading, AppUpdateState.Downloaded -> states.value = now
            // Nepovedené nebo zrušené stažení: pruh se vrátí k nabídce.
            else -> check(failed = s.installStatus() == InstallStatus.FAILED)
        }
    }
    private val checks = MutableStateFlow(false)
    val state: StateFlow<AppUpdateState> get() = states
    val checking: StateFlow<Boolean> get() = checks

    fun check(failed: Boolean = false) = ask { info ->
        when (val found = appUpdateState(info.updateAvailability(), info.installStatus(), info.availableVersionCode(), info.bytesDownloaded(), info.totalBytesToDownload())) {
            is AppUpdateState.Available -> offer(found.versionCode, failed)
            else -> states.value = found
        }
    }

    /** Kontrola na přání: je vidět, že proběhla, i když se výsledek nezmění. */
    fun checkNow() {
        scope.launch {
            checks.value = true
            check()
            delay(CHECK_VISIBLE_MS)
            checks.value = false
        }
    }

    /** Otevře okno Google Play s novou verzí; když to nejde, její stránku v obchodě. */
    fun update() {
        (states.value as? AppUpdateState.Available)?.let { states.value = it.copy(failed = false) }
        ask(onFailure = openStore, onInfo = ::start)
    }

    private fun start(info: AppUpdateInfo) {
        val started = info.isUpdateTypeAllowed(AppUpdateType.FLEXIBLE) && runCatchingCancellable { startFlow(manager, info) }.getOrDefault(false)
        if (!started) openStore()
    }

    fun later() {
        val now = states.value as? AppUpdateState.Available ?: return
        states.value = now.copy(hidden = true)
        scope.launch(Dispatchers.IO) {
            runCatchingCancellable {
                settings()?.run {
                    put(KEY_DECLINED_VERSION, now.versionCode.toString())
                    put(KEY_DECLINED_AT, System.currentTimeMillis().toString())
                }
            }
        }
    }

    /** Dokončí staženou aktualizaci; Google Play při tom aplikaci restartuje. */
    fun restart() {
        runCatchingCancellable { manager.completeUpdate() }
    }

    fun close() {
        runCatchingCancellable { manager.unregisterListener(listener) }
    }

    private fun ask(onFailure: () -> Unit = {}, onInfo: (AppUpdateInfo) -> Unit) {
        val failed = { e: Throwable ->
            // Jen poprvé v řadě: kontrola běží při každém otevření a zahltila by log.
            if (states.value != AppUpdateState.Unknown || !failureLogged) PLog.w(TAG, e) { "Google Play neodpověděl na dotaz na novou verzi" }
            failureLogged = true
            if (states.value == AppUpdateState.UpToDate) states.value = AppUpdateState.Unknown
            onFailure()
        }
        runCatchingCancellable { manager.appUpdateInfo.addOnSuccessListener(onInfo).addOnFailureListener(failed) }.onFailure(failed)
    }

    private var failureLogged = false

    private fun offer(version: Int, failed: Boolean) {
        val asked = states.value
        scope.launch {
            val snoozed = withContext(Dispatchers.IO) {
                runCatchingCancellable {
                    settings()?.let {
                        InAppUpdatePolicy.isSnoozed(version, it.getRaw(KEY_DECLINED_VERSION)?.toIntOrNull(), it.getRaw(KEY_DECLINED_AT)?.toLongOrNull(), System.currentTimeMillis())
                    }
                }.getOrNull() ?: false
            }
            // Stahování mezitím začalo (právě přijatá nabídka): starší odpověď ho nepřepíše.
            if (states.value != asked && states.value !is AppUpdateState.Available) return@launch
            val before = (states.value as? AppUpdateState.Available)?.takeIf { it.versionCode == version }
            // Chyba zůstane vidět, dokud se stažení nezkusí znovu; okno Google Play po návratu kontrolu spustí samo.
            states.value = AppUpdateState.Available(version, hidden = snoozed && !failed, failed = failed || before?.failed == true)
        }
    }

    private companion object {
        const val TAG = "AppUpdates"
        const val CHECK_VISIBLE_MS = 700L
        const val KEY_DECLINED_VERSION = "update.declinedVersionCode"
        const val KEY_DECLINED_AT = "update.declinedAtMs"
    }
}

/** Mimo kořen aplikace (náhled, test) chybí a nic o nové verzi se neukáže. */
internal val LocalAppUpdates = staticCompositionLocalOf<AppUpdates?> { null }

/** Je vidět [AppUpdateBar]? */
private fun AppUpdateState.inBar(): Boolean = this is AppUpdateState.Downloading || this == AppUpdateState.Downloaded || (this is AppUpdateState.Available && !hidden)

/** Pruh nahoře na všech hlavních obrazovkách: nová verze čeká, stahuje se, nebo je připravená. */
@Composable
internal fun AppUpdateBar(modifier: Modifier = Modifier) {
    val updates = LocalAppUpdates.current ?: return
    val state by updates.state.collectAsStateWithLifecycle()
    if (!state.inBar()) return
    Surface(color = BannerBackground, modifier = Modifier.fillMaxWidth()) {
        ContentWithActions(
            modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
            actions = {
                val available = state as? AppUpdateState.Available
                if (available != null) {
                    BarButton(stringResource(if (available.failed) R.string.update_retry else R.string.update_get), updates::update)
                    val later = stringResource(R.string.update_later)
                    TextButton(onClick = updates::later) { Text("✕", Modifier.clearAndSetSemantics { contentDescription = later }, color = BannerText) }
                } else if (state == AppUpdateState.Downloaded) {
                    BarButton(stringResource(R.string.ui_restartovat), updates::restart)
                }
            },
        ) { Text(updateText(state), fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = BannerText) }
    }
}

@Composable
private fun BarButton(label: String, onClick: () -> Unit) =
    TextButton(onClick = onClick) { Text(label, color = BannerAction, fontWeight = FontWeight.Bold) }

/** Obrazovky mimo hlavní rozvržení (obnova klíče, čekání na rodiče): pruh nad nimi, protože nová verze může být oprava. */
@Composable
internal fun WithAppUpdateBar(content: @Composable () -> Unit) {
    val state = LocalAppUpdates.current?.state?.collectAsStateWithLifecycle()?.value
    val bar = state?.inBar() == true
    Column {
        AppUpdateBar(Modifier.statusBarsPadding())
        Box(if (bar) Modifier.weight(1f).consumeWindowInsets(WindowInsets.statusBars) else Modifier.weight(1f)) { content() }
    }
}

@Composable
internal fun updateText(state: AppUpdateState): String = when (state) {
    is AppUpdateState.Available -> InAppUpdatePolicy.versionName(state.versionCode).let {
        if (state.failed) stringResource(R.string.update_failed, it) else stringResource(R.string.update_available, it)
    }
    is AppUpdateState.Downloading -> state.percent?.let { stringResource(R.string.update_downloading_percent, it) } ?: stringResource(R.string.update_downloading)
    AppUpdateState.Downloaded -> stringResource(R.string.ui_nova_verze_pulse4_je_stazena_a)
    AppUpdateState.UpToDate -> stringResource(R.string.update_none)
    AppUpdateState.Unknown -> stringResource(R.string.update_unknown)
}

/** Nastavení → O aplikaci: stejný stav jako v pruhu, i když ho uživatel zavřel, a kontrola na přání. */
@Composable
internal fun AppUpdateCard() {
    val updates = LocalAppUpdates.current ?: return
    val state by updates.state.collectAsStateWithLifecycle()
    val checking by updates.checking.collectAsStateWithLifecycle()
    SettingsCard {
        StateHeading(updateText(state), if (state == AppUpdateState.UpToDate) SettingsGood else if (state == AppUpdateState.Unknown) SettingsSoft else SettingsAccent)
        when (val now = state) {
            is AppUpdateState.Available -> WithNote(stringResource(R.string.update_get_note)) {
                Button(onClick = updates::update, modifier = Modifier.fillMaxWidth()) { Text(stringResource(if (now.failed) R.string.update_retry else R.string.update_get)) }
            }
            AppUpdateState.Downloaded -> WithNote(stringResource(R.string.update_restart_note)) {
                Button(onClick = updates::restart, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.ui_restartovat)) }
            }
            is AppUpdateState.Downloading -> ButtonNote(stringResource(R.string.update_downloading_note))
            AppUpdateState.UpToDate, AppUpdateState.Unknown -> WithNote(stringResource(R.string.update_check_note)) {
                OutlinedButton(onClick = updates::checkNow, enabled = !checking, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(if (checking) R.string.update_checking else R.string.update_check))
                }
            }
        }
    }
}

internal val BannerBackground = Color(0xFF0F2942)
internal val BannerText = Color(0xFFE0F2FE)
internal val BannerAction = Color(0xFF38BDF8)
