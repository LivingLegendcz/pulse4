@file:Suppress("FunctionNaming")

package app.pulse4.android.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.StringRes
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable

/**
 * Review I-01 / G-01: the steps that can take the identity away for good ask for the phone's screen lock first: a new
 * key that every contact follows, a backup that carries the key, and taking back an identity that was moved away.
 * Whoever holds an unlocked phone can read what the app shows, but must not be able to walk away with the identity
 * (the contacts would follow the new key and the owner's own backup would stop working). The system asks, with the
 * PIN, pattern, password or biometrics the phone is set up with; the app never sees the secret.
 *
 * Without a screen lock there is nothing to ask and the step goes on as before; the same when the system cannot show
 * its confirmation at all (nobody who merely holds the phone can cause that).
 *
 * [asking] is the caller's saved state: the caller sets it to start the check and clears it in [onResult].
 */
@Composable
internal fun OwnerCheck(asking: Boolean, @StringRes reason: Int, onResult: (confirmed: Boolean) -> Unit) {
    val context = LocalContext.current
    val title = stringResource(R.string.identity_owner_check_title)
    val text = stringResource(reason)
    val result by rememberUpdatedState(onResult)
    // Saved: an activity recreated under the system's screen must not start the confirmation a second time.
    var launched by rememberSaveable { mutableStateOf(false) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { answer ->
        launched = false
        result(answer.resultCode == Activity.RESULT_OK)
    }
    LaunchedEffect(asking) {
        if (!asking || launched) return@LaunchedEffect
        val intent = ownerCheckIntent(context, title, text)
        if (intent == null) {
            result(true)
            return@LaunchedEffect
        }
        launched = true
        runCatchingCancellable { launcher.launch(intent) }.onFailure { e ->
            PLog.w("OwnerCheck") { "Screen lock confirmation not available: ${e.javaClass.simpleName}" }
            launched = false
            result(true)
        }
    }
}

/** The system's confirmation of the screen lock, or `null` when the phone has none. */
@Suppress("DEPRECATION") // the platform's own screen; androidx.biometric would be a new dependency
internal fun ownerCheckIntent(context: Context, title: String, text: String): Intent? {
    val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager ?: return null
    return if (keyguard.isDeviceSecure) keyguard.createConfirmDeviceCredentialIntent(title, text) else null
}
