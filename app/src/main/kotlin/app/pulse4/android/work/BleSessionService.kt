package app.pulse4.android.work

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import app.pulse4.android.di.BondedWatchCandidate
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.android.ui.MainActivity
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Spojení s vlastním zařízením přes Bluetooth, které uživatel sám spustil a které má doběhnout, i když mezitím
 * zhasne displej nebo odejde z obrazovky: ruční synchronizace hodinek a ranní měření HRV s hrudním pásem.
 *
 * Po dobu takového spojení běží [BleSessionService] jako služba v popředí typu `connectedDevice` s viditelným
 * oznámením (revize I-04). Periodická synchronizace hodinek na pozadí ([GarminBleSyncWorker]) službu nepotřebuje
 * a ani ji z pozadí spustit nesmí.
 *
 * Trvalejší je jen [Kind.WATCH_LISTEN]: průběžné čtení vedle Garmin Connect nebo stálé spojení bez něj, které si uživatel zapíná na kartě
 * hodinek a vypíná tam nebo tlačítkem v oznámení, a stejně tak [Kind.WITHINGS_LINK]: upozornění z telefonu pro hodinky
 * Withings. Procesor nedrží, probouzí ho až data z hodinek.
 */
internal object BleSessions {
    enum class Kind { WATCH_SYNC, WATCH_UPLOAD, MORNING_HRV, BREATHING, HR_RECOVERY, WATCH_LISTEN, WITHINGS_LINK }

    /** Spojení, která běží trvale a procesor nedrží. */
    val PERMANENT = setOf(Kind.WATCH_LISTEN, Kind.WITHINGS_LINK)

    private const val TAG = "BleSessions"
    private val lock = Any()
    private val active = MutableStateFlow<Set<Kind>>(emptySet())
    private val cancelHandlers = HashMap<Kind, () -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchSync: Deferred<String>? = null
    private var listening: Job? = null

    /** Stopa zapnutého čtení vedle Garmin Connect pro start po zapnutí telefonu. */
    val listenMarker = StartMarker("garmin-listen.on")

    /**
     * Zkušební tichý režim: průběžné čtení běží bez služby a oznámení, proces drží Android přes [QuietWatchService],
     * dokud jsou hodinky připojené. Stopa v souboru, protože o službě se rozhoduje dřív, než se otevře úložiště.
     */
    val quietMarker = StartMarker("garmin-quiet.on")

    val activeKinds: StateFlow<Set<Kind>> get() = active

    /**
     * Ohlásí začátek spojení. Volat z popředí (na akci uživatele) nebo po startu telefonu: jinak start služby z pozadí
     * Android nedovolí.
     * [onCancel] se zavolá na hlavním vlákně, když uživatel spojení ukončí z oznámení.
     */
    fun begin(context: Context, kind: Kind, onCancel: () -> Unit) {
        val appCtx = context.applicationContext
        synchronized(lock) { cancelHandlers[kind] = onCancel }
        active.update { it + kind }
        runCatchingCancellable {
            ContextCompat.startForegroundService(appCtx, Intent(appCtx, BleSessionService::class.java))
        }.onFailure { PLog.w(TAG, it) { "BLE session service cannot start; the session runs without it" } }
    }

    /** Konec spojení; služba se ukončí sama, jakmile žádné neběží. */
    fun end(kind: Kind) {
        synchronized(lock) { cancelHandlers.remove(kind) }
        active.update { it - kind }
    }

    /** Tlačítko „Ukončit“ v oznámení: ukončí to, co oznámení ukazuje. Průběžné čtení až tehdy, když nic jiného neběží. */
    fun cancelShown() {
        val shown = active.value.let { kinds -> (kinds - PERMANENT).ifEmpty { kinds } }
        val handlers = synchronized(lock) { shown.mapNotNull(cancelHandlers::get) }
        handlers.forEach { h -> runCatchingCancellable { h() } }
    }

