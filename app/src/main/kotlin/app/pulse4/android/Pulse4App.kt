package app.pulse4.android

import app.pulse4.domain.runCatchingCancellable
import android.app.Application
import android.os.StrictMode
import android.util.Log
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.work.ExchangeLoop
import app.pulse4.android.work.LiveDelivery
import app.pulse4.android.work.BleSessions
import app.pulse4.android.work.PulseSyncService
import app.pulse4.android.work.Scheduler
import app.pulse4.domain.PLog
import app.pulse4.ui.ForegroundCatchUp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

class Pulse4App : Application() {
    val services: ServiceLocator by lazy { ServiceLocator(this) }
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onConfigurationChanged(newConfig: android.content.res.Configuration) {
        super.onConfigurationChanged(newConfig)
        applyAppLanguage()
    }

    override fun onCreate() {
        super.onCreate()
        applyAppLanguage()
        // I-09: pád se zapíše do telefonu (třídy výjimek a místa v kódu, bez textu); uvede ho zpráva o stavu.
        app.pulse4.android.diagnostics.CrashRecorder.install({ java.io.File(noBackupFilesDir, "diagnostics") }, BuildConfig.VERSION_CODE)
        app.pulse4.android.work.AppProcess.markStarted()
        PLog.isDebug = BuildConfig.DEBUG
        app.pulse4.android.diagnostics.DiagnosticsLog.init(this)
        // Prošlé diagnostické ZIPy (rozšifrovaná data) smazat při každém startu.
        java.util.concurrent.Executors.newSingleThreadExecutor().also { ex -> ex.execute { app.pulse4.android.diagnostics.DiagnosticsRetention.purge(java.io.File(cacheDir, "diagnostics"), System.currentTimeMillis()) }; ex.shutdown() }
        PLog.sink = PLog.Sink { level, tag, message, throwable ->
            app.pulse4.android.diagnostics.DiagnosticsLog.append(level, tag, message)
            when (level) {
                // Release: podrobné zprávy jen do logu Diagnostiky, ne do systémového logcatu.
                PLog.Level.DEBUG -> if (BuildConfig.DEBUG) Log.d(tag, message)
                PLog.Level.INFO -> if (BuildConfig.DEBUG) Log.i(tag, message)
                PLog.Level.WARN -> if (!BuildConfig.DEBUG) {
                    // V release R8 odstraňuje přímé Log.w; PLog.w již zprávu redigoval a posílá ji přes Log.e (NEW-10).
                    Log.e(tag, "[WARN] $message")
                } else if (throwable != null) {
                    Log.w(tag, message, throwable)
                } else {
                    Log.w(tag, message)
                }
                PLog.Level.ERROR -> if (throwable != null) Log.e(tag, message, throwable) else Log.e(tag, message)
            }
        }
        if (BuildConfig.DEBUG) {
            // L5 (R4-3): v debug buildu se každé čtení / zápis disku na hlavním vlákně loguje (tag StrictMode).
            // Záměrně BEZ penaltyDeath: debug APK používají i reální uživatelé, pád by je potrestal za
            // případné zbývající porušení. Porušení hlídá upgrade test (grep StrictMode v logcatu).
            runCatchingCancellable {
                StrictMode.setThreadPolicy(
                    StrictMode.ThreadPolicy.Builder()
                        .detectDiskReads()
                        .detectDiskWrites()
                        .penaltyLog()
                        .build()
                )
            }
        }

        services.onStorageReady = {
            PulseSyncService.syncState(this)
            // Po obnově úložiště může být databáze nová a při poškozeném klíči se sledování při startu ani nespustilo.
            watchLiveDeliveryState()
            onStorageReady()
        }
        appScope.launch {
            // Dvě jedinečné periodické úlohy (import a sdílení); opakované volání je idempotentní.
            runCatchingCancellable { Scheduler.schedulePeriodic(this@Pulse4App) }
            // Jednorázová asynchronní migrace + warmUp nastavení pod jedním zámkem před startem transportu (R3-1, R3-13).
            // R4-1: awaitStartupReady nikdy nevyhazuje; false = poškozený / nedostupný klíč → čeká se na obnovu v UI.
            if (!services.awaitStartupReady()) {
                PLog.e("Pulse4App") { "Critical secret corrupted; deferring background startup until recovery" }
                return@launch
            }
            onStorageReady()
        }

        watchLiveDeliveryState()
    }

