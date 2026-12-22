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
import androidx.compose.material3.Text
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

private const val ACCESS_LOCAL_NETWORK = "android.permission.ACCESS_LOCAL_NETWORK"
private const val KEY_NOTIFICATIONS_ASKED = "perm.notifications.asked"
private const val KEY_LOCAL_NETWORK_ASKED = "perm.localNetwork.asked"

/** Které vysvětlení oprávnění se má právě ukázat (bod 34 analýzy). */
internal enum class PermissionPrompt { NOTIFICATIONS, LOCAL_NETWORK }

/**
 * Čistá rozhodovací logika: nejdřív oznámení (Android 13+), potom místní síť (Android 17+),
 * každé nejvýš jednou a jen pokud ještě není uděleno. Místní síť jen v režimech, které ji používají.
 *
 * Oznámení se žádají jen tehdy, když je aplikace opravdu ukazuje ([notificationsNeeded]): jediné trvalé
 * oznámení má volitelné živé doručování. Při jeho zapnutí se o oprávnění žádá přímo u přepínače; tady jde
 * o pojistku pro případ, že je zapnuté a oprávnění chybí (obnova ze zálohy, odebrání v systému).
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

private fun Context.isGranted(permission: String): Boolean =
    checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED

/**
 * Vysvětlí a vyžádá oprávnění v kontextu místo tichého dotazu při každém spuštění.
 * Android 13+ bez POST_NOTIFICATIONS skrývá oznámení služby živého doručování. Když už není na co se ptát,
 * zobrazí [afterPrompts] (další jednorázová upozornění), aby se dvě okna nepřekrývala.
 */
@Composable
internal fun StartupPermissionPrompts(settings: Settings, networkMode: NetworkMode, afterPrompts: @Composable () -> Unit = {}) {
    val ctx = LocalContext.current
    // Zvyšuje se po každé odpovědi, aby se přepočítal další krok.
    var round by rememberSaveable { mutableStateOf(0) }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { round++ }
    val lanLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { round++ }
    val liveDelivery by settings.liveDeliveryEnabledFlow.collectAsStateWithLifecycle()

    val prompt = remember(round, networkMode, liveDelivery) {
        nextPermissionPrompt(
            sdkInt = Build.VERSION.SDK_INT,
            notificationsGranted = Build.VERSION.SDK_INT < 33 || ctx.isGranted(Manifest.permission.POST_NOTIFICATIONS),
            notificationsAsked = settings.getRaw(KEY_NOTIFICATIONS_ASKED) == "true",
            localNetworkGranted = ctx.isGranted(ACCESS_LOCAL_NETWORK),
            localNetworkAsked = settings.getRaw(KEY_LOCAL_NETWORK_ASKED) == "true",
            networkMode = networkMode,
            notificationsNeeded = liveDelivery,
        )
    }
    if (prompt == null) {
        afterPrompts()
        return
    }

    fun markAsked() {
        val key = if (prompt == PermissionPrompt.NOTIFICATIONS) KEY_NOTIFICATIONS_ASKED else KEY_LOCAL_NETWORK_ASKED
        settings.put(key, "true")
    }

    val (title, body) = when (prompt) {
        PermissionPrompt.NOTIFICATIONS -> stringResource(R.string.play_prompt_notifications_title) to
            stringResource(R.string.play_prompt_notifications_body)
        PermissionPrompt.LOCAL_NETWORK -> "Povolit místní síť?" to
            "Díky přístupu k místní síti si Pulse4 vyměňuje data přímo se zařízeními rodiny na stejné Wi-Fi, " +
            "rychleji a bez internetu."
    }
    AlertDialog(
        onDismissRequest = { markAsked(); round++ },
        title = { Text(title) },
        text = { Text(body) },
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
