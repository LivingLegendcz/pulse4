package app.pulse4.android.notify

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import app.pulse4.android.R
import app.pulse4.android.data.Settings
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.IncomingRequestPlanner
import app.pulse4.ui.NotificationPlan
import app.pulse4.ui.RequestChannel
import app.pulse4.ui.RequestKind
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Systémová oznámení o žádostech, které čekají na uživatele (H2-03): žádost o spárování, rodinné propojení, souhlas
 * zákonného zástupce, pozvánka do kruhu, předání správy kruhu a cokoli, co sem zapojí jiná část aplikace.
 *
 * Dva způsoby použití:
 *  - zdroj ([registerSource]) vrací žádosti, které právě čekají; [reconcile] nové ohlásí a vyřízeným oznámení zruší;
 *  - přímé [notify] a [cancel] pro žádost, kterou zdroj nepokrývá.
 * Každá žádost se ohlásí jednou (pamatuje si to i po restartu). Oznámení nikdy nenese zdravotní údaje; na zamčené
 * obrazovce, která skrývá citlivý obsah, ukazuje jen obecný text bez jmen ([NotificationCompat.VISIBILITY_PRIVATE]
 * a veřejná verze).
 */
class IncomingRequestNotifier internal constructor(
    private val settings: Settings,
    private val poster: Poster,
) {
    constructor(context: Context, settings: Settings) : this(settings, AndroidPoster(context.applicationContext ?: context))

    /** Žádosti jednoho zdroje, které právě čekají (čte se mimo hlavní vlákno). */
    fun interface Source {
        fun waiting(): Collection<IncomingRequest>
    }

    /** Vystavení a zrušení oznámení; v testech náhrada bez Androidu. */
    interface Poster {
        /**
         * `false`, když systém oznámení nepřijme (chybí povolení, vypnutý kanál): žádost se ohlásí příště. [quiet]
         * oznámení ukáže bez zvuku a vibrace (další žádost téže dávky).
         */
        fun post(request: IncomingRequest, quiet: Boolean): Boolean

        fun cancel(tag: String)
    }

    private val sources = CopyOnWriteArrayList<Pair<Set<RequestKind>, Source>>()
    private val lock = Any()
    private val scheduled = AtomicBoolean(false)
    private val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "pulse4-request-notifier").apply { isDaemon = true } }

    /**
     * Zapojí zdroj čekajících žádostí druhů [kinds] (např. návrhy plánů: `setOf(RequestKind.PLAN_PROPOSAL)`). Zdroj
     * mluví za své druhy celé: oznámení žádosti těchto druhů, kterou zdroj už nevrací, se při srovnání zruší.
     */
    fun registerSource(kinds: Set<RequestKind>, source: Source) {
        sources += kinds to source
    }

    /** Ohlásí jednu žádost hned (pokud ještě nebyla ohlášená). */
    fun notify(request: IncomingRequest) = applyPlan { IncomingRequestPlanner.announce(request, it) }

    /** Žádost je vyřízená nebo odvolaná: její oznámení zmizí. */
    fun cancel(kind: RequestKind, key: String) = applyPlan { IncomingRequestPlanner.withdraw(kind, key, it) }

    /** Žádosti, které právě čekají, ze všech zdrojů (banner v aplikaci počítá z téhož). Volat mimo hlavní vlákno. */
    fun waiting(): List<IncomingRequest> = read().first

    /** Srovná oznámení se zdroji: nové žádosti ohlásí, vyřízeným oznámení zruší. Volat mimo hlavní vlákno. */
    fun reconcile() = synchronized(lock) {
        // Čtení i zápis pod jedním zámkem: starší čtení nesmí po novějším vrátit oznámení vyřízené žádosti.
        val (current, managed) = read()
        applyPlan { IncomingRequestPlanner.reconcile(current, managed, it) }
    }

    private fun read(): Pair<List<IncomingRequest>, Set<RequestKind>> {
        val current = ArrayList<IncomingRequest>()
        val managed = HashSet<RequestKind>()
        for ((kinds, source) in sources) {
            // Zdroj, který se nepodařilo přečíst, nic neruší: jeho druhy se tentokrát nesrovnávají.
            runCatchingCancellable { source.waiting() }
                .onSuccess { found -> current += found.filter { it.kind in kinds }; managed += kinds }
                .onFailure { e -> PLog.w(TAG, e) { "Request source failed" } }
        }
        return current to managed
    }

    /** [reconcile] na pozadí; několik podnětů za sebou se sloučí do jednoho srovnání. */
    fun reconcileSoon() {
        if (!scheduled.compareAndSet(false, true)) return
        executor.execute {
            scheduled.set(false)
            runCatchingCancellable { reconcile() }.onFailure { e -> PLog.w(TAG, e) { "Request notifications failed" } }
        }
    }

    private fun applyPlan(planFor: (List<String>) -> NotificationPlan) = synchronized(lock) {
        val shown = IncomingRequestPlanner.decode(settings.getRaw(KEY_SHOWN))
        val plan = planFor(shown)
        plan.cancel.forEach { tag -> runCatchingCancellable { poster.cancel(tag) } }
        // Jedna dávka (víc žádostí najednou, třeba po dni bez spojení) upozorní zvukem jen jednou.
        var alerted = false
        val failed = plan.post.filterNot { r ->
            runCatchingCancellable { poster.post(r, quiet = alerted) }.getOrDefault(false).also { if (it) alerted = true }
        }
        val next = IncomingRequestPlanner.notPosted(plan, failed)
        if (next != shown) settings.put(KEY_SHOWN, IncomingRequestPlanner.encode(next))
    }

    companion object {
        /** Ohlášené žádosti; jen v tomto telefonu (do zálohy nastavení nepatří). */
        const val KEY_SHOWN = "notify.requests.shown"
        private const val TAG = "RequestNotifier"
    }
}