    /**
     * Žádná služba v popředí se při startu procesu nespouští (revize I-04 / G-08). Volitelné živé doručování se
     * uvádí do souladu s nastavením jen z popředí: při otevření aplikace ([onAppForeground]) a tady při změně
     * přepínače, režimu sítě nebo při prvním kontaktu. Opakované volání předchozí sledování nahradí.
     */
    private fun watchLiveDeliveryState() {
        val watch = appScope.launch(start = CoroutineStart.LAZY) {
            if (!services.awaitStartupReady()) return@launch
            runCatchingCancellable {
                LiveDelivery.stateFlow(services).drop(1).collect { PulseSyncService.syncState(this@Pulse4App) }
            }.onFailure { e -> PLog.w("Pulse4App", e) { "Live delivery state watch failed" } }
        }
        // Sledování čte kontakty z databáze platné při svém spuštění: po obnově úložiště (G-10) ho nahradí nové.
        liveDeliveryWatch.getAndSet(watch)?.cancel()
        watch.start()
    }

    private val liveDeliveryWatch = java.util.concurrent.atomic.AtomicReference<Job?>(null)

    /**
     * G-10: práce, která potřebuje čitelné úložiště (transport, most, odložené migrace, keepalive).
     * Volá se po startu procesu a znovu po úspěšné obnově úložiště klíčů, která dřív nechala pozadí vypnuté.
     */
    internal fun onStorageReady() {
        appScope.launch {
            // Withings heslo (volitelně zapamatované uživatelem) zůstává šifrované v SecretStore (Keystore);
            // maže se pouze při odpojení účtu nebo při odmítnutí heslem.
            // Inicializace P2P transportu (zaregistruje kontakty pro dešifrování příchozích zpráv). Síť mostu se tu
            // nespouští: start procesu kvůli workeru by jinak pokaždé navázal spojení s bránou, poslal announce a spustil
            // hledání na Wi-Fi. Most spustí až ten, kdo síť potřebuje (pumpa transportu, smyčka výměny při viditelném UI).
            runCatchingCancellable {
                services.transport
                services.runDeferredMigrationsIfNeeded()
            }.onFailure { e ->
                PLog.e("Pulse4App", e) { "Startup initialization failed" }
            }
            if (services.recoveryIssue.value != null) return@launch
            // Asynchronní backfill normalizovaných summary sloupců pro bleskurychlé procházení a škálování 10 000+ aktivit
            runCatchingCancellable {
                services.importService.backfillActivitySummaries()
            }
            // Tichý proaktivní keepalive Garmin & Withings relací: odložen, aby nesoutěžil se startem UI o síť a zámky.
            kotlinx.coroutines.delay(KEEPALIVE_DELAY_MS)
            // Gated MINOR (no verified guardian yet): no provider sessions; transport/pump above keeps running.
            if (runCatchingCancellable { services.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@launch
            if (services.importService.hasGarminCredentials()) {
                runCatchingCancellable { services.garminExt.ensureSession() }
            } else {
                runCatchingCancellable { services.importService.clearUnconfiguredGarminErrors() }
            }
            runCatchingCancellable { services.withings.renewSession(mayLogin = false) }
        }
    }

    private val startedElapsedMs = android.os.SystemClock.elapsedRealtime()
    private val lastForegroundRenewElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val lastCatchUpElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)
    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Počet viditelných oken aplikace; jen na hlavním vlákně. */
    private var visibleUi = 0
    private val releaseUiHost = Runnable { if (visibleUi == 0) ExchangeLoop.release(ExchangeLoop.Host.UI) }

    /**
     * Dokud se uživatel na aplikaci dívá, vyměňuje data s kontakty smyčka přímo v procesu (rychlá odezva na
     * souhlas rodiče i nová data). Bez viditelného UI ji zastupuje WorkManager, případně živé doručování.
     */
    fun onUiVisible() {
        visibleUi++
        mainHandler.removeCallbacks(releaseUiHost)
        ExchangeLoop.acquire(ExchangeLoop.Host.UI, this)
    }

    fun onUiHidden() {
        visibleUi = (visibleUi - 1).coerceAtLeast(0)
        // Krátký dojezd: otočení obrazovky smyčku nerestartuje a změna těsně před odchodem se stihne odeslat.
        if (visibleUi == 0) mainHandler.postDelayed(releaseUiHost, UI_HOST_LINGER_MS)
    }

    /**
     * Po spánku telefonu mohl Android importy na pozadí odložit o hodiny (G-09). Otevření aplikace je proto
     * dožene jednorázovou úlohou: ne během startu UI a nejvýš jednou za [ForegroundCatchUp.DEBOUNCE_MS].
     */
    private fun catchUpInForeground() {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastCatchUpElapsedMs.get()
        val delayMs = ForegroundCatchUp.delayMs(now, startedElapsedMs, last.takeIf { it != 0L }) ?: return
        if (!lastCatchUpElapsedMs.compareAndSet(last, now)) return
        appScope.launch {
            kotlinx.coroutines.delay(delayMs)
            if (!services.awaitStartupReady()) return@launch
            if (runCatchingCancellable { services.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@launch
            runCatchingCancellable { Scheduler.catchUpNow(this@Pulse4App) }
        }
    }

    /**
     * Called whenever the UI comes to the foreground. Silently checks the Withings session; a dead one is
     * renewed by the next import, so the user never sees a login prompt for something the app can fix itself. Debounced; the very first
     * launch is covered by the delayed startup keepalive, and the coordinator applies its own cooldowns.
     */
    fun onAppForeground() {
        // Živé doručování, které Android mezitím ukončil, se smí vrátit jen z popředí.
        PulseSyncService.syncState(this)
        appScope.launch { if (BleSessions.listenMarker.isSet(this@Pulse4App)) BleSessions.startListening(this@Pulse4App) }
        catchUpInForeground()
        syncHealthConnectInForeground()
        appScope.launch {
            if (!services.awaitStartupReady()) return@launch
            runCatchingCancellable { services.garminDirect.syncOnOpen() }.onFailure { PLog.w("Pulse4App", it) { "watch sync on open failed" } }
        }
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - startedElapsedMs < KEEPALIVE_DELAY_MS) return
        val last = lastForegroundRenewElapsedMs.get()
        if (last != 0L && now - last < FOREGROUND_RENEW_DEBOUNCE_MS) return
        if (!lastForegroundRenewElapsedMs.compareAndSet(last, now)) return
        appScope.launch {
            if (!services.awaitStartupReady()) return@launch
            if (runCatchingCancellable { services.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@launch
            runCatchingCancellable { services.withings.renewSession(mayLogin = false) }
        }
    }

    private val lastHealthConnectElapsedMs = java.util.concurrent.atomic.AtomicLong(0L)

    /**
     * Health Connect dovoluje číst bez zvláštního oprávnění jen v popředí. Při otevření aplikace (nejvýš jednou za
     * [HC_FOREGROUND_DEBOUNCE_MS]) se proto načtou nové změny; s oprávněním na pozadí to doplní i AutoSyncRunner.
     */
    private fun syncHealthConnectInForeground() {
        val now = android.os.SystemClock.elapsedRealtime()
        val last = lastHealthConnectElapsedMs.get()
        if (last != 0L && now - last < HC_FOREGROUND_DEBOUNCE_MS) return
        if (!lastHealthConnectElapsedMs.compareAndSet(last, now)) return
        appScope.launch {
            if (!services.awaitStartupReady()) return@launch
            // Stejná brána jako ImportWorker: čtení dat poskytovatele se při chybě brány neprovede.
            if (runCatchingCancellable { services.shareService.isAppGatedForGuardian() }.getOrDefault(true)) return@launch
            if (!services.settings.healthConnectEnabled) return@launch
            runCatchingCancellable { services.healthConnect.sync(System.currentTimeMillis(), background = false) }
                .onFailure { e ->
                    if (e is kotlinx.coroutines.CancellationException) throw e
                    PLog.w("Pulse4App", e) { "Health Connect foreground sync failed" }
                }
        }
    }

    private companion object {
        const val HC_FOREGROUND_DEBOUNCE_MS = 15L * 60_000L
        const val KEEPALIVE_DELAY_MS = 45_000L
        const val FOREGROUND_RENEW_DEBOUNCE_MS = 5L * 60_000L
        const val UI_HOST_LINGER_MS = 3_000L
    }
}

/** Texty z kódu ([app.pulse4.domain.tr]) jdou stejným jazykem, jaký Android vybral pro `R.string`. */
internal fun android.content.Context.applyAppLanguage() {
    app.pulse4.domain.AppLanguage.english = getString(R.string.app_language) == "en"
}