    /**
     * Zapne průběžné čtení vedle Garmin Connect, nebo jen obnoví jeho službu, když už běží. Služba se ohlásí hned
     * (po startu telefonu na to Android dává jen chvíli); nastavení a souhlasy ověří až úloha po otevření úložiště.
     */
    fun startListening(context: Context) {
        val appCtx = context.applicationContext
        var fresh = false
        val job = synchronized(lock) {
            listening?.takeIf { !it.isCompleted } ?: scope.launch(start = CoroutineStart.LAZY) {
                val sl = (appCtx as Pulse4App).services
                if (!sl.awaitStartupReady()) return@launch
                listenMarker.set(appCtx, sl.garminDirect.listening)
                // Přidružení mohl uživatel mezitím zrušit v nastavení telefonu: pak zpět ke službě.
                if (quietMarker.isSet(appCtx)) PLog.i(TAG) { "quiet mode: ${setQuiet(appCtx, sl.garminDirect.address, on = true)}" }
                with(sl.garminDirect) { if (coexistenceMode) listener.run() else companion.run() }
            }.also {
                listening = it
                fresh = true
            }
        }
        if (!quietMarker.isSet(appCtx)) begin(appCtx, Kind.WATCH_LISTEN) { stopListening(appCtx) }
        if (!fresh) return
        // Vypnutí a hned nové zapnutí: konec staré úlohy nesmí ukončit službu nové.
        job.invokeOnCompletion { if (synchronized(lock) { listening == null || listening === job }) end(Kind.WATCH_LISTEN) }
        job.start()
    }

    private val withingsMarker = StartMarker("withings-link.on")
    private var withings: Job? = null

    /** Po startu telefonu, aktualizaci a návratu procesu obnoví, co má uživatel zapnuté. */
    fun resume(context: Context) {
        if (listenMarker.isSet(context)) startListening(context)
        if (withingsMarker.isSet(context)) startWithings(context)
    }

    /** Stálé spojení s hodinkami Withings kvůli upozorněním; totéž co [startListening], bez tichého režimu. */
    fun startWithings(context: Context) {
        val appCtx = context.applicationContext
        withingsMarker.set(appCtx, on = true)
        val job = synchronized(lock) {
            withings?.takeIf { !it.isCompleted } ?: scope.launch(start = CoroutineStart.LAZY) {
                val sl = (appCtx as Pulse4App).services
                if (sl.awaitStartupReady()) sl.withingsWatch.companion.run()
            }.also { fresh ->
                withings = fresh
                fresh.invokeOnCompletion { if (synchronized(lock) { withings == null || withings === fresh }) end(Kind.WITHINGS_LINK) }
            }
        }
        begin(appCtx, Kind.WITHINGS_LINK) { scope.launch { (appCtx as Pulse4App).services.withingsWatch.companion.enable(on = false) } }
        job.start()
    }

    /** Volá [app.pulse4.android.di.WithingsWatchCompanion.enable], které si vypnutí i zapamatuje. */
    fun stopWithings(context: Context) {
        withingsMarker.set(context.applicationContext, on = false)
        synchronized(lock) { withings.also { withings = null } }?.cancel()
    }

    /**
     * Přepne běžící čtení mezi službou s oznámením a tichým režimem, bez přerušení spojení s hodinkami. Služba skončí,
     * až když Android opravdu hlídá přítomnost hodinek [address]. @return běží teď tichý režim?
     */
    fun setQuiet(context: Context, address: String?, on: Boolean): Boolean {
        val appCtx = context.applicationContext
        val quiet = on && CompanionPairing.observePresence(appCtx, address, on = true)
        quietMarker.set(appCtx, quiet)
        if (!quiet) stopQuietService(appCtx)
        if (quiet) end(Kind.WATCH_LISTEN) else if (listenMarker.isSet(appCtx)) startListening(appCtx)
        return quiet
    }

    /**
     * Zapne průběžné čtení rovnou v tichém režimu. Když to telefon nedovolí, vrátí vše, jak bylo.
     * [added] jsou hodinky vybrané teprve teď: uloží se a po neúspěchu zase odeberou.
     * @return běží teď tichý režim? Volat mimo hlavní vlákno.
     */
    suspend fun startQuiet(context: Context, added: BondedWatchCandidate? = null): Boolean {
        val garmin = (context.applicationContext as Pulse4App).services.garminDirect
        added?.let {
            garmin.rememberBonded(it.address, it.name)
            garmin.listening = false
        }
        val wasListening = garmin.listening
        garmin.listening = true
        startListening(context)
        listenMarker.set(context, on = true)
        val quiet = setQuiet(context, garmin.address, on = true)
        if (!quiet && !wasListening) stopListening(context).join()
        if (!quiet && added != null) garmin.forget()
        return quiet
    }

    /** Má čtení právě teď běžet v tichém režimu? Čitelné hned, bez úložiště. */
    fun quietWanted(context: Context): Boolean = quietMarker.isSet(context) && listenMarker.isSet(context)

