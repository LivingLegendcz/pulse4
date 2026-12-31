package app.pulse4.android.reticulum

import java.util.concurrent.CompletableFuture
import kotlinx.coroutines.Job

/** Výsledek zkoušky schránky ([ReticulumBridge.checkMailbox]). */
enum class MailboxCheck { WORKS, NO_SERVER, SILENT, REFUSES, NO_ACCESS, NOT_RETURNED }

/**
 * Stav jedné schránky (LXMF propagation uzlu): link, údaje z jejího announce, omezení a rozdělané přenosy.
 * Schránek může být víc najednou: vlastní (odkud se vyzvedává) a schránky kontaktů (kam se jim ukládá), takže
 * porucha nebo zavření jedné nesmí zrušit přenos do jiné.
 */
internal class MailboxSession(val hash: String) {
    val linkLock = Any()

    @Volatile
    var link: RnsLinkSession? = null

    @Volatile
    var connecting = false

    /** C-06: do kdy smí rozdělaný link čekat na LRPROOF (podle počtu hopů, jako RNS.Link). */
    @Volatile
    var establishDeadlineMs = 0L

    /** C-06: po marném pokusu o link nebo cestu se do této doby nezkouší znovu (další položky pumpu nečekají). */
    @Volatile
    var retryAtMs = 0L

    /** Počet hopů z posledního ověřeného announce (bajt hops, jak přišel od brány). */
    @Volatile
    var hops = 1

    /** Kdy naposledy někdo link skutečně použil (deposit / vyzvednutí / přenos resource). */
    @Volatile
    var linkLastUseMs = 0L

    @Volatile
    var keepaliveJob: Job? = null

    /** Limity a cena stampu z posledního ověřeného announce. */
    @Volatile
    var info: LxmfPropagationNodeInfo? = null

    /** Dokdy se na announce této schránky znovu nečeká. */
    @Volatile
    var infoWaitAfterMs = 0L

    /** Audit M-7: monotónní timestamp posledního ověřeného announce proti přehrání staršího. */
    @Volatile
    var lastAnnounceSec: Long? = null

    @Volatile
    var throttledUntilMs = 0L

    @Volatile
    var throttleBackoffMs = 0L

    @Volatile
    var status = PropagationNodeStatus()

    /** Stažené zprávy, které má tato schránka při dalším dotazu smazat. */
    val pendingPurgeIds = LinkedHashSet<String>()

    /** Přenosy větší než jeden paket; přístup jen z `resourceDispatcher`. */
    val resources = LinkResourceCoordinator()

    /** Vyzvedávání a zkouška schránky se nesmí prolínat: na odpověď /get čeká vždy jen jeden dotaz. */
    val syncLock = Any()

    val getLock = Any()
    var pendingGetResponse: CompletableFuture<ReticulumBridge.GetResponse>? = null
    var pendingGetRequestId: ByteArray? = null

    fun cancelPendingGet() = synchronized(getLock) {
        pendingGetResponse?.cancel(false)
        pendingGetResponse = null
        pendingGetRequestId = null
    }

    fun hasPendingGet(): Boolean = synchronized(getLock) { pendingGetResponse != null }
}
