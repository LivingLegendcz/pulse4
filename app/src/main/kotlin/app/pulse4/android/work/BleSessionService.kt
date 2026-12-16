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
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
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
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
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
 */
internal object BleSessions {
    enum class Kind { WATCH_SYNC, MORNING_HRV }

    private const val TAG = "BleSessions"
    private val lock = Any()
    private val active = MutableStateFlow<Set<Kind>>(emptySet())
    private val cancelHandlers = HashMap<Kind, () -> Unit>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var watchSync: Deferred<String>? = null

    val activeKinds: StateFlow<Set<Kind>> get() = active

    /**
     * Ohlásí začátek spojení. Volat jen z popředí (na akci uživatele): start služby z pozadí Android nedovolí.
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

    /** Tlačítko „Ukončit“ v oznámení. */
    fun cancelAll() {
        val handlers = synchronized(lock) { cancelHandlers.values.toList() }
        handlers.forEach { h -> runCatchingCancellable { h() } }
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
        if (intent?.action == ACTION_CANCEL) {
            // Běžící spojení se ukončí a služba pak skončí sama přes sledování níže.
            BleSessions.cancelAll()
            if (watchJob?.isActive != true) stopSelf()
        } else if (promote()) {
            startGeneration++
            if (watchJob?.isActive != true) launchWatch()
        }
        return START_NOT_STICKY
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
        // Přenos souborů z hodinek i měření tepu po tepu potřebují běžící procesor i se zhasnutým displejem.
        wakeLock.hold(applicationContext, MAX_SESSION_WAKELOCK_MS)
        watchJob = scope.launch {
            BleSessions.activeKinds.takeWhile { it.isNotEmpty() }.collect { kinds -> updateNotification(kinds) }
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
