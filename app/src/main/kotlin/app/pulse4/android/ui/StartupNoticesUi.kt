package app.pulse4.android.ui

import android.Manifest
import android.content.Context
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.LiveDelivery
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.UnusedAppPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val KEY_UNUSED_APP_ASKED = "perm.unusedApp.asked"

/** Jednorázová upozornění při startu, která nejsou žádostí o oprávnění. */
internal enum class StartupNotice { LEGACY_BACKGROUND, UNUSED_APP_RESTRICTIONS }

/** Čisté pořadí: nejdřív vysvětlení změny po staré trvalé službě, teprve potom uspávání nepoužívané aplikace. */
internal fun nextStartupNotice(legacyNoticePending: Boolean, unusedAppPrompt: Boolean): StartupNotice? = when {
    legacyNoticePending -> StartupNotice.LEGACY_BACKGROUND
    unusedAppPrompt -> StartupNotice.UNUSED_APP_RESTRICTIONS
    else -> null
}

/** Uspání vadí jen telefonu, který má pracovat bez dozoru: s připojeným zdrojem, hodinkami nebo kontakty. */
private fun backgroundWorkMatters(sl: ServiceLocator): Boolean = runCatchingCancellable {
    sl.db.contacts().allNow().isNotEmpty() ||
        sl.importService.hasGarminCredentials() ||
        sl.withings.isConnected() ||
        sl.settings.healthConnectEnabled ||
        sl.garminDirect.address != null
}.getOrDefault(false)

/**
 * Upozornění při startu, která následují po žádostech o oprávnění: jednorázové vysvětlení změny práce na pozadí
 * pro uživatele staré trvalé služby (I-04) a výzva k vypnutí uspávání nepoužívané aplikace tam, kde má aplikace
 * pracovat bez dozoru (G-V03). Každé nejvýš jednou.
 */
@Composable
internal fun StartupBackgroundNotices(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Zvyšuje se po každé odpovědi, aby se přepočítal další krok.
    var round by rememberSaveable { mutableStateOf(0) }
    var notice by remember { mutableStateOf<StartupNotice?>(null) }
    LaunchedEffect(round) {
        notice = withContext(Dispatchers.IO) { runCatchingCancellable { loadStartupNotice(ctx, sl) }.getOrNull() }
    }
    // Okno zmizí hned po odpovědi; další krok se dopočítá na pozadí.
    fun next() {
        notice = null
        round++
    }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) {
        scope.launch(Dispatchers.IO) { setLiveDelivery(ctx, sl, on = true) }
        next()
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { next() }

    when (notice) {
        StartupNotice.LEGACY_BACKGROUND -> LegacyBackgroundDialog(
            onEnable = {
                sl.settings.put(LiveDelivery.KEY_LEGACY_NOTICE, LiveDelivery.NOTICE_DONE)
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && !ctx.notificationsGranted()) {
                    notice = null
                    notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    scope.launch(Dispatchers.IO) { setLiveDelivery(ctx, sl, on = true) }
                    next()
                }
            },
            onKeepOff = {
                sl.settings.put(LiveDelivery.KEY_LEGACY_NOTICE, LiveDelivery.NOTICE_DONE)
                next()
            },
        )
        StartupNotice.UNUSED_APP_RESTRICTIONS -> UnusedAppDialog(
            onOpenSettings = {
                sl.settings.put(KEY_UNUSED_APP_ASKED, "true")
                notice = null
                // Když systémová obrazovka chybí, výzva se jen zavře; stav zůstává vidět v Nastavení.
                runCatchingCancellable { settingsLauncher.launch(unusedAppSettingsIntent(ctx)) }.onFailure { next() }
            },
            onLater = {
                sl.settings.put(KEY_UNUSED_APP_ASKED, "true")
                next()
            },
        )
        null -> Unit
    }
}

@Composable
private fun LegacyBackgroundDialog(onEnable: () -> Unit, onKeepOff: () -> Unit) {
    AlertDialog(
        onDismissRequest = onKeepOff,
        title = { Text(stringResource(R.string.play_prompt_legacy_title)) },
        text = { Text(stringResource(R.string.play_prompt_legacy_body)) },
        confirmButton = { TextButton(onClick = onEnable) { Text(stringResource(R.string.play_prompt_legacy_enable)) } },
        dismissButton = { TextButton(onClick = onKeepOff) { Text(stringResource(R.string.play_prompt_legacy_keep_off)) } },
    )
}

@Composable
private fun UnusedAppDialog(onOpenSettings: () -> Unit, onLater: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.play_prompt_unused_title)) },
        text = { Text(stringResource(R.string.play_unused_enabled) + "\n\n" + stringResource(R.string.play_unused_hint)) },
        confirmButton = { TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.play_unused_open_settings)) } },
        dismissButton = { TextButton(onClick = onLater) { Text(stringResource(R.string.ui_ted_ne)) } },
    )
}

private suspend fun loadStartupNotice(context: Context, sl: ServiceLocator): StartupNotice? {
    if (!sl.awaitStartupReady()) return null
    // Převod ze staré služby běží i při otevření aplikace; tady jen pro jistotu, že výzva nepřijde až příště.
    LiveDelivery.migrateLegacyOnce(context.applicationContext, sl)
    val legacyPending = sl.settings.getRaw(LiveDelivery.KEY_LEGACY_NOTICE) == LiveDelivery.NOTICE_PENDING
    val asked = sl.settings.getRaw(KEY_UNUSED_APP_ASKED) == "true"
    val unusedPrompt = !legacyPending && !asked && UnusedAppPolicy.shouldPrompt(
        restrictions = readUnusedAppRestrictions(context),
        backgroundWorkMatters = backgroundWorkMatters(sl),
        alreadyAsked = false,
    )
    return nextStartupNotice(legacyPending, unusedPrompt)
}