    /**
     * Pojistka z periodické úlohy: tichý režim má běžet, ale jeho služba ne (telefon ukončil proces a nevrátil ho).
     * Nové přihlášení k hlídání přítomnosti ji hned připojí, pokud jsou hodinky připojené; jinak až se připojí.
     */
    fun reviveQuiet(context: Context, address: String?) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || !quietWanted(context) || QuietWatchService.alive) return
        CompanionPairing.observePresence(context, address, on = false)
        PLog.i(TAG) { "quiet mode: service was gone, observing again: ${CompanionPairing.observePresence(context, address, on = true)}" }
    }

    private fun stopQuietService(context: Context) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) runCatchingCancellable { QuietWatchService.stop(context) }
    }

    /** Vypne průběžné čtení natrvalo (dokud ho uživatel znovu nezapne). */
    fun stopListening(context: Context): Job {
        val appCtx = context.applicationContext
        listenMarker.set(appCtx, on = false)
        stopQuietService(appCtx)
        val job = synchronized(lock) { listening.also { listening = null } }
        return scope.launch {
            runCatchingCancellable {
                val garmin = (appCtx as Pulse4App).services.garminDirect
                garmin.listening = false
                CompanionPairing.observePresence(appCtx, garmin.address, on = false)
            }.onFailure { PLog.w(TAG, it) { "Cannot store the watch listening switch" } }
            job?.cancel()
        }
    }

    /**
     * Přepne hodinky mezi čtením vedle Garmin Connect (zapne se hned) a samostatným režimem, kde trvalé spojení
     * zapíná uživatel zvlášť. Čeká na konec dosavadního spojení, aby se s novým nepotkalo.
     */
    suspend fun switchMode(context: Context, coexistence: Boolean) {
        val appCtx = context.applicationContext
        synchronized(lock) { listening.also { listening = null } }?.cancelAndJoin()
        val garmin = (appCtx as Pulse4App).services.garminDirect
        garmin.coexistenceMode = coexistence
        if (!coexistence) {
            stopListening(appCtx)
            return
        }
        garmin.listening = true
        startListening(appCtx)
    }

    /**
     * Ruční synchronizace hodinek. Běží v rozsahu aplikace pod službou v popředí, takže ji nezruší odchod
     * z obrazovky; volající jen čeká na výsledek (ten se stejně ukládá a karta ho ukáže i později).
     * Souběžné volání se připojí k běžící synchronizaci.
     */
    suspend fun runWatchSync(context: Context): String {
        val appCtx = context.applicationContext
        var fresh = false
        val job = synchronized(lock) {
            watchSync?.takeIf { !it.isCompleted } ?: scope.async(start = CoroutineStart.LAZY) {
                (appCtx as Pulse4App).services.garminDirect.sync()
            }.also {
                watchSync = it
                fresh = true
            }
        }
        if (fresh) {
            // Pořadí je důležité: nejdřív ohlásit spojení, pak teprve spustit; konec se ohlásí i při zrušení před startem.
            begin(appCtx, Kind.WATCH_SYNC) { job.cancel() }
            job.invokeOnCompletion { end(Kind.WATCH_SYNC) }
            job.start()
        }
        return try {
            job.await()
        } catch (e: CancellationException) {
            // Zrušení volajícího (odchod z obrazovky) se šíří dál; zrušení z oznámení je běžný výsledek.
            currentCoroutineContext().ensureActive()
            PLog.i(TAG) { "Watch sync cancelled from the notification: ${e.message}" }
            appCtx.getString(R.string.play_ble_session_cancelled)
        }
    }

    /** Zápis do hodinek na přání uživatele: doběhne i po odchodu z obrazovky. Ukončení z oznámení je chyba, ne zrušení. */
    suspend fun runWatchUpload(context: Context, work: suspend () -> Unit) {
        val appCtx = context.applicationContext
        val job = scope.async(start = CoroutineStart.LAZY) { work() }
        begin(appCtx, Kind.WATCH_UPLOAD) { job.cancel() }
        job.invokeOnCompletion { end(Kind.WATCH_UPLOAD) }
        try {
            job.await()
        } catch (@Suppress("SwallowedException") e: CancellationException) {
            currentCoroutineContext().ensureActive()
            // Vypršení je také zrušení, ale má vlastní vysvětlení.
            throw e as? TimeoutCancellationException ?: BleException(appCtx.getString(R.string.play_ble_session_cancelled))
        }
    }
}

