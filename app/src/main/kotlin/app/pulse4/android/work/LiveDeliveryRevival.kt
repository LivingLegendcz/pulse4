package app.pulse4.android.work

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.core.content.ContextCompat
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.LiveDeliveryRevivalPolicy
import app.pulse4.ui.LiveDeliveryState
import app.pulse4.ui.ProcessExit

/**
 * Návrat živého doručování, které Android ukončil (nedostatek paměti, úklid na pozadí). [ShareWorker] službu zkusí
 * spustit znovu; když to Android z pozadí nedovolí, nabídne ji oznámení, jednou za každé přerušení. Službu, kterou
 * uživatel sám zastavil v systému, nevrací ani nenabízí: počká na otevření aplikace nebo start telefonu.
 */
internal object LiveDeliveryRevival {
    private const val TAG = "LiveDeliveryRevival"

    /** Služba naposledy běžela od času vzniku stopy; starší ukončení procesu se jí netýkají. */
    private val hosted = StartMarker("live-delivery.since")
    private val stoppedByUser = StartMarker("live-delivery.stopped")
    private val offered = StartMarker("live-delivery.offered")

    /** Služba běží: předchozí přerušení je vyřízené. */
    fun onHosted(context: Context) {
        hosted.set(context, on = false)
        hosted.set(context, on = true)
        forget(context)
    }

    /** Zapomene přerušení a zruší nabídku (služba běží, nebo ji uživatel vypnul). */
    fun forget(context: Context) {
        stoppedByUser.set(context, on = false)
        offered.set(context, on = false)
        LiveDeliveryNotifications(context).cancelOffer()
    }

    /** Pojistka z periodické úlohy; volat mimo hlavní vlákno a až po `awaitStartupReady`. */
    fun check(context: Context, sl: ServiceLocator) {
        if (LiveDelivery.state(sl) != LiveDeliveryState.RUNNING) return forget(context)
        if (ExchangeLoop.isHostActive(ExchangeLoop.Host.LIVE_SERVICE) || isStoppedByUser(context)) return
        PLog.i(TAG) { "live delivery is gone, starting it again" }
        runCatchingCancellable { ContextCompat.startForegroundService(context, Intent(context, PulseSyncService::class.java)) }
            .onFailure { onRefused(context) }
    }

    /** Android start z pozadí odmítl: nabídnout obnovení oznámením, pokud ho uživatel k tomuto přerušení ještě neviděl. */
    fun onRefused(context: Context) {
        if (offered.isSet(context) || isStoppedByUser(context)) return
        if (LiveDeliveryNotifications(context).offerResume()) offered.set(context, on = true)
    }

    /** Evidence systému drží jen posledních pár ukončení, proto se zjištěné zastavení pamatuje ve vlastní stopě. */
    private fun isStoppedByUser(context: Context): Boolean {
        if (!stoppedByUser.isSet(context) && LiveDeliveryRevivalPolicy.stoppedByUser(context.recentProcessExits(max = 0), hosted.setAt(context))) {
            stoppedByUser.set(context, on = true)
        }
        return stoppedByUser.isSet(context)
    }
}

/** Poslední ukončení procesu z evidence Androidu (API 30+), nejvýš [max] (0 = všechna): jen důvod, čas a krátký popis. */
internal fun Context.recentProcessExits(max: Int): List<ProcessExit> {
    val manager = getSystemService(ActivityManager::class.java)
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || manager == null) return emptyList()
    return runCatchingCancellable { manager.getHistoricalProcessExitReasons(packageName, 0, max) }.getOrDefault(emptyList())
        .map { ProcessExit(exitReasonName(it.reason), it.timestamp, it.description) }
}

private fun exitReasonName(reason: Int): String = when (reason) {
    ApplicationExitInfo.REASON_ANR -> "ANR"
    ApplicationExitInfo.REASON_CRASH -> "CRASH"
    ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
    ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
    ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    ApplicationExitInfo.REASON_USER_REQUESTED -> ProcessExit.USER_REQUESTED
    ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    else -> "OTHER_$reason"
}
