package app.pulse4.android.work

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.PowerManager
import android.os.SystemClock
import androidx.annotation.StringRes
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import app.pulse4.android.Pulse4App
import app.pulse4.android.R
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.reticulum.GatewayHealth
import app.pulse4.android.reticulum.GatewayHealthState
import app.pulse4.android.ui.MainActivity
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.ExchangeCadence
import app.pulse4.ui.LiveDeliveryPolicy
import app.pulse4.ui.LiveDeliveryState
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/**
 * Stopa „služba má běžet“, čitelná synchronně bez šifrované databáze. [BootReceiver] podle ní rozhoduje přímo
 * v `onReceive`, dokud platí výjimka Androidu pro start služby po startu telefonu; bez stopy se nespustí nic.
 */
internal class StartMarker(private val fileName: String) {
    private fun file(context: Context) = File(context.noBackupFilesDir, fileName)

    fun isSet(context: Context): Boolean = runCatchingCancellable { file(context).exists() }.getOrDefault(false)

    /** Kdy stopa vznikla; 0, když není. */
    fun setAt(context: Context): Long = runCatchingCancellable { file(context).lastModified() }.getOrDefault(0L)

    fun set(context: Context, on: Boolean) {
        runCatchingCancellable { if (on) file(context).createNewFile() else file(context).delete() }
            .onFailure { PLog.w("StartMarker", it) { "Cannot update the marker $fileName" } }
    }
}

/**
 * Stav volitelného „živého doručování“ (revize I-04 / G-08): jediná dlouho běžící služba aplikace. Ve výchozím stavu
 * je vypnutá; uživatel ji zapíná v Nastavení a kdykoli ji vypne z jejího oznámení.
 */
internal object LiveDelivery {
    /** Jednorázový převod ze staré trvalé služby už proběhl. */
    const val KEY_LEGACY_MIGRATED = "liveDelivery.legacyMigrated"

    /** [NOTICE_PENDING], dokud uživatel neviděl vysvětlení změny (jen ti, kdo starou službu opravdu využívali). */
    const val KEY_LEGACY_NOTICE = "liveDelivery.legacyNotice"
    const val NOTICE_PENDING = "pending"
    const val NOTICE_DONE = "done"

    private const val TAG = "LiveDelivery"
    private val marker = StartMarker("live-delivery.on")
    private const val LEGACY_CHANNEL_ID = "pulse4_background_sync_min"

    fun isMarked(context: Context): Boolean = marker.isSet(context)

    fun mark(context: Context, on: Boolean) = marker.set(context, on)

    private fun hasContacts(sl: ServiceLocator): Boolean = sl.db.contacts().allNow().isNotEmpty()

    /** Blokující čtení; volat mimo hlavní vlákno a až po `awaitStartupReady`. */
    fun state(sl: ServiceLocator): LiveDeliveryState = LiveDeliveryPolicy.state(
        enabled = sl.settings.liveDeliveryEnabled,
        manualNetwork = sl.settings.networkMode == NetworkMode.MANUAL,
        hasContacts = hasContacts(sl),
    )

    /** Průběžný stav: přepínač v Nastavení, režim sítě a to, zda je s kým si data vyměňovat. */
    fun stateFlow(sl: ServiceLocator): Flow<LiveDeliveryState> = combine(
        sl.settings.liveDeliveryEnabledFlow,
        sl.settings.networkModeFlow,
        sl.db.contacts().all().map { it.isNotEmpty() }.distinctUntilChanged(),
    ) { enabled, mode, hasContacts ->
        LiveDeliveryPolicy.state(enabled, mode == NetworkMode.MANUAL, hasContacts)
    }.distinctUntilChanged()