/** Extra s cílovou obrazovkou, které čte `MainActivity.handleCallback` (jen cesty ze seznamu povolených). */
internal const val EXTRA_NAVIGATE_TO = "navigate_to"

/**
 * Vstup do hlavní aktivity jen pro vlastní oznámení (`activity-alias` v manifestu, neexportovaný). Hlavní aktivita je
 * exportovaná (spouštěč, USB), takže [EXTRA_NAVIGATE_TO] by jí jinak mohla podstrčit kterákoli aplikace v telefonu;
 * neexportovaný vstup spustí jen aplikace sama (i přes `PendingIntent` v oznámení) a jen z něj se cíl čte.
 */
internal const val REQUEST_NOTIFICATION_ENTRY = "app.pulse4.android.ui.RequestNotificationEntry"

/** Oznámení v Androidu: tři kanály, soukromá verze s jménem a veřejná bez něj, klepnutí otevře žádost. */
internal class AndroidPoster(private val context: Context) : IncomingRequestNotifier.Poster {
    private val channelsReady = AtomicBoolean(false)

    override fun post(request: IncomingRequest, quiet: Boolean): Boolean {
        val channelId = channelId(request.kind.channel)
        val nm = (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.takeIf { canPost(it, channelId) }
        nm?.notify(request.tag, NOTIFICATION_ID, build(request, channelId, quiet))
        return nm != null
    }

    /** Bez povolení k oznámením (Android 13+) nebo s vypnutým kanálem systém nic neukáže: žádost počká. */
    private fun canPost(nm: NotificationManager, channelId: String): Boolean {
        ensureChannels(nm)
        val channelOn = nm.getNotificationChannel(channelId)?.importance != NotificationManager.IMPORTANCE_NONE
        return channelOn && NotificationManagerCompat.from(context).areNotificationsEnabled()
    }

    override fun cancel(tag: String) {
        (context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager)?.cancel(tag, NOTIFICATION_ID)
    }

    private fun build(request: IncomingRequest, channelId: String, quiet: Boolean): android.app.Notification {
        val (title, text) = texts(request)
        val publicVersion = NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(context.getString(R.string.notify_request_public_title))
            .setContentText(context.getString(R.string.notify_request_public_text))
            .build()
        return NotificationCompat.Builder(context, channelId)
            .setSmallIcon(R.drawable.ic_launcher_monochrome)
            .setContentTitle(title)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setCategory(NotificationCompat.CATEGORY_SOCIAL)
            .setPriority(NotificationCompat.PRIORITY_DEFAULT)
            .setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(publicVersion)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .setSilent(quiet)
            .setContentIntent(openIntent(request))
            .build()
    }

    private fun texts(r: IncomingRequest): Pair<String, String> {
        val from = r.from?.takeIf { it.isNotBlank() } ?: context.getString(R.string.notify_request_someone)
        val subject = r.subject?.takeIf { it.isNotBlank() }.orEmpty()
        return when (r.kind) {
            RequestKind.PAIRING ->
                context.getString(R.string.notify_pairing_title) to context.getString(R.string.notify_pairing_text, from)
            RequestKind.FAMILY_LINK ->
                context.getString(R.string.notify_family_link_title) to context.getString(R.string.notify_family_link_text, from)
            RequestKind.GUARDIAN_CONSENT ->
                context.getString(R.string.notify_guardian_consent_title) to context.getString(R.string.notify_guardian_consent_text, from)
            RequestKind.CIRCLE_INVITATION ->
                context.getString(R.string.notify_circle_invitation_title) to context.getString(R.string.notify_circle_invitation_text, subject)
            RequestKind.CIRCLE_MEMBER ->
                context.getString(R.string.notify_circle_member_title) to context.getString(R.string.notify_circle_member_text, from, subject)
            RequestKind.ADMIN_HANDOVER ->
                context.getString(R.string.notify_admin_handover_title) to context.getString(R.string.notify_admin_handover_text, from, subject)
            RequestKind.PLAN_PROPOSAL ->
                context.getString(R.string.notify_plan_proposal_title) to context.getString(R.string.notify_plan_proposal_text, from, subject)
        }
    }

    /**
     * Klepnutí otevře obrazovku žádosti přes neexportovaný vstup [REQUEST_NOTIFICATION_ENTRY]. Oznámení se stejným
     * cílem sdílejí jeden `PendingIntent` (liší se jen cílem, proto je číslo požadavku odvozené z něj).
     */
    private fun openIntent(r: IncomingRequest): PendingIntent = PendingIntent.getActivity(
        context,
        r.kind.route.hashCode(),
        Intent()
            .setComponent(ComponentName(context, REQUEST_NOTIFICATION_ENTRY))
            .putExtra(EXTRA_NAVIGATE_TO, r.kind.route)
            .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
    )

    private fun ensureChannels(nm: NotificationManager) {
        if (!channelsReady.compareAndSet(false, true)) return
        RequestChannel.entries.forEach { ch ->
            val (name, description) = when (ch) {
                RequestChannel.FAMILY -> R.string.notify_channel_family to R.string.notify_channel_family_description
                RequestChannel.CONTACTS -> R.string.notify_channel_contacts to R.string.notify_channel_contacts_description
                RequestChannel.CIRCLES -> R.string.notify_channel_circles to R.string.notify_channel_circles_description
            }
            val channel = NotificationChannel(channelId(ch), context.getString(name), NotificationManager.IMPORTANCE_DEFAULT).apply {
                this.description = context.getString(description)
                lockscreenVisibility = android.app.Notification.VISIBILITY_PRIVATE
            }
            runCatchingCancellable { nm.createNotificationChannel(channel) }
        }
    }

    private companion object {
        const val NOTIFICATION_ID = 4_100

        fun channelId(ch: RequestChannel): String = "pulse4_requests_" + ch.name.lowercase()
    }
}
