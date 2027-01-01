package app.pulse4.android.ui

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.view.WindowManager
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.platform.LocalContext

/**
 * Bezpečnostní audit M6: dokud je obrazovka s citlivým obsahem (heslo zálohy, obnova klíčů) zobrazená,
 * okno má `FLAG_SECURE`, takže se neobjeví v náhledu posledních aplikací, na screenshotu ani při castingu.
 * Vnořená použití se počítají, aby odchod jedné obrazovky nezrušil ochranu jiné.
 */
@Composable
fun SecureWindowEffect() {
    val activity = LocalContext.current.findActivity() ?: return
    DisposableEffect(activity) {
        SecureWindowCounter.acquire(activity)
        onDispose { SecureWindowCounter.release(activity) }
    }
}

internal object SecureWindowCounter {
    private var count = 0

    fun acquire(activity: Activity) {
        if (count++ == 0) activity.window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }

    fun release(activity: Activity) {
        if (count > 0 && --count == 0) activity.window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

internal tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
