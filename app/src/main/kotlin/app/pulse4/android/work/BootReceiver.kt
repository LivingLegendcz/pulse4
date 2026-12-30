package app.pulse4.android.work

import app.pulse4.domain.runCatchingCancellable
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Po startu telefonu nebo aktualizaci aplikace obnoví periodický WorkManager (importy a sdílení).
 *
 * Služba v popředí se tu spouští jen tehdy, když si uživatel sám zapnul průběžné čtení hodinek nebo stálé spojení
 * s nimi ([BleSessions.startListening]; v tichém režimu bez služby, viz [QuietWatchService]). Ve výchozím stavu se po
 * startu telefonu nespustí nic. Rozhoduje se podle stopy [StartMarker], která je čitelná synchronně: služba se musí
 * spustit přímo v [onReceive], dokud platí výjimka Androidu pro start služby po BOOT_COMPLETED, a čekání na šifrované
 * úložiště by ji mohlo propást.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action
        if (action == null || action !in HANDLED_ACTIONS) return
        val appCtx = context.applicationContext
        runCatchingCancellable { Scheduler.schedulePeriodic(appCtx) }
        if (BleSessions.listenMarker.isSet(appCtx)) BleSessions.startListening(appCtx)
    }

    companion object {
        /**
         * Jen akce chráněné systémem. QUICKBOOT_POWERON chráněná není (mohla ji poslat libovolná aplikace, audit
         * 2026-12) a dnešní ROM posílají i BOOT_COMPLETED; WorkManager si naplánovanou práci stejně drží sám.
         */
        val HANDLED_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
        )
    }
}
