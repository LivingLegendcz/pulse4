package app.pulse4.android.work

import android.companion.CompanionDeviceService
import android.os.Build
import androidx.annotation.RequiresApi
import app.pulse4.domain.PLog

/**
 * Tichý režim čtení vedle Garmin Connect: Android tuto službu sám připojí, když se hodinky spojí s telefonem, a po
 * odpojení ji zase pustí. Po tu dobu drží proces naživu bez služby v popředí a bez oznámení. Čtení samotné běží
 * v [BleSessions]; tady se jen znovu rozběhne, když Android proces mezitím ukončil.
 */
@RequiresApi(Build.VERSION_CODES.S)
class QuietWatchService : CompanionDeviceService() {
    override fun onCreate() {
        super.onCreate()
        resume("bound")
    }

    // Android 13 a novější volá verzi s AssociationInfo, která sama předá adresu sem.
    @Deprecated("Android 12")
    override fun onDeviceAppeared(address: String) = resume("watch appeared")

    @Deprecated("Android 12")
    override fun onDeviceDisappeared(address: String) = PLog.i(TAG) { "watch disappeared" }

    override fun onDestroy() {
        PLog.i(TAG) { "unbound" }
        super.onDestroy()
    }

    private fun resume(why: String) {
        PLog.i(TAG) { why }
        if (BleSessions.quietMarker.isSet(this) && BleSessions.listenMarker.isSet(this)) BleSessions.startListening(this)
    }

    private companion object {
        const val TAG = "QuietWatch"
    }
}