/** Hostitel pro [BleSessions]: drží proces v popředí jen po dobu běžícího spojení se zařízením. */
class BleSessionService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchJob: Job? = null

    /** Počet přijatých požadavků na start; čte a mění se jen na hlavním vlákně. */
    private var startGeneration = 0

    private val wakeLock = BoundedWakeLock(WAKELOCK_TAG)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Android službu po ukončení procesu vrátil: průběžné čtení se rozběhne znovu, pokud ho uživatel má zapnuté.
        if (intent == null) BleSessions.resume(this)
        if (intent?.action == ACTION_CANCEL) {
            // Běžící spojení se ukončí a služba pak skončí sama přes sledování níže.
            BleSessions.cancelShown()
            if (watchJob?.isActive != true) stopSelf()
        } else if (promote()) {
            startGeneration++
            if (watchJob?.isActive != true) launchWatch()
        }
        return if (BleSessions.activeKinds.value.any { it in BleSessions.PERMANENT }) START_STICKY else START_NOT_STICKY
    }

    /** Vždy nejdřív do popředí: po startForegroundService to Android vyžaduje do několika sekund. */
    private fun promote(): Boolean = try {
        ensureChannel()
        val notif = buildNotification(BleSessions.activeKinds.value)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
        } else {
            startForeground(NOTIFICATION_ID, notif)
        }
        true
    } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
        // Chybí oprávnění k Bluetooth nebo start z pozadí: spojení poběží bez služby, jako dřív.
        PLog.w(TAG, e) { "startForeground not allowed for the BLE session" }
        stopSelf()
        false
    }

    private fun launchWatch() {
        val generation = startGeneration
        watchJob = scope.launch {
            BleSessions.activeKinds.takeWhile { it.isNotEmpty() }.collect { kinds ->
                // Přenos souborů z hodinek i měření tepu po tepu potřebují běžící procesor i se zhasnutým displejem.
                if (BleSessions.PERMANENT.containsAll(kinds)) wakeLock.release() else wakeLock.hold(applicationContext, MAX_SESSION_WAKELOCK_MS)
                updateNotification(kinds)
            }
            // O ukončení se rozhoduje na hlavním vlákně jako v onStartCommand: nový start mezitím službu udrží.
            withContext(Dispatchers.Main.immediate) {
                if (generation != startGeneration) {
                    launchWatch()
                } else {
                    wakeLock.release()
                    runCatchingCancellable { stopForeground(STOP_FOREGROUND_REMOVE) }
                    stopSelf()
                }
            }
        }
    }

    override fun onDestroy() {
        wakeLock.release()
        watchJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    private fun updateNotification(kinds: Set<BleSessions.Kind>) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatchingCancellable { nm.notify(NOTIFICATION_ID, buildNotification(kinds)) }
    }

    private fun buildNotification(kinds: Set<BleSessions.Kind>): Notification {
        val text = when {
            BleSessions.Kind.MORNING_HRV in kinds -> getString(R.string.play_ble_session_hrv)
            BleSessions.Kind.HR_RECOVERY in kinds -> getString(R.string.play_ble_session_hr_recovery)
            BleSessions.Kind.BREATHING in kinds -> getString(R.string.play_ble_session_breathing)
            BleSessions.Kind.WATCH_UPLOAD in kinds -> getString(R.string.play_ble_session_upload)
            kinds == setOf(BleSessions.Kind.WITHINGS_LINK) -> getString(R.string.play_ble_session_notices)
            BleSessions.PERMANENT.containsAll(kinds) -> getString(R.string.play_ble_session_listen)
            else -> getString(R.string.play_ble_session_watch)
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val cancel = PendingIntent.getService(
            this,
            0,
            Intent(this, BleSessionService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(getString(R.string.play_ble_session_title))
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .setContentIntent(open)
            .addAction(0, getString(R.string.play_ble_session_action_cancel), cancel)
            .build()
    }

    private fun ensureChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.play_ble_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = getString(R.string.play_ble_channel_description)
            setShowBadge(false)
        }
        nm.createNotificationChannel(channel)
    }

    private companion object {
        const val TAG = "BleSessionService"
        const val CHANNEL_ID = "pulse4_ble_session"
        const val NOTIFICATION_ID = 4112
        const val ACTION_CANCEL = "app.pulse4.android.action.BLE_SESSION_CANCEL"
        const val WAKELOCK_TAG = "pulse4:ble-session"
        const val MAX_SESSION_WAKELOCK_MS = 30L * 60_000L
    }
}
