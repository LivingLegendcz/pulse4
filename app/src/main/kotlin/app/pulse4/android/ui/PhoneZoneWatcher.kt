package app.pulse4.android.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Sleduje změnu časového pásma telefonu (G-04). V režimu „podle telefonu“ se po přeletu musí hned přepočítat
 * formátování časů i „dnes“; bez toho by běžící aplikace ukazovala časy ve starém pásmu až do restartu.
 * Registruje se za běhu (žádný zápis v manifestu), po dobu života activity.
 */
internal class PhoneZoneWatcher private constructor(private val onChanged: () -> Unit) : BroadcastReceiver() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_TIMEZONE_CHANGED) return
        // Nastavení může sáhnout do šifrované DB, proto mimo hlavní vlákno.
        scope.launch {
            runCatchingCancellable { onChanged() }
                .onFailure { e -> PLog.e("PhoneZoneWatcher", e) { "Zone refresh failed" } }
        }
    }

    fun unregister(context: Context) {
        runCatchingCancellable { context.unregisterReceiver(this) }
        scope.cancel()
    }

    companion object {
        fun register(context: Context, onChanged: () -> Unit): PhoneZoneWatcher {
            val watcher = PhoneZoneWatcher(onChanged)
            // Systémové vysílání; NOT_EXPORTED brání tomu, aby ho podvrhla jiná aplikace.
            ContextCompat.registerReceiver(
                context, watcher, IntentFilter(Intent.ACTION_TIMEZONE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            return watcher
        }
    }
}
