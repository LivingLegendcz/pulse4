package app.pulse4.android.work

import android.app.Notification
import android.app.NotificationManager
import android.content.Context
import android.os.Bundle
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.pulse4.android.Pulse4App
import app.pulse4.android.di.WatchCompanion
import app.pulse4.android.di.WithingsWatchCompanion
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.garmin.ble.WatchCategory
import app.pulse4.garmin.ble.WatchNotification
import app.pulse4.withings.watch.WithingsNotice
import app.pulse4.withings.watch.WithingsNoticeKind
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Předává upozornění vybraných aplikací na hodinky přes [WatchCompanion] (Garmin) a [WithingsWatchCompanion]. Android službu spustí, až když uživatel
 * přístup sám povolí v nastavení telefonu. Obsah se nikam neukládá, nezapisuje do logu ani neposílá jinam než do hodinek.
 */
class PhoneNotificationService : NotificationListenerService() {
    /** Jedna úloha po druhé, aby zrušení nepředběhlo upozornění, které ruší. */
    @OptIn(ExperimentalCoroutinesApi::class)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO.limitedParallelism(1))

    override fun onListenerConnected() {
        connected = this
    }

    override fun onListenerDisconnected() {
        connected = null
    }

    override fun onDestroy() {
        connected = null
        scope.cancel()
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification, rankingMap: RankingMap) {
        val ranking = Ranking()
        // Co telefon sám přijal potichu nebo skryl režim Nerušit, nemá rušit ani na ruce.
        val alerts = rankingMap.getRanking(sbn.key, ranking) && ranking.matchesInterruptionFilter() && ranking.importance >= NotificationManager.IMPORTANCE_DEFAULT
        val notice by lazy { PhoneNotifications.read(sbn, appName(sbn.packageName)) }
        if (alerts) forward(sbn, { PhoneNotifications.toWatch(notice)?.let(it::notify) }) { watch ->
            PhoneNotifications.toWithings(notice)?.let { watch.notify(it, sbn.notification.smallIcon) } ?: watch.notices.remove(sbn.key)
        }
    }

    override fun onNotificationRemoved(sbn: StatusBarNotification) = forward(sbn, { it.services.remove(PhoneNotifications.id(sbn.key)) }) { it.notices.remove(sbn.key) }

    private fun forward(sbn: StatusBarNotification, garmin: (WatchCompanion) -> Unit, withings: (WithingsWatchCompanion) -> Unit) {
        if (sbn.packageName == packageName) return
        scope.launch {
            val sl = (application as Pulse4App).services
            if (!sl.awaitStartupReady()) return@launch
            val companion = sl.garminDirect.companion
            if (companion.linkWanted && sbn.packageName in companion.notifiedApps) garmin(companion)
            val other = sl.withingsWatch.companion
            if (other.enabled && sbn.packageName in other.notifiedApps) withings(other)
        }
    }

    private fun appName(pkg: String): String =
        runCatchingCancellable { packageManager.getApplicationLabel(packageManager.getApplicationInfo(pkg, 0)).toString() }.getOrDefault("")

    companion object {
        private const val TAG = "PhoneNotifications"

        @Volatile private var connected: PhoneNotificationService? = null

        fun granted(context: Context): Boolean = context.packageName in NotificationManagerCompat.getEnabledListenerPackages(context)

        /** Uživatel upozornění smazal na hodinkách: smazat i v telefonu. */
        fun dismiss(id: Long) {
            val service = connected ?: return
            runCatchingCancellable {
                service.activeNotifications.firstOrNull { PhoneNotifications.id(it.key) == id }?.let { service.cancelNotification(it.key) }
            }.onFailure { PLog.w(TAG, it) { "cannot dismiss" } }
        }
    }
}

/** Co z upozornění telefonu rozhoduje o tom, jestli a jak ho ukázat na hodinkách. */
internal data class PhoneNotice(
    val key: String,
    val pkg: String,
    val app: String,
    val timeMs: Long,
    val title: String,
    /** Texty podle přednosti; použije se první neprázdný. */
    val texts: List<String>,
    val category: String? = null,
    val ongoing: Boolean = false,
    val progress: Boolean = false,
    /** Souhrn skupiny (jednotlivá upozornění chodí zvlášť) nebo jen pro telefon. */
    val phoneOnly: Boolean = false,
    /** Hovor právě zvoní; přijatý nebo odchozí má stejnou kategorii. */
    val ringing: Boolean = false,
)

/** Převod upozornění telefonu na upozornění hodinek. */
internal object PhoneNotifications {
    private const val ID_MASK = 0x7FFF_FFFFL
    private const val MAX_TEXT = 2_000

