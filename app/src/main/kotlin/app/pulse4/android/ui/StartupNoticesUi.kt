package app.pulse4.android.ui

import android.content.Context
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.RetiredLiveDelivery
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.SettingsPage
import app.pulse4.ui.UnusedAppPolicy
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private const val KEY_UNUSED_APP_ASKED = "perm.unusedApp.asked"

/** Jednorázová upozornění při startu, která nejsou žádostí o oprávnění. */
internal enum class StartupNotice { CONNECTION_RETIRED, UNUSED_APP_RESTRICTIONS }

/** Čisté pořadí: nejdřív konec stálého spojení s kontakty, teprve potom uspávání nepoužívané aplikace. */
internal fun nextStartupNotice(connectionNoticePending: Boolean, unusedAppPrompt: Boolean): StartupNotice? = when {
    connectionNoticePending -> StartupNotice.CONNECTION_RETIRED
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
 * Upozornění při startu, která následují po žádostech o oprávnění: jednorázové vysvětlení, že skončilo stálé
 * spojení s kontakty (živé doručování a starší trvalá služba), a výzva k vypnutí uspávání nepoužívané aplikace tam,
 * kde má aplikace pracovat bez dozoru (G-V03). Každé nejvýš jednou.
 */
@Composable
internal fun StartupBackgroundNotices(sl: ServiceLocator, onOpen: (SettingsPage) -> Unit) {
    val ctx = LocalContext.current
    // Zvyšuje se po každé odpovědi, aby se přepočítal další krok.
    var round by rememberSaveable { mutableStateOf(0) }
    val noMailbox by io(round) { mailboxMissing(sl) }
    var notice by remember { mutableStateOf<StartupNotice?>(null) }
    LaunchedEffect(round) {
        notice = withContext(Dispatchers.IO) { runCatchingCancellable { loadStartupNotice(ctx, sl) }.getOrNull() }
    }
    // Okno zmizí hned po odpovědi; další krok se dopočítá na pozadí.
    fun next() {
        notice = null
        round++
    }
    val settingsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { next() }

    when (notice) {
        StartupNotice.CONNECTION_RETIRED -> noMailbox?.let { missing ->
            fun answered() = sl.settings.put(RetiredLiveDelivery.KEY_NOTICE, RetiredLiveDelivery.NOTICE_DONE)
            ConnectionRetiredDialog(missing, onOk = { answered(); next() }, onMailbox = {
                answered()
                // Další upozornění počká na příští spuštění, ať nezakryje právě otevřené nastavení.
                notice = null
                onOpen(SettingsPage.CONNECTION)
            })
        }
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

/** Bez vlastní schránky se telefony na pozadí skoro nepotkají, proto okno rovnou nabídne její nastavení. */
@Composable
internal fun ConnectionRetiredDialog(noMailbox: Boolean, onOk: () -> Unit, onMailbox: () -> Unit) {
    val body = stringResource(R.string.play_prompt_retired_body)
    AlertDialog(
        onDismissRequest = onOk,
        title = { Text(stringResource(R.string.play_prompt_retired_title)) },
        text = { DialogText(if (noMailbox) body + "\n\n" + stringResource(R.string.play_mailbox_missing) else body) },
        confirmButton = { TextButton(onClick = onOk) { Text(stringResource(R.string.ui_rozumim)) } },
        dismissButton = if (noMailbox) ({ TextButton(onClick = onMailbox) { Text(stringResource(R.string.play_mailbox_open)) } }) else null,
    )
}

@Composable
private fun UnusedAppDialog(onOpenSettings: () -> Unit, onLater: () -> Unit) {
    AlertDialog(
        onDismissRequest = onLater,
        title = { Text(stringResource(R.string.play_prompt_unused_title)) },
        text = { DialogText(stringResource(R.string.play_unused_enabled) + "\n\n" + stringResource(R.string.play_unused_hint)) },
        confirmButton = { TextButton(onClick = onOpenSettings) { Text(stringResource(R.string.play_unused_open_settings)) } },
        dismissButton = { TextButton(onClick = onLater) { Text(stringResource(R.string.ui_ted_ne)) } },
    )
}

private suspend fun loadStartupNotice(context: Context, sl: ServiceLocator): StartupNotice? {
    if (!sl.awaitStartupReady()) return null
    // Úklid běží i při startu procesu; tady jen pro jistotu, že výzva nepřijde až příště.
    RetiredLiveDelivery.cleanUpOnce(context.applicationContext, sl)
    val noticePending = sl.settings.getRaw(RetiredLiveDelivery.KEY_NOTICE) == RetiredLiveDelivery.NOTICE_PENDING
    val asked = sl.settings.getRaw(KEY_UNUSED_APP_ASKED) == "true"
    val unusedPrompt = !noticePending && !asked && UnusedAppPolicy.shouldPrompt(
        restrictions = readUnusedAppRestrictions(context),
        backgroundWorkMatters = backgroundWorkMatters(sl),
        alreadyAsked = false,
    )
    return nextStartupNotice(noticePending, unusedPrompt)
}
