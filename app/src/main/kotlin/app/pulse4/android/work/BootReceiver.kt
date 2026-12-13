package app.pulse4.android.work

import app.pulse4.domain.runCatchingCancellable
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.content.ContextCompat
import app.pulse4.domain.PLog

/**
 * Po startu telefonu nebo aktualizaci aplikace obnoví periodický WorkManager
 * a spustí trvalou službu na pozadí (pokud ji uživatel nevypnul v Nastavení).
 *
 * Službu startuje přímo v [onReceive], dokud platí výjimka Androidu pro start foreground služby po BOOT_COMPLETED.
 * Dřívější cesta přes [PulseSyncService.syncState] nejdřív asynchronně čekala na migraci / úložiště; to mohlo trvat
 * déle, než výjimka platí (nebo než systém proces receiveru ukončil), a služba se po restartu telefonu nespustila.
 * Vypnutí v Nastavení respektuje sama služba: po načtení úložiště se v takovém případě hned ukončí.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in HANDLED_ACTIONS) return
        val appCtx = context.applicationContext
        runCatchingCancellable { Scheduler.schedulePeriodic(appCtx) }
        val started = runCatchingCancellable {
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, PulseSyncService::class.java))
        }.onFailure {
            PLog.w(TAG, it) { "Start služby po $action selhal; zkusím syncState" }
        }.isSuccess
        if (!started) PulseSyncService.syncState(appCtx)
    }

    companion object {
        private const val TAG = "BootReceiver"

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
