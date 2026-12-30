package app.pulse4.android.work

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.ProcessExit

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
