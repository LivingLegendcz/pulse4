package app.pulse4.android.work

import android.companion.CompanionDeviceService
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.annotation.RequiresApi
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable

/**
 * Tichý režim čtení vedle Garmin Connect: Android tuto službu sám připojí, když se hodinky spojí s telefonem, a po
 * odpojení ji zase pustí. Po tu dobu drží proces naživu bez služby v popředí a bez oznámení. Čtení samotné běží
 * v [BleSessions]; tady se jen znovu rozběhne, když Android proces mezitím ukončil.
 *
 * Služba se navíc sama spustí jako obyčejná (bez oznámení). Zavření aplikace v seznamu spuštěných aplikací pak proces
 * neukončí, a když ho telefon přesto ukončí, Android službu vrátí (START_STICKY). Po odpojení hodinek skončí.
 */
@RequiresApi(Build.VERSION_CODES.S)
class QuietWatchService : CompanionDeviceService() {
    override fun onCreate() {
        super.onCreate()
        alive = true
        resume("created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onTaskRemoved(rootIntent: Intent?) = PLog.i(TAG) { "app closed in recents, reading goes on" }

    // Android 13 a novější volá verzi s AssociationInfo, která sama předá adresu sem.
    @Deprecated("Android 12")
    override fun onDeviceAppeared(address: String) = resume("watch appeared")

    @Deprecated("Android 12")
    override fun onDeviceDisappeared(address: String) {
        PLog.i(TAG) { "watch disappeared" }
        stopSelf()
    }

    override fun onDestroy() {
        alive = false
        PLog.i(TAG) { "destroyed" }
        super.onDestroy()
    }

    private fun resume(why: String) {
        PLog.i(TAG) { why }
        if (!BleSessions.quietWanted(this)) return
        runCatchingCancellable { startService(Intent(this, QuietWatchService::class.java)) }
            .onFailure { PLog.w(TAG, it) { "cannot start; only the system binding holds the process" } }
        BleSessions.startListening(this)
    }

    companion object {
        private const val TAG = "QuietWatch"

        /** Drží teď systém nebo vlastní spuštění tuto službu? */
        @Volatile var alive = false
            private set

        fun stop(context: Context) {
            context.stopService(Intent(context, QuietWatchService::class.java))
        }
    }
}
