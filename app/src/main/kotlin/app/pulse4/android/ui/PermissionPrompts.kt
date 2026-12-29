package app.pulse4.android.ui

import app.pulse4.android.R
import androidx.compose.ui.res.stringResource
import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.usesLocalNetwork
import app.pulse4.android.data.Settings
import app.pulse4.domain.tr

private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
private const val KEY_NOTIFICATIONS_ASKED = "perm.notifications.asked"
/** H2-03: kdo oznámení odmítl jen kvůli službě živého doručování, dostane jednou nový důvod (žádosti). */
private const val KEY_REQUEST_NOTIFICATIONS_ASKED = "perm.notifications.requests.asked"
private const val KEY_LOCAL_NETWORK_ASKED = "perm.localNetwork.asked"

/** Které vysvětlení oprávnění se má právě ukázat (bod 34 analýzy). */
internal enum class PermissionPrompt { NOTIFICATIONS, LOCAL_NETWORK }

/**
 * Čistá rozhodovací logika: nejdřív oznámení (Android 13+), potom místní síť (Android 17+),
 * každé nejvýš jednou a jen pokud ještě není uděleno. Místní síť jen v režimech, které ji používají.
 *
 * Oznámení se žádají jen tehdy, když je aplikace opravdu ukazuje ([notificationsNeeded]): oznámení o žádostech,
 * které čekají na uživatele (H2-03, jakmile může nějaká přijít), a trvalé oznámení volitelného živého doručování
 * (při jeho zapnutí se o oprávnění žádá přímo u přepínače; tady jde o pojistku pro obnovu ze zálohy nebo odebrání
 * v systému).
 */
internal fun nextPermissionPrompt(
    sdkInt: Int,
    notificationsGranted: Boolean,
    notificationsAsked: Boolean,
    localNetworkGranted: Boolean,
    localNetworkAsked: Boolean,
    networkMode: NetworkMode,
    notificationsNeeded: Boolean,
): PermissionPrompt? = when {
    sdkInt >= 33 && notificationsNeeded && !notificationsGranted && !notificationsAsked -> PermissionPrompt.NOTIFICATIONS
    sdkInt >= 37 && !localNetworkGranted && !localNetworkAsked && networkMode.usesLocalNetwork ->
        PermissionPrompt.LOCAL_NETWORK
    else -> null
}

/**
 * H2-03: jsou oznámení potřeba a už se na ně uživatel ptal? Oznámení o žádostech mají vlastní příznak „zeptáno“:
 * kdo je dřív odmítl jen kvůli službě živého doručování, uslyší nový důvod jednou.
 */
internal fun notificationNeed(
    liveDelivery: Boolean,
    requestsPossible: Boolean,
    askedForService: Boolean,
    askedForRequests: Boolean,
): Pair<Boolean, Boolean> =
    (liveDelivery || requestsPossible) to (if (requestsPossible) askedForRequests else askedForService)

private fun Context.isGranted(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/**
 * Vysvětlí a vyžádá oprávnění v kontextu místo tichého dotazu při každém spuštění.
 * Android 13+ bez POST_NOTIFICATIONS skrývá oznámení o žádostech i oznámení služby živého doručování.
 * [requestsPossible]: může přijít žádost, o které rozhoduje uživatel (spárovaný kontakt, čekající žádost o spárování,
 * dítě čekající na rodiče); `null`, dokud se to neví (nic se neukáže, aby se okno nevyměnilo pod rukou). Když už není
 * na co se ptát, zobrazí [afterPrompts] (další jednorázová upozornění), aby se dvě okna nepřekrývala.
 */
@Composable
internal fun StartupPermissionPrompts(
    settings: Settings,
    networkMode: NetworkMode,
    requestsPossible: Boolean? = false,
    afterPrompts: @Composable () -> Unit = {},
) {
    val ctx = LocalContext.current
    // Zvyšuje se po každé odpovědi, aby se přepočítal další krok.
    var round by rememberSaveable { mutableStateOf(0) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { round++ }
    val lanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { round++ }
    val liveDelivery by settings.liveDeliveryEnabledFlow.collectAsStateWithLifecycle()
    val requests = requestsPossible ?: return

    val prompt = remember(round, networkMode, liveDelivery, requests) {
        val (needed, asked) = notificationNeed(
            liveDelivery = liveDelivery,
            requestsPossible = requests,
            askedForService = settings.getRaw(KEY_NOTIFICATIONS_ASKED) == "true",
            askedForRequests = settings.getRaw(KEY_REQUEST_NOTIFICATIONS_ASKED) == "true",
        )
        nextPermissionPrompt(
            sdkInt = Build.VERSION.SDK_INT,
            notificationsGranted = Build.VERSION.SDK_INT < 33 || ctx.isGranted(Manifest.permission.POST_NOTIFICATIONS),
            notificationsAsked = asked,
            localNetworkGranted = ctx.isGranted(ACCESS_LOCAL_NETWORK),
            localNetworkAsked = settings.getRaw(KEY_LOCAL_NETWORK_ASKED) == "true",
            networkMode = networkMode,
            notificationsNeeded = needed,
        )
    }
    if (prompt == null) {
        afterPrompts()
        return
    }

    fun markAsked() {
        if (prompt == PermissionPrompt.NOTIFICATIONS) {
            settings.put(KEY_NOTIFICATIONS_ASKED, "true")
            settings.put(KEY_REQUEST_NOTIFICATIONS_ASKED, "true")
        } else {
            settings.put(KEY_LOCAL_NETWORK_ASKED, "true")
        }
    }

    val (title, body) = when (prompt) {
        PermissionPrompt.NOTIFICATIONS -> stringResource(R.string.play_prompt_notifications_title) to
            stringResource(R.string.play_prompt_notifications_body)
        PermissionPrompt.LOCAL_NETWORK -> tr("Povolit místní síť?", "Allow the local network?") to
            tr(
                "Díky přístupu k místní síti si Pulse4 vyměňuje data přímo se zařízeními rodiny na stejné Wi-Fi, ",
                "With access to the local network, Pulse4 exchanges data directly with your family's devices on the same Wi-Fi, ",
            ) +
            tr("rychleji a bez internetu.", "faster and without the internet.")
    }
    AlertDialog(
        onDismissRequest = { markAsked(); round++ },
        title = { Text(title) },
        text = { DialogText(body) },
        confirmButton = {
            TextButton(onClick = {
                markAsked()
                when (prompt) {
                    PermissionPrompt.NOTIFICATIONS -> if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    PermissionPrompt.LOCAL_NETWORK -> lanLauncher.launch(ACCESS_LOCAL_NETWORK)
                }
            }) { Text(stringResource(R.string.ui_povolit)) }
        },
        dismissButton = {
            TextButton(onClick = { markAsked(); round++ }) { Text(stringResource(R.string.ui_ted_ne)) }
        },
    )
}