    /**
     * Přechod ze staré trvalé služby (`backgroundServiceEnabled`, výchozí zapnuto, start po zapnutí telefonu u všech).
     * Do živého doručování se nikdo nepřevádí automaticky: starý přepínač nebyl informovaným souhlasem se službou
     * s viditelným oznámením. Kdo má kontakty a službu si nevypnul, uvidí jednou vysvětlení s nabídkou zapnutí.
     */
    @Synchronized
    fun migrateLegacyOnce(context: Context, sl: ServiceLocator) {
        val settings = sl.settings
        if (settings.getRaw(KEY_LEGACY_MIGRATED) == "true") return
        val notice = LiveDeliveryPolicy.legacyNoticeNeeded(settings.legacyBackgroundServiceRaw, hasContacts(sl))
        if (notice && settings.getRaw(KEY_LEGACY_NOTICE) == null) settings.put(KEY_LEGACY_NOTICE, NOTICE_PENDING)
        settings.put(KEY_LEGACY_MIGRATED, "true")
        // Kanál tichého oznámení staré služby už nic nepoužívá; v nastavení systému by jen mátl.
        runCatchingCancellable {
            (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)
                ?.deleteNotificationChannel(LEGACY_CHANNEL_ID)
        }
        PLog.i(TAG) { "Legacy background service migrated; notice=$notice" }
    }
}

/** Viditelné oznámení služby živého doručování: stav spojení a tlačítko „Vypnout“. */
internal class LiveDeliveryNotifications(private val context: Context) {
    @Volatile private var lastText: String = ""

    fun ensureChannel() {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        // Viditelný kanál (ne IMPORTANCE_MIN): oznámení služby v popředí nemá být schované.
        val channel = NotificationChannel(
            CHANNEL_ID,
            context.getString(R.string.play_live_channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = context.getString(R.string.play_live_channel_description)
            setShowBadge(false)
        }
        runCatchingCancellable { nm.createNotificationChannel(channel) }
    }

    fun statusText(mode: NetworkMode, gw: GatewayHealth): String = when {
        mode == NetworkMode.LOCAL_ONLY -> context.getString(R.string.play_live_status_local)
        gw.state == GatewayHealthState.ONLINE -> context.getString(R.string.play_live_status_online, gw.host)
        gw.state == GatewayHealthState.UNREACHABLE -> context.getString(R.string.play_live_status_unreachable)
        else -> context.getString(R.string.play_live_status_running)
    }

    fun build(text: String): Notification {
        lastText = text
        return builder(R.string.play_live_notification_title, text)
            .setOngoing(true)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            // Oznámení má být vidět hned, ne až po odkladu, který Android 12+ dává krátkým službám.
            .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
            .addAction(0, context.getString(R.string.play_live_action_stop), LiveDeliveryReceiver.stopIntent(context))
            .build()
    }

    /** Společný základ: klepnutí otevře aplikaci, která službu sama obnoví. */
    private fun builder(@StringRes title: Int, text: String): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            context,
            0,
            Intent(context, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
            },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(context, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(title))
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(open)
    }

