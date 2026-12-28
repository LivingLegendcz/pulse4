package app.pulse4.android.work

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.content.ContextCompat
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.LiveDeliveryState
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Volitelné „živé doručování“: služba v popředí typu `specialUse`, která drží proces a spojení se sítí Reticulum při
 * životě i se zavřenou aplikací, aby data od kontaktů a žádosti o souhlas přicházely průběžně.
 *
 * Co služba NEDĚLÁ (revize I-04 / G-08): nespouští importy z Garminu, Withings ani Health Connect a není obecným
 * plánovačem. Ty jsou odložitelné a běží ve WorkManageru ([ImportWorker]). Služba je ve výchozím stavu vypnutá,
 * má viditelné oznámení s tlačítkem „Vypnout“ a běží jen, dokud je s kým si data vyměňovat
 * ([app.pulse4.ui.LiveDeliveryPolicy]). Vlastní výměnu provádí [ExchangeLoop], služba je jen jeho hostitel.
 *
 * Když Android službu ukončí, vrátí ji [LiveDeliveryRevival], pokud to z pozadí jde, jinak ji nabídne oznámením.
 * Vždy ji obnoví další otevření aplikace nebo start telefonu.
 */
class PulseSyncService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchJob: Job? = null

    private val notifications by lazy { LiveDeliveryNotifications(this) }
    private val wakePoker by lazy { WakePoker(this) }
    private val hostLock = Any()
    private var released = false

    /** Počet přijatých požadavků na start; čte a mění se jen na hlavním vlákně. */
    private var startGeneration = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        notifications.ensureChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Vždy nejdřív do popředí: po startForegroundService to Android vyžaduje do několika sekund.
        val promoted = try {
            promoteToForeground(getString(R.string.play_live_status_starting))
            true
        } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
            // Start z pozadí (restart služby systémem na Androidu 12+) nebo odebrané oprávnění: neběžet potají.
            PLog.w(TAG, e) { "startForeground not allowed; live delivery resumes when the app is opened" }
            LiveDeliveryRevival.onRefused(this)
            stopSelf()
            false
        }
        if (!promoted) return START_NOT_STICKY
        startGeneration++
        if (intent?.action == ACTION_SYNC_NOW) ExchangeLoop.signal()
        if (watchJob?.isActive != true) launchWatch()
        return START_STICKY
    }

    /**
     * Sleduje, zda má služba dál běžet, a podle stavu sítě přepisuje text oznámení. O ukončení se rozhoduje na
     * hlavním vlákně stejně jako v [onStartCommand]: přišel-li mezitím nový požadavek na start, služba se
     * neukončí a stav se vyhodnotí znovu (rychlé vypnutí a zapnutí v Nastavení).
     */
    private fun launchWatch() {
        val generation = startGeneration
        val sl = (applicationContext as Pulse4App).services
        watchJob = scope.launch {
            val stillWanted = watch(sl)
            withContext(Dispatchers.Main.immediate) {
                if (generation != startGeneration) {
                    launchWatch()
                } else {
                    if (!stillWanted) LiveDelivery.mark(applicationContext, on = false)
                    stopNow()
                }
            }
        }
    }

    /** Skončí, až služba běžet nemá (`false`), nebo když sledování selže (`true`: přání uživatele se nemění). */
    private suspend fun watch(sl: ServiceLocator): Boolean {
        // R4-1: bez připraveného úložiště (obnova klíče) služba neběží; práci drží WorkManager.
        if (!sl.awaitStartupReady()) {
            PLog.w(TAG) { "Storage not ready (recovery pending); stopping live delivery" }
            return true
        }
        return runCatchingCancellable {
            LiveDelivery.migrateLegacyOnce(applicationContext, sl)
            combine(LiveDelivery.stateFlow(sl), sl.settings.networkModeFlow, sl.gatewayHealth) { state, mode, gw ->
                Triple(state, mode, gw)
            }.takeWhile { (state, _, _) -> state == LiveDeliveryState.RUNNING }.collect { (_, mode, gw) ->
                host()
                notifications.update(NOTIFICATION_ID, notifications.statusText(mode, gw))
            }
            // Tok skončil: uživatel službu vypnul, přešel na ruční režim sítě nebo odebral poslední kontakt.
            false
        }.onFailure { PLog.w(TAG, it) { "Live delivery watch failed; stopping" } }.getOrDefault(true)
    }

    /** Přihlásí službu jako hostitele smyčky výměny; opakované volání nic nemění. */
    private fun host() {
        synchronized(hostLock) {
            if (released || ExchangeLoop.isHostActive(ExchangeLoop.Host.LIVE_SERVICE)) return
            LiveDelivery.mark(applicationContext, on = true)
            LiveDeliveryRevival.onHosted(applicationContext)
            ExchangeLoop.acquire(ExchangeLoop.Host.LIVE_SERVICE, applicationContext)
            LiveDeliveryAlarm.schedule(applicationContext)
            wakePoker.register()
        }
    }

    /** Odhlásí hostitele a uklidí budík i přijímač. Po zavolání už se služba hostitelem znovu nestane. */
    private fun unhost() {
        synchronized(hostLock) {
            released = true
            ExchangeLoop.release(ExchangeLoop.Host.LIVE_SERVICE)
            LiveDeliveryAlarm.cancel(applicationContext)
            wakePoker.unregister()
        }
    }

    private fun stopNow() {
        unhost()
        runCatchingCancellable { stopForeground(STOP_FOREGROUND_REMOVE) }
        stopSelf()
    }

    override fun onDestroy() {
        unhost()
        watchJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun promoteToForeground(text: String) {
        val notif = notifications.build(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
    }

    companion object {
        private const val TAG = "PulseSyncService"
        private const val NOTIFICATION_ID = 4109
        const val ACTION_SYNC_NOW = "app.pulse4.android.action.SYNC_NOW"

        private val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val syncMutex = Mutex()

        /** `true`, dokud v tomto procesu tiká smyčka výměny (viditelné UI nebo živé doručování). */
        fun hasFreshHeartbeat(nowMs: Long): Boolean = ExchangeLoop.hasFreshHeartbeat(nowMs)

        /**
         * Uvede službu do souladu s nastavením: spustí ji, když má živé doručování běžet, jinak ji nechá skončit.
         * Volá se jen ve chvílích, kdy je aplikace v popředí (otevření aplikace, přepínač v Nastavení); start
         * z pozadí Android 12+ odmítne, což se jen zaloguje. Čtení nastavení běží mimo hlavní vlákno.
         */
        fun syncState(context: Context, triggerSyncNow: Boolean = false) {
            val appCtx = context.applicationContext
            syncScope.launch {
                val services = (appCtx as Pulse4App).services
                // R4-3: nastavení (a tím DB) se poprvé otevírá jen v awaitMigrations, ne souběžně s ní.
                // R4-1: s poškozeným klíčem službu nespouštíme (obnova běží v UI).
                if (!services.awaitStartupReady()) return@launch
                syncMutex.withLock {
                    runCatchingCancellable { LiveDelivery.migrateLegacyOnce(appCtx, services) }
                        .onFailure { PLog.w(TAG, it) { "Legacy background service migration failed" } }
                    val shouldRun = runCatchingCancellable {
                        LiveDelivery.state(services) == LiveDeliveryState.RUNNING
                    }.getOrDefault(false)
                    LiveDelivery.mark(appCtx, shouldRun)
                    if (!shouldRun) LiveDeliveryRevival.forget(appCtx)
                    val running = ExchangeLoop.isHostActive(ExchangeLoop.Host.LIVE_SERVICE)
                    val intent = Intent(appCtx, PulseSyncService::class.java)
                    if (shouldRun && !running) {
                        runCatchingCancellable { ContextCompat.startForegroundService(appCtx, intent) }
                            .onFailure { PLog.w(TAG, it) { "Live delivery cannot start from the current state" } }
                    } else if (!shouldRun && running) {
                        // Běžící služba už je v popředí, takže ji lze bezpečně zastavit zvenku; právě startovaná
                        // služba se ukončí sama, jakmile si stav přečte (stopService před startForeground by spadl).
                        runCatchingCancellable { appCtx.stopService(intent) }
                    }
                }
                if (triggerSyncNow) ExchangeLoop.signal()
            }
        }
    }
}
