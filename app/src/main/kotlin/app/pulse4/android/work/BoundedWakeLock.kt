package app.pulse4.android.work

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable

/**
 * Částečný wakelock s pevným časovým limitem: zapomenuté držení telefon vzhůru nenechá. Kratší žádost delší
 * držení nezkracuje (nové `acquire` s limitem by jinak předchozí limit nahradilo).
 */
internal class BoundedWakeLock(private val tag: String) {
    private var wakeLock: PowerManager.WakeLock? = null

    /** Do kdy (elapsedRealtime) wakelock drží poslední žádost. */
    private var heldUntilMs = 0L

    @Synchronized
    fun hold(appContext: Context, timeoutMs: Long) {
        runCatchingCancellable {
            val until = SystemClock.elapsedRealtime() + timeoutMs
            if (heldUntilMs >= until) return
            val lockObj = wakeLock ?: (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            lockObj?.acquire(timeoutMs)
            heldUntilMs = until
        }.onFailure { PLog.w("BoundedWakeLock", it) { "Wakelock not available" } }
    }

    @Synchronized
    fun release() {
        runCatchingCancellable {
            heldUntilMs = 0L
            val lockObj = wakeLock
            if (lockObj?.isHeld == true) lockObj.release()
        }
    }
}