    /** Průběhy, přehrávače a stálá oznámení na hodinky nepatří. */
    private val SKIPPED = setOf(
        NotificationCompat.CATEGORY_TRANSPORT, NotificationCompat.CATEGORY_PROGRESS, NotificationCompat.CATEGORY_SERVICE, NotificationCompat.CATEGORY_SYSTEM,
    )

    private val CATEGORIES = mapOf(
        NotificationCompat.CATEGORY_MESSAGE to WatchCategory.MESSAGE,
        NotificationCompat.CATEGORY_EMAIL to WatchCategory.EMAIL,
        NotificationCompat.CATEGORY_SOCIAL to WatchCategory.SOCIAL,
        NotificationCompat.CATEGORY_MISSED_CALL to WatchCategory.MISSED_CALL,
        NotificationCompat.CATEGORY_EVENT to WatchCategory.SCHEDULE,
        NotificationCompat.CATEGORY_REMINDER to WatchCategory.SCHEDULE,
    )

    /** Číslo, pod kterým hodinky upozornění znají; stejné i po restartu aplikace. */
    fun id(key: String): Long = key.hashCode().toLong() and ID_MASK

    /** `null` = tohle upozornění na hodinky neposílat. Zvonící hovor se hlásí jako stálý, na hodinky ale patří. */
    fun toWatch(n: PhoneNotice): WatchNotification? {
        val background = n.category != NotificationCompat.CATEGORY_CALL && (n.ongoing || n.progress || n.category in SKIPPED)
        val text = n.texts.firstOrNull { it.isNotBlank() }.orEmpty().take(MAX_TEXT)
        if (background || n.phoneOnly || n.title.isBlank() && text.isBlank()) return null
        return WatchNotification(id(n.key), n.pkg, n.title.ifBlank { n.app }, text, n.timeMs, n.app, CATEGORIES[n.category] ?: WatchCategory.OTHER)
    }

    /** Totéž pro hodinky Withings. Ty u hovoru vyzvánějí, dokud upozornění trvá, proto jen než ho někdo přijme. */
    fun toWithings(n: PhoneNotice): WithingsNotice? {
        val call = n.category == NotificationCompat.CATEGORY_CALL
        val same = toWatch(n)?.takeIf { !call || n.ringing } ?: return null
        val kind = when (same.category) {
            WatchCategory.MISSED_CALL -> WithingsNoticeKind.MISSED_CALL
            WatchCategory.SOCIAL, WatchCategory.MESSAGE -> WithingsNoticeKind.MESSAGE
            WatchCategory.SCHEDULE -> WithingsNoticeKind.SCHEDULE
            WatchCategory.EMAIL -> WithingsNoticeKind.EMAIL
            WatchCategory.OTHER -> if (call) WithingsNoticeKind.RINGING else WithingsNoticeKind.OTHER
        }
        return WithingsNotice(n.key, WithingsWatchCompanion.appId(n.pkg), n.app, same.title, same.text, n.timeMs, kind)
    }

    fun read(sbn: StatusBarNotification, app: String): PhoneNotice {
        val n = sbn.notification
        val extras = n.extras ?: Bundle.EMPTY
        val message = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)?.messages?.lastOrNull()
        val sender = message?.person?.name?.takeIf { extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION) }?.let { "$it: " }.orEmpty()
        return PhoneNotice(
            key = sbn.key, pkg = sbn.packageName, app = app, timeMs = sbn.postTime, title = extras.text(Notification.EXTRA_TITLE),
            texts = listOf(
                message?.text?.let { sender + it }.orEmpty(),
                extras.text(Notification.EXTRA_BIG_TEXT),
                extras.getCharSequenceArray(Notification.EXTRA_TEXT_LINES)?.joinToString("\n").orEmpty(),
                extras.text(Notification.EXTRA_TEXT),
            ),
            category = n.category,
            ongoing = sbn.isOngoing,
            progress = extras.getInt(Notification.EXTRA_PROGRESS_MAX) > 0,
            phoneOnly = n.flags and (Notification.FLAG_GROUP_SUMMARY or Notification.FLAG_LOCAL_ONLY) != 0,
            // Starší telefony druh hovoru neuvádějí, příchozí ale zobrazují přes celý displej.
            ringing = extras.getInt(NotificationCompat.EXTRA_CALL_TYPE, if (n.fullScreenIntent != null) NotificationCompat.CallStyle.CALL_TYPE_INCOMING else 0) ==
                NotificationCompat.CallStyle.CALL_TYPE_INCOMING,
        )
    }

    private fun Bundle.text(key: String) = getCharSequence(key)?.toString().orEmpty()
}