    /**
     * Nabídne obnovení služby, kterou Android ukončil a z pozadí ji nedovolí spustit. Tlačítko „Obnovit“ ji spustí bez
     * otevření aplikace: klepnutí na oznámení je akce uživatele, po které to Android povoluje.
     * @return `false`, když oznámení nejsou povolená; nabídka se pak zkusí příště.
     */
    fun offerResume(): Boolean {
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return false
        ensureChannel()
        val channelOn = nm.getNotificationChannel(CHANNEL_ID)?.importance != NotificationManager.IMPORTANCE_NONE
        if (!channelOn || !NotificationManagerCompat.from(context).areNotificationsEnabled()) return false
        val resume = PendingIntent.getForegroundService(
            context,
            0,
            Intent(context, PulseSyncService::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val offer = builder(R.string.play_live_ended_title, context.getString(R.string.play_live_ended_text))
            .setAutoCancel(true)
            .addAction(0, context.getString(R.string.play_live_action_resume), resume)
            .addAction(0, context.getString(R.string.play_live_action_stop), LiveDeliveryReceiver.stopIntent(context))
            .build()
        return runCatchingCancellable { nm.notify(OFFER_ID, offer) }.isSuccess
    }

    fun cancelOffer() = NotificationManagerCompat.from(context).cancel(OFFER_ID)

    /** Přepíše text běžícího oznámení; beze změny textu nedělá nic. */
    fun update(notificationId: Int, text: String) {
        if (text == lastText) return
        val nm = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        runCatchingCancellable { nm.notify(notificationId, build(text)) }
    }

    private companion object {
        const val CHANNEL_ID = "pulse4_live_delivery"
        const val OFFER_ID = 4115
    }
}

/**
 * Konec spánku telefonu (Doze) a rozsvícení displeje: časovače korutin ve spánku stojí, proto se plán smyčky
 * přepočítá hned a zmeškaný krok se provede bez čekání na další budík (G-09). Registruje se jen po dobu běhu služby.
 */
internal class WakePoker(private val context: Context) {
    private var receiver: BroadcastReceiver? = null

    @Synchronized
    fun register() {
        if (receiver != null) return
        val created = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent?) {
                ExchangeLoop.poke()
            }
        }
        val filter = IntentFilter().apply {
            addAction(PowerManager.ACTION_DEVICE_IDLE_MODE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
        }
        runCatchingCancellable {
            ContextCompat.registerReceiver(context, created, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
            receiver = created
        }.onFailure { PLog.w("WakePoker", it) { "Cannot register the wake receiver" } }
    }

    @Synchronized
    fun unregister() {
        receiver?.let { r -> runCatchingCancellable { context.unregisterReceiver(r) } }
        receiver = null
    }
}

/**
 * Budík živého doručování pro spánek telefonu (Doze): časovače korutin tam stojí, proto smyčku výměny jednou za
 * [ExchangeCadence.LIVE_DOZE_ALARM_MS] probudí nepřesný budík `setAndAllowWhileIdle`. Je to jediná kadence, kterou
 * aplikace ve spánku telefonu drží (G-09); nepotřebuje oprávnění k přesným budíkům.
 */
internal object LiveDeliveryAlarm {
    private const val REQUEST_CODE = 4111

    fun schedule(context: Context) {
        val appCtx = context.applicationContext
        runCatchingCancellable {
            val am = appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            am.setAndAllowWhileIdle(
                AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + ExchangeCadence.LIVE_DOZE_ALARM_MS,
                pendingIntent(appCtx),
            )
        }.onFailure { PLog.w("LiveDeliveryAlarm", it) { "Cannot schedule the live delivery alarm" } }
    }

    fun cancel(context: Context) {
        val appCtx = context.applicationContext
        runCatchingCancellable {
            (appCtx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager)?.cancel(pendingIntent(appCtx))
        }
    }

    private fun pendingIntent(appCtx: Context): PendingIntent = PendingIntent.getBroadcast(
        appCtx,
        REQUEST_CODE,
        Intent(appCtx, LiveDeliveryReceiver::class.java).setAction(LiveDeliveryReceiver.ACTION_DOZE_ALARM),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )
}

/** Neexportovaný přijímač: budík ve spánku telefonu a tlačítko „Vypnout“ v oznámení služby. */
class LiveDeliveryReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val appCtx = context.applicationContext
        when (intent?.action) {
            // Další budík jen dokud služba běží; po jejím konci řetěz sám skončí.
            ACTION_DOZE_ALARM -> if (ExchangeLoop.onDozeAlarm(appCtx)) LiveDeliveryAlarm.schedule(appCtx)
            ACTION_STOP -> turnOff(appCtx, goAsync())
        }
    }

    private fun turnOff(appCtx: Context, pending: PendingResult) {
        // Stopa hned, aby se služba nevrátila po restartu telefonu, i kdyby zápis nastavení nestihl doběhnout.
        LiveDelivery.mark(appCtx, on = false)
        LiveDeliveryRevival.forget(appCtx)
        CoroutineScope(Dispatchers.IO).launch {
            try {
                val services = (appCtx as Pulse4App).services
                if (services.awaitStartupReady()) {
                    runCatchingCancellable { services.settings.liveDeliveryEnabled = false }
                        .onFailure { PLog.w(TAG, it) { "Cannot store the live delivery switch" } }
                }
                // Služba změnu nastavení sleduje a ukončí se sama; syncState je pojistka.
                PulseSyncService.syncState(appCtx)
            } finally {
                pending.finish()
            }
        }
    }

    companion object {
        private const val TAG = "LiveDeliveryReceiver"
        const val ACTION_DOZE_ALARM = "app.pulse4.android.action.LIVE_DELIVERY_ALARM"
        const val ACTION_STOP = "app.pulse4.android.action.LIVE_DELIVERY_STOP"

        fun stopIntent(context: Context): PendingIntent = PendingIntent.getBroadcast(
            context,
            0,
            Intent(context, LiveDeliveryReceiver::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
