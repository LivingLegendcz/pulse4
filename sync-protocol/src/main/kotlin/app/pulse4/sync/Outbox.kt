package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlin.math.min
import kotlin.random.Random

/**
 * Stav doručení. „Potvrzeno příjemcem“ ([ACKED]) je jediný stav, který znamená, že druhá aplikace
 * změnu ověřila a uložila. Spojení s gateway ani uložení do schránky potvrzení není.
 */
enum class DeliveryState {
    QUEUED,                  // Čeká na spojení: změna je jen ve vlastní frontě
    HANDED_TO_TRANSPORT,     // Předáno Reticulu; zatím bez potvrzení
    STORED_IN_PROPAGATION,   // Uloženo v LXMF schránce, čeká na vyzvednutí
    ACKED,                   // Potvrzeno příjemcem
    CANCELLED,               // Zrušeno před odesláním (např. odvolání sdílení)
    SUPERSEDED,              // Nahrazeno novější verzí téhož objektu
    EXPIRED_NEEDS_SNAPSHOT,  // Nepotvrzeno déle než TTL; nahradí aktuální snapshot
    FAILED_PERMANENT,        // Trvale odmítnuto sítí (uzel odmítl / zpráva je nad limit uzlu); neopakuje se
    REJECTED_BY_PEER,        // Aplikace příjemce zprávu odmítla z důvodu, který se opakováním nezmění (neznámé schéma, neplatný obsah)
}

/** Odpověď příjemce na položku, jak ji úložiště promítne do evidence odeslaného ([OutboxStore.onPeerOutcome]). */
enum class PeerOutcome {
    /** Příjemce verzi uložil (nebo už ji měl). */
    CONFIRMED,
    /** Příjemce má u objektu vyšší verzi, než jakou evidujeme: naše evidence je pozadu (např. po obnově ze zálohy). */
    STALE,
    /** Odmítnutí, které se opakováním stejné zprávy nezmění. */
    REJECTED,
    /** Příjemce od nás tento druh dat právě nepřijímá. */
    NOT_PERMITTED,
    /** Příjemce žádá čerstvý snapshot. */
    NEEDS_SNAPSHOT,
}

data class OutboxItem(
    val eventId: String,
    val recipient: String,
    val kind: String,
    val objectType: String,
    val objectId: String,
    val objectVersion: Long,
    val grantId: String?,
    val wire: ByteArray,
    val createdAtMs: Long,
    val state: DeliveryState = DeliveryState.QUEUED,
    val attempts: Int = 0,
    val nextAttemptAtMs: Long = 0,
    val lastError: String? = null,
    val grantRefs: List<String> = listOfNotNull(grantId),
) {
    val sizeBytes: Int get() = wire.size
    val objectKey: String get() = "$objectType/$objectId"
    val effectiveGrantRefs: Set<String> get() = (grantRefs + listOfNotNull(grantId)).toSet()
    override fun equals(other: Any?) = other is OutboxItem && other.eventId == eventId && other.state == state && other.attempts == attempts
    override fun hashCode() = eventId.hashCode()
}

/** Autoritativní outbox žije v šifrované databázi telefonu; v testech stačí paměťová implementace. */
@Suppress("TooManyFunctions") // cílené dotazy, aby databáze nečetla celou frontu
interface OutboxStore {
    fun insert(item: OutboxItem)
    fun update(item: OutboxItem)
    fun find(eventId: String): OutboxItem?
    fun all(): List<OutboxItem>

    /**
     * Jen otevřené položky (čekající, předané, uložené v propagaci). Volá se při každém pumpu, proto ji Room
     * implementace dělá dotazem nad indexem `state` a nenačítá BLOBy potvrzených/zrušených položek (audit D-22).
     */
    fun openItems(): List<OutboxItem> = all().filter { it.state in OPEN_STATES }

    /** Velikost otevřených položek; ptá se na ni každé zařazení, proto ji Room implementace sečte bez čtení zpráv. */
    fun openBytes(): Long = openItems().sumOf { it.sizeBytes.toLong() }

    /** Uzavřené položky, které se ještě mohou vrátit do fronty: trvalá selhání a zprávy čekající na aktualizaci příjemce. */
    fun parkedItems(): List<OutboxItem> =
        all().filter { it.state == DeliveryState.FAILED_PERMANENT || OutboxManager.awaitsPeerUpgrade(it) }

    /** Atomické provedení více změn (Room: `runInTransaction`); paměťové implementace mohou blok jen zavolat. */
    fun <T> inTransaction(block: () -> T): T = block()

    /**
     * Verze objektů, které jsou ještě na cestě: otevřené položky a odložená trvalá selhání (ta se po změně uzlu
     * vracejí do fronty). Room implementace je čte bez těla zprávy.
     */
    fun inFlight(): List<InFlight> =
        (openItems() + parkedItems().filter { it.state == DeliveryState.FAILED_PERMANENT })
            .map { InFlight(it.recipient, it.objectKey, it.objectVersion, it.kind, it.state) }

    /** Otevřené položky jednoho objektu u jednoho příjemce; Room implementace je čte cíleným dotazem. */
    fun openFor(recipient: String, objectKey: String): List<OutboxItem> =
        openItems().filter { it.recipient == recipient && it.objectKey == objectKey }

    /** Položky, u kterých příjemce požádal o snapshot a aplikace se to ještě nedozvěděla ([OutboxManager.expireStale]). */
    fun snapshotResetsPending(): List<OutboxItem> =
        all().filter { it.state == DeliveryState.EXPIRED_NEEDS_SNAPSHOT && it.nextAttemptAtMs == OutboxManager.SNAPSHOT_RESET_PENDING }

    /**
     * Zapisuje úložiště odpovědi příjemce do evidence odeslaného ([onPeerOutcome])? Jen pak smí plánovač vést
     * zařazené verze jako „čeká na potvrzení“; jinak by je po potvrzení nikdo neuzavřel a posílaly by se stále znovu.
     */
    val tracksPeerOutcomes: Boolean get() = false

    /**
     * Příjemce na [item] odpověděl. Volá se ve stejné transakci jako změna stavu položky, aby úložiště mohlo
     * zapsat potvrzenou verzi (nebo odmítnutí) do evidence odeslaného: plánovač pak ví, co příjemce opravdu má,
     * i když už je řádek outboxu dávno smazaný. Paměťové implementace nic evidovat nemusí.
     */
    fun onPeerOutcome(item: OutboxItem, outcome: PeerOutcome, nowMs: Long) = Unit
}

/** Jedna verze objektu, která je ještě na cestě k příjemci. */
data class InFlight(val recipient: String, val objectKey: String, val version: Long, val kind: String, val state: DeliveryState)

sealed interface EnqueueResult {
    data class Queued(val superseded: List<String>) : EnqueueResult
    /** Fronta je plná; vlastní archiv se nikdy nemaže, uživatel uvidí stav. */
    data object OverQuota : EnqueueResult
}

sealed interface TransportResult {
    data object Handed : TransportResult
    data object StoredInPropagation : TransportResult
    /** Přechodná chyba: položka se zkusí znovu s backoffem. */
    data class Failed(val reason: String) : TransportResult
    /** Trvalé odmítnutí (R4-8): opakování by dopadlo stejně, položka končí ve [DeliveryState.FAILED_PERMANENT]. */
    data class Rejected(val reason: String) : TransportResult

    companion object {
        /** Propagation uzel odmítl Resource (RESOURCE_RCL; LXMRouter.py:2555-2559). */
        const val REJECTED_BY_NODE = "REJECTED_BY_NODE"
        /** Zpráva je větší než limit propagation uzlu – odmítnuto ještě před odesláním. */
        const val TOO_LARGE = "TOO_LARGE"

        fun isPermanentFailure(reason: String?): Boolean =
            reason != null && (reason.startsWith(REJECTED_BY_NODE) || reason.startsWith(TOO_LARGE))

        /** Mapování stavu z transportní vrstvy (`HANDED` / `STORED` / `FAILED` + důvod). */
        fun fromBridge(state: String, reason: String?): TransportResult = when (state) {
            "HANDED" -> Handed
            "STORED" -> StoredInPropagation
            else -> if (isPermanentFailure(reason)) Rejected(reason!!) else Failed(reason ?: "failed")
        }
    }
}

/** Stavy, ve kterých položka ještě může odejít nebo čeká na potvrzení. */
val OPEN_STATES: Set<DeliveryState> = setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION)

class OutboxManager(
    private val store: OutboxStore,
    private val limits: ProtocolLimits = ProtocolLimits(),
    private val random: Random = Random.Default,
    private val baseBackoffMs: Long = 30_000,
    private val maxBackoffMs: Long = 6L * 3600 * 1000,
    private val onPermissionDenied: ((recipient: String, objectKey: String) -> Unit)? = null,
    private val onItemCancelled: ((eventId: String) -> Unit)? = null,
) {
    private val open = setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION)
    private val terminal = setOf(
        DeliveryState.ACKED,
        DeliveryState.FAILED_PERMANENT,
        DeliveryState.CANCELLED,
        DeliveryState.SUPERSEDED,
        DeliveryState.EXPIRED_NEEDS_SNAPSHOT,
        DeliveryState.REJECTED_BY_PEER,
    )
    private val pendingSnapshotResets = LinkedHashSet<Pair<String, String>>()
    private var snapshotResetsLoaded = false
    private val inFlightLocalFastTrackUntil = HashMap<String, Long>()

    /**
     * Zámek fronty se bere vždy až uvnitř transakce úložiště: pořadí je databáze → zámek fronty. Stejné pořadí má
     * každý, kdo do fronty řadí zevnitř vlastní transakce (příjem zprávy, plánovač, návrh k plánu). Metody, které si
     * zámek braly napřed a teprve pod ním sahaly do databáze (výsledek odeslání, odložení příjemce, rušení položek,
     * na zařízení bez WAL i pouhé čtení), s ním mohly uváznout: jedno vlákno drželo zámek fronty a čekalo na databázi,
     * druhé drželo transakci a čekalo na zámek fronty. Na telefonu se na spojení k databázi čeká bez časového limitu.
     *
     * Funkce záměrně nese jméno `synchronized`: v této třídě zastiňuje tu ze standardní knihovny, takže stejné pořadí
     * dodrží každé `synchronized(this) { … }` zde, i to, které teprve přibude. Čtení se tím řadí za probíhající
     * zápisy; fronta se volá jen z vláken na pozadí. Hlídá to OutboxLockOrderTest.
     */
    private inline fun <T> synchronized(lock: Any, crossinline block: () -> T): T =
        store.inTransaction { kotlin.synchronized(lock) { block() } }

    fun queuedBytes(): Long = synchronized(this) { store.openBytes() }

    fun hasPendingFor(recipient: String): Boolean = synchronized(this) {
        store.inFlight().any { it.recipient == recipient && it.state in open }
    }

    fun stateOf(eventId: String): DeliveryState? = synchronized(this) { store.find(eventId)?.state }

    /** Čeká některá z položek [eventIds] předaných příjemci na jeho potvrzení? (předání přes Bluetooth) */
    fun awaitingAckFrom(recipient: String, eventIds: Set<String>): Boolean = synchronized(this) {
        store.openItems().any { it.recipient == recipient && it.state == DeliveryState.HANDED_TO_TRANSPORT && it.eventId in eventIds }
    }

    /** Počet položek čekajících na odeslání z telefonu (mimo již uložené v LXMF propagaci). */
    fun pendingCountFor(recipient: String): Int = synchronized(this) {
        store.inFlight().count {
            it.recipient == recipient && (it.state == DeliveryState.QUEUED || it.state == DeliveryState.HANDED_TO_TRANSPORT)
        }
    }

    /** Odloží všechny čekající položky pro nedostupného příjemce, aby se fronta nezkoušela posílat po jedné položce. */
    fun deferRecipient(recipient: String, nowMs: Long, waitMs: Long): Int = synchronized(this) {
        val until = nowMs + waitMs
        var count = 0
        store.openItems().filter {
            it.recipient == recipient &&
                (it.state == DeliveryState.QUEUED || it.state == DeliveryState.HANDED_TO_TRANSPORT) &&
                it.nextAttemptAtMs < until
        }.forEach {
            store.update(it.copy(nextAttemptAtMs = until))
            count++
        }
        count
    }

    /**
     * Příjemce se právě ozval (objevil se v místní síti, poslal čerstvý announce, navázal link) nebo nás právě
     * spároval: odložení po jeho nedostupnosti ([deferRecipient], 5 min) a backoff jeho čekajících položek končí
     * a fronta se zkusí hned. Jediná funkce pro oba podněty (dřív `resumeRecipient` a `resetBackoffFor`), liší se jen
     * tím, co se stane s položkou, která je podle evidence právě na cestě:
     *
     *  - [resendInFlight] = `false` (příjemce se jen ozval): položka na cestě se znovu neposílá, aby nevznikl duplikát
     *    v letu. Ani ta, u které se čeká na výsledek transportu ([markAttempt]), ani ta, kterou transport převzal před
     *    chvílí a příjemce ji teprve potvrzuje ([HANDED_ACK_GRACE_MS]). Právě navázaný link totiž ohlásí „příjemce se
     *    ozval“ pár vteřin po odeslání.
     *  - [resendInFlight] = `true` (H2-01: příjemce nás právě spároval, nebo uživatel výslovně žádá „Odeslat znovu“):
     *    jde znovu i to, co vypadá jako na cestě. Dokud nás příjemce neznal, takovou zprávu po přijetí zahodil
     *    a potvrzení na ni nikdy nepřijde; čekat na něj nemá smysl. Příjemce je idempotentní, případný duplikát zahodí.
     *
     * Položky uložené na propagation uzlu sem nepatří (viz [redepositStored]) a uzavřené se nemění.
     */
    fun resumeRecipient(recipient: String, nowMs: Long, resendInFlight: Boolean = false): Int = synchronized(this) {
        var count = 0
        store.openItems().filter {
            it.recipient == recipient &&
                (it.state == DeliveryState.QUEUED || it.state == DeliveryState.HANDED_TO_TRANSPORT) &&
                it.nextAttemptAtMs > nowMs &&
                (resendInFlight || (inFlightLocalFastTrackUntil[it.eventId] ?: 0L) <= nowMs)
        }.forEach {
            if (resendInFlight) inFlightLocalFastTrackUntil.remove(it.eventId)
            // 0 = „hned“ bez ohledu na to, čí hodiny se čtou příště (volající a pumpa mohou mít každý své „teď“).
            store.update(it.copy(nextAttemptAtMs = 0L))
            count++
        }
        count
    }

    /**
     * Ruční synchronizace: okamžitě zruší backoff a dočasné odložení u čekajících položek v telefonu,
     * aby se fronta při stisku tlačítka „Synchronizovat s kruhem hned teď“ skutečně pokusila odeslat.
     */
    fun resetBackoffForManualSync(nowMs: Long): Int = synchronized(this) {
        inFlightLocalFastTrackUntil.clear()
        var count = 0
        store.openItems().filter {
            (it.state == DeliveryState.QUEUED || it.state == DeliveryState.HANDED_TO_TRANSPORT) &&
                it.nextAttemptAtMs > nowMs
        }.forEach {
            store.update(it.copy(nextAttemptAtMs = 0L))
            count++
        }
        count
    }

    /**
     * A5-7: Znovu zařadí položky ve stavu [DeliveryState.FAILED_PERMANENT] zpět do fronty [DeliveryState.QUEUED],
     * když se změní podmínky doručení (jiný propagation uzel, vyšší limit uzlu, přímá Wi-Fi cesta, nebo ruční sync).
     */
    fun requeuePermanentFailures(
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
        recipient: String? = null,
        reasonPrefix: String? = null,
    ): Int = synchronized(this) {
        var count = 0
        val failed = store.parkedItems().filter {
            it.state == DeliveryState.FAILED_PERMANENT &&
                (recipient == null || it.recipient == recipient) &&
                (reasonPrefix == null || it.lastError?.startsWith(reasonPrefix) == true)
        }
        // Celou frontu čte jen tehdy, když je co vracet: většinou žádné trvalé selhání není.
        val all = if (failed.isEmpty()) emptyList() else store.all()
        failed.forEach {
            inFlightLocalFastTrackUntil.remove(it.eventId)
            // Mezitím vznikla novější verze nebo odebrání téhož objektu (ať už odešla, nebo ne): starý obsah se
            // nevrací, platí jen ten novější. Stejné pravidlo jako u [requeueRejectedByPeer].
            if (all.any { other -> other.eventId != it.eventId && outdates(other, it) }) {
                store.update(it.copy(state = DeliveryState.SUPERSEDED, lastError = null))
            } else {
                store.update(it.copy(state = DeliveryState.QUEUED, nextAttemptAtMs = 0L, lastError = null))
                count++
            }
        }
        count
    }

    /**
     * I-09: příjemce oznámil, že rozumí druhům [supportedKinds] (aktualizoval aplikaci). Jeho zprávy, které dřív odmítl
     * jako neznámý druh (nebo je aplikace kvůli jeho schopnostem neposlala, [parkUnsupported]), se vrátí do fronty.
     * Jen ty, které by na propagation uzlu ještě ležely ([PEER_UPGRADE_WAIT_MS]): starší zprávu by příjemce dostal
     * později, než síť vůbec doručuje.
     */
    fun requeueRejectedByPeer(recipient: String, supportedKinds: Set<String>, nowMs: Long): Int =
        store.inTransaction { synchronized(this) { requeueRejectedByPeerLocked(recipient, supportedKinds, nowMs) } }

    private fun requeueRejectedByPeerLocked(recipient: String, supportedKinds: Set<String>, nowMs: Long): Int {
        val waiting = store.parkedItems().filter {
            it.recipient == recipient && awaitsPeerUpgrade(it) && it.kind in supportedKinds &&
                nowMs - it.createdAtMs <= PEER_UPGRADE_WAIT_MS
        }
        if (waiting.isEmpty()) return 0
        // Za měsíc čekání se u jednoho objektu sejde víc verzí (plánovač nabízí odmítnutý obsah znovu). Ven jde jen
        // ta nejnovější; starší by příjemce stejně zahodil podle verze, jen by se zbytečně posílaly.
        val candidates = waiting + store.openItems().filter { it.recipient == recipient }
        var count = 0
        for (item in waiting) {
            inFlightLocalFastTrackUntil.remove(item.eventId)
            if (candidates.any { other -> other.eventId != item.eventId && outdates(other, item) }) {
                store.update(item.copy(state = DeliveryState.SUPERSEDED, lastError = null))
            } else {
                store.update(item.copy(state = DeliveryState.QUEUED, nextAttemptAtMs = 0L, lastError = null))
                count++
            }
        }
        return count
    }

    /** Dělá [newer] zprávu [older] téhož objektu zbytečnou? Stejná pravidla jako při zařazení ([enqueueLocked]). */
    private fun outdates(newer: OutboxItem, older: OutboxItem): Boolean = when {
        newer.recipient != older.recipient || newer.objectKey != older.objectKey -> false
        newer.kind == older.kind -> older.kind in Kinds.supersedable && older.objectVersion < newer.objectVersion
        else -> replaces(newer, older)
    }

    /**
     * I-09: zprávy pro příjemce, jehož verze aplikace podle oznámených schopností jejich druh nezná ([supports] vrací
     * `false`), se neposílají: skončí jako odmítnuté s [RejectReason.UNKNOWN_SCHEMA], stejně jako by je příjemce
     * odmítl, jen bez cesty po síti. Vrátí je [requeueRejectedByPeer]. `null` (schopnosti neznámé) nic nemění.
     */
    fun parkUnsupported(nowMs: Long, supports: (recipient: String, kind: String) -> Boolean?): Int =
        store.inTransaction {
            synchronized(this) {
                var count = 0
                store.openItems().filter { it.state == DeliveryState.QUEUED && supports(it.recipient, it.kind) == false }.forEach {
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    store.update(it.copy(state = DeliveryState.REJECTED_BY_PEER, lastError = RejectReason.UNKNOWN_SCHEMA.name))
                    store.onPeerOutcome(it, PeerOutcome.REJECTED, nowMs)
                    count++
                }
                count
            }
        }

    /** Položka fronty podle id (např. k čemu patří přijaté potvrzení). */
    fun find(eventId: String): OutboxItem? = synchronized(this) { store.find(eventId) }

    /**
     * Nahrazení starších verzí a vložení nové položky proběhne v jedné transakci (žádný stav „nahrazeno, ale nové
     * chybí“). Pořadí zámků DB → monitor odpovídá handlerům příjmu, které volají enqueue uvnitř transakce.
     */
    fun enqueue(item: OutboxItem): EnqueueResult = store.inTransaction { synchronized(this) { enqueueLocked(item) } }

    /**
     * Zařadí [item] a nahradí jím dosud neodeslané položky téhož druhu a objektu pro téhož příjemce bez ohledu na
     * verzi. Pro zprávy, u kterých platí jen ta poslední (pozdrav kontaktu při opakovaném uložení téhož kontaktu):
     * bez toho by příjemci odešla jedna kopie za každé uložení. Co už telefon opustilo, zůstává.
     */
    fun enqueueReplacing(item: OutboxItem): EnqueueResult = store.inTransaction {
        synchronized(this) {
            val replaced = store.openFor(item.recipient, item.objectKey).filter {
                it.state == DeliveryState.QUEUED && it.kind == item.kind
            }
            when (val result = enqueueLocked(item)) {
                is EnqueueResult.Queued -> {
                    replaced.forEach { store.update(it.copy(state = DeliveryState.SUPERSEDED)) }
                    EnqueueResult.Queued(result.superseded + replaced.map { it.eventId })
                }
                else -> result
            }
        }
    }

    private fun enqueueLocked(item: OutboxItem): EnqueueResult {
        if (item.sizeBytes > limits.maxEventBytes) return EnqueueResult.OverQuota
        // Řídicí zprávy (odebrání, členství, zrušení vazby) jsou malé a plná fronta je nesmí zahodit: právě ony frontu čistí.
        if (item.kind !in Kinds.control && queuedBytes() + item.sizeBytes > limits.maxQueueBytes) return EnqueueResult.OverQuota
        val superseded = mutableListOf<String>()
        if (item.kind in Kinds.supersedable || isProjectionMutation(item)) {
            // Nahrazuje se jen to, co ještě neopustilo telefon; co už leží na cizím uzlu, vyřeší pořadí verzí u příjemce.
            // Zároveň nový upsert ruší neodeslaný PROJECTION_REMOVE stejného klíče a naopak (N-2).
            // Cílený dotaz na položky téhož objektu: se čtením celé fronty při každém zařazení stálo zařazení N žádostí
            // o odebrání (odvolané sdílení, odebraný kontakt) N² přečtených zpráv.
            store.openFor(item.recipient, item.objectKey).filter { existing ->
                existing.state == DeliveryState.QUEUED &&
                    (
                        (existing.kind == item.kind && existing.objectVersion < item.objectVersion) ||
                            (existing.kind != item.kind && replaces(item, existing))
                        )
            }.forEach {
                store.update(it.copy(state = DeliveryState.SUPERSEDED))
                superseded += it.eventId
            }
        }
        store.insert(item)
        return EnqueueResult.Queued(superseded)
    }

    /**
     * Zařadí víc položek v jedné transakci a pod jedním držením zámku fronty; výsledky jsou ve stejném pořadí jako
     * [items]. Je pro volajícího, který je sám v transakci a zapisuje v ní i jinam (žádosti o odebrání a evidence
     * odeslaného): o zámek fronty tak žádá jen jednou, na začátku. Kdyby o něj žádal pro každou položku zvlášť, mohlo
     * by ho mezi dvěma položkami získat jiné vlákno, které pod ním čeká na zápis do databáze (výsledek odeslání,
     * rušení položek), tedy na konec transakce volajícího, a obě vlákna by čekala na sebe.
     */
    fun enqueueAll(items: List<OutboxItem>): List<EnqueueResult> =
        store.inTransaction { synchronized(this) { items.map(::enqueueLocked) } }

    /**
     * Nahrazuje [newer] starší položku [older] téhož objektu? Rozhoduje verze objektu, ne hodiny telefonu (ty se
     * mohou posunout zpět). Při shodě verzí vyhrává odebrání, stejně jako u příjemce: upsert se stejnou verzí je
     * zastaralý, odebrání ne.
     */
    private fun replaces(newer: OutboxItem, older: OutboxItem): Boolean = when {
        !isProjectionMutation(newer) || !isProjectionMutation(older) -> false
        older.objectVersion < newer.objectVersion -> true
        older.objectVersion > newer.objectVersion -> false
        else -> newer.kind == Kinds.PROJECTION_REMOVE && older.kind in Kinds.supersedable
    }

    /** Nová verze stavu objektu (projekce, kopie plánu, odpověď na návrh) nebo jeho odebrání. */
    private fun isProjectionMutation(item: OutboxItem): Boolean =
        item.kind in Kinds.supersedable || item.kind == Kinds.PROJECTION_REMOVE

    /**
     * Jakmile novější verze objektu opustí telefon, starší otevřené verze téhož objektu už nemá smysl držet ani
     * znovu nahrávat: kopie, které jsou už na cestě, příjemce zahodí podle verze. Bez toho zůstávala u příjemce,
     * který je pryč, otevřená jedna zpráva za každou změnu dne.
     */
    private fun retireOlderVersions(newer: OutboxItem) {
        if (!isProjectionMutation(newer)) return
        val retired = mutableListOf<String>()
        store.openFor(newer.recipient, newer.objectKey).filter { old ->
            old.eventId != newer.eventId && old.state in open && replaces(newer, old)
        }.forEach { old ->
            store.update(old.copy(state = DeliveryState.SUPERSEDED))
            inFlightLocalFastTrackUntil.remove(old.eventId)
            retired += old.eventId
        }
        retired.forEach { id -> runCatchingCancellable { onItemCancelled?.invoke(id) } }
    }

    /** Položky připravené k pokusu, v pořadí vzniku (stabilní pro jednoho příjemce). */
    fun due(nowMs: Long, recipient: String? = null, localPeers: Set<String> = emptySet()): List<OutboxItem> = synchronized(this) {
        val allItems = store.openItems()
        val newestOpenRemoveVersion = HashMap<Pair<String, String>, Long>()
        for (it in allItems) {
            if (it.kind == Kinds.PROJECTION_REMOVE && it.state in open && (recipient == null || it.recipient == recipient)) {
                val key = it.recipient to it.objectKey
                val prev = newestOpenRemoveVersion[key]
                if (prev == null || it.objectVersion > prev) newestOpenRemoveVersion[key] = it.objectVersion
            }
        }
        allItems.filter {
            val isLocalFastTrack = it.state == DeliveryState.STORED_IN_PROPAGATION &&
                it.recipient in localPeers &&
                (inFlightLocalFastTrackUntil[it.eventId] ?: 0L) <= nowMs
            val isStoredRetry = it.state == DeliveryState.STORED_IN_PROPAGATION && it.nextAttemptAtMs <= nowMs
            val maskedByNewerRemove = it.kind in Kinds.supersedable &&
                newestOpenRemoveVersion[it.recipient to it.objectKey]?.let { rmVersion -> it.objectVersion <= rmVersion } == true
            !maskedByNewerRemove &&
                (it.state == DeliveryState.QUEUED || it.state == DeliveryState.HANDED_TO_TRANSPORT || isLocalFastTrack || isStoredRetry) &&
                (isLocalFastTrack || it.nextAttemptAtMs <= nowMs) &&
                (recipient == null || it.recipient == recipient)
        }.sortedWith(
            compareBy<OutboxItem>({ it.createdAtMs }, { if (it.kind == Kinds.PROJECTION_REMOVE) 0 else 1 }, { it.objectVersion })
        )
    }

    fun onTransportResult(eventId: String, result: TransportResult, nowMs: Long) = synchronized(this) {
        inFlightLocalFastTrackUntil.remove(eventId)
        val it = store.find(eventId) ?: return@synchronized
        // Konečné stavy (včetně CANCELLED / SUPERSEDED / EXPIRED_NEEDS_SNAPSHOT):
        // pozdní callback z transportu nesmí zrušenou/nahrazenou položku znovu oživit (Audit H-1).
        if (it.state in terminal) return@synchronized
        when (result) {
            TransportResult.Handed -> {
                val attempts = it.attempts + 1
                // Pokud aplikační ACK nedorazí do timeoutu, umožníme bezpečné opakování (idempotentní příjemce duplikát zahodí).
                val retryAt = nowMs + maxOf(60_000L, backoff(attempts))
                // Chyba dřívějšího pokusu už neplatí: tento pokus síť převzala (jinak by ji UI i diagnostika ukazovaly dál).
                store.update(
                    it.copy(state = DeliveryState.HANDED_TO_TRANSPORT, attempts = attempts, nextAttemptAtMs = retryAt, lastError = null)
                )
                // Potvrzení příjemce je teprve na cestě: [resumeRecipient] položku po tuto dobu znovu nenabídne.
                inFlightLocalFastTrackUntil[eventId] = nowMs + HANDED_ACK_GRACE_MS
                retireOlderVersions(it)
            }
            TransportResult.StoredInPropagation -> {
                // C-02: STORED po HANDED je výsledek téhož odeslání, ne další pokus.
                val attempts = if (it.state == DeliveryState.HANDED_TO_TRANSPORT) it.attempts else it.attempts + 1
                val retryAt = nowMs + limits.storedPropagationRetryMs
                store.update(
                    it.copy(state = DeliveryState.STORED_IN_PROPAGATION, attempts = attempts, nextAttemptAtMs = retryAt, lastError = null)
                )
                retireOlderVersions(it)
            }
            is TransportResult.Failed -> {
                val attempts = it.attempts + 1
                store.update(it.copy(state = DeliveryState.QUEUED, attempts = attempts, lastError = result.reason,
                    nextAttemptAtMs = nowMs + backoff(attempts)))
            }
            is TransportResult.Rejected -> {
                store.update(it.copy(state = DeliveryState.FAILED_PERMANENT, attempts = it.attempts + 1, lastError = result.reason))
            }
        }
    }

    /**
     * Položka se právě předává transportu a čeká se na výsledek: do [waitMs] se neodesílá znovu (bez duplicit v letu),
     * pak ji `due` vrátí k dalšímu pokusu. Stav zůstává „čeká na spojení“ – nic se netvrdí o doručení.
     *
     * Vrací `false`, když položka odejít nesmí: od výběru v [due] ji zrušilo odvolání sdílení nebo odebrání kontaktu,
     * nahradila ji novější verze, nebo ji zakrylo novější odebrání téhož objektu. Volající ji pak transportu nepředá
     * (audit 2026-12 (11): dřív se zrušená položka odeslala, protože tady o jejím stavu nikdo nedal vědět).
     */
    fun markAttempt(eventId: String, nowMs: Long, waitMs: Long): Boolean = synchronized(this) {
        val it = store.find(eventId)?.takeIf { it.state in open && !maskedByNewerRemove(it) } ?: return@synchronized false
        inFlightLocalFastTrackUntil[eventId] = nowMs + waitMs
        store.update(it.copy(nextAttemptAtMs = nowMs + waitMs))
        true
    }

    /** Souhrn, k jehož objektu čeká novější (nebo stejně staré) odebrání, už neodchází; stejně ho skrývá [due]. */
    private fun maskedByNewerRemove(item: OutboxItem): Boolean =
        item.kind in Kinds.supersedable && store.openFor(item.recipient, item.objectKey).any {
            it.kind == Kinds.PROJECTION_REMOVE && it.state in open && item.objectVersion <= it.objectVersion
        }

    /**
     * Přijetí ACK platí jen od příjemce dané události; cizí identita cizí událost nepotvrdí. Změna stavu položky
     * a zápis výsledku do evidence odeslaného ([OutboxStore.onPeerOutcome]) proběhnou v jedné transakci.
     */
    fun onAck(from: String, ack: Ack, nowMs: Long = System.currentTimeMillis()): Boolean =
        store.inTransaction { synchronized(this) { onAckLocked(from, ack, nowMs) } }

    /**
     * Audit 2026-12 (21): odpověď příjemce mění jen položku, která na ni ještě čeká.
     *
     * Odmítnutí a žádost o snapshot spouštějí práci (nový snapshot, vynulování evidence, zrušení položky), proto
     * platí jen pro otevřenou položku. Dřív je příjemce mohl uplatnit i na položku zrušenou odvoláním sdílení,
     * nahrazenou nebo vypršelou. Zrušená a vypršelá položka se odpovědí příjemce nemění vůbec.
     *
     * Potvrzení doručení nic nespouští a příjemce ho umí poslat jen k události, kterou opravdu dostal (id události je
     * náhodné). Proto ještě uzavře položku odloženou ([DeliveryState.FAILED_PERMANENT],
     * [DeliveryState.REJECTED_BY_PEER]; kopie mohla dojít jinou cestou a zbytečně by se posílala znovu) a starší
     * verzi staženou poté, co telefon opustila novější.
     */
    private fun onAckLocked(from: String, ack: Ack, nowMs: Long): Boolean {
        val it = store.find(ack.refEventId)?.takeIf { it.recipient == from } ?: return false
        val delivered = ack.status in DELIVERED_STATUSES
        when {
            it.state in open -> if (delivered) onDelivered(it, ack.status, nowMs) else onRefused(it, ack, nowMs)
            it.state in CONFIRMABLE_WHEN_CLOSED && delivered -> onDelivered(it, ack.status, nowMs)
            else -> Unit
        }
        return true
    }

    private fun onDelivered(it: OutboxItem, status: Ack.Status, nowMs: Long) {
        inFlightLocalFastTrackUntil.remove(it.eventId)
        store.update(it.copy(state = DeliveryState.ACKED, lastError = null))
        store.onPeerOutcome(it, if (status == Ack.Status.STALE) PeerOutcome.STALE else PeerOutcome.CONFIRMED, nowMs)
        if (it.kind != Kinds.PROJECTION_REMOVE) return
        store.openFor(it.recipient, it.objectKey).filter { old ->
            old.kind in Kinds.supersedable && replaces(it, old)
        }.forEach { old ->
            store.update(old.copy(state = DeliveryState.SUPERSEDED))
        }
    }

    private fun onRefused(it: OutboxItem, ack: Ack, nowMs: Long) {
        inFlightLocalFastTrackUntil.remove(it.eventId)
        val rejected = ack.status == Ack.Status.REJECTED
        when {
            rejected && ack.reason == RejectReason.NOT_PERMITTED.name -> {
                // Oprávnění bylo odepřeno (např. příjemce vypnul příjem): ponecháme položku CANCELLED
                // a pro family.weight.push nemažeme contentHash (resync vyvolá až SNAPSHOT_REQUEST, R3-4).
                store.update(it.copy(state = DeliveryState.CANCELLED, lastError = ack.reason))
                if (it.kind != "family.weight.push") {
                    store.onPeerOutcome(it, PeerOutcome.NOT_PERMITTED, nowMs)
                    onPermissionDenied?.invoke(it.recipient, it.objectKey)
                }
            }
            // Odmítnutí, které se opakováním nezmění (starší aplikace nezná schéma, obsah je neplatný): konečný stav.
            // Nový snapshot by příjemce odmítl stejně, a to při každém běhu plánovače znovu.
            rejected && ack.reason in DETERMINISTIC_REJECTIONS -> {
                store.update(it.copy(state = DeliveryState.REJECTED_BY_PEER, lastError = ack.reason))
                store.onPeerOutcome(it, PeerOutcome.REJECTED, nowMs)
            }
            // Odmítnutí (jiný důvod) a mezera nejsou doručení: položka se zastaví s chybou, aplikace vygeneruje snapshot.
            // Žádost o snapshot se poznamená přímo u položky, aby přežila ukončení procesu mezi ACK a dalším plánováním.
            else -> {
                store.update(
                    it.copy(
                        state = DeliveryState.EXPIRED_NEEDS_SNAPSHOT,
                        lastError = ack.reason ?: ack.status.name,
                        nextAttemptAtMs = SNAPSHOT_RESET_PENDING,
                    )
                )
                pendingSnapshotResets += (it.recipient to it.objectKey)
                store.onPeerOutcome(it, PeerOutcome.NEEDS_SNAPSHOT, nowMs)
            }
        }
    }

    /** Verze objektů, které jsou ještě na cestě (otevřené položky a odložená trvalá selhání). */
    fun inFlight(): List<InFlight> = synchronized(this) { store.inFlight() }

    /** Viz [OutboxStore.tracksPeerOutcomes]. */
    val tracksPeerOutcomes: Boolean get() = store.tracksPeerOutcomes

    /**
     * Po změně propagation uzlu: položky uložené na původním uzlu se nabídnou k odeslání hned, protože nový uzel
     * je nemá. Jinak se uložená položka znovu nenahrává ([ProtocolLimits.storedPropagationRetryMs]).
     *
     * H2-01: totéž pro příjemce, který nás právě spároval a dřívější kopie na uzlu smazal, protože nás neznal. Stejný
     * uzel stejnou zprávu podruhé nepřijme, proto [onRedeposit] dostane každou takovou položku, aby transport zahodil
     * hotový vklad a zprávu zabalil znovu.
     */
    fun redepositStored(
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
        recipient: String? = null,
        onRedeposit: (OutboxItem) -> Unit = {},
    ): Int = synchronized(this) {
        var count = 0
        store.openItems().filter {
            it.state == DeliveryState.STORED_IN_PROPAGATION && (recipient == null || it.recipient == recipient) && it.nextAttemptAtMs > 0L
        }.forEach {
            inFlightLocalFastTrackUntil.remove(it.eventId)
            runCatchingCancellable { onRedeposit(it) }
            store.update(it.copy(nextAttemptAtMs = 0L))
            count++
        }
        count
    }

    /** Odvolání před odesláním: zruší se čekající položky grantu. Vrací počet těch, které už opustily telefon. */
    data class CancelResult(val cancelled: Int, val alreadyLeft: Int)

    /**
     * Open items plus parked permanent failures and items waiting for the recipient's update (I-09): all of them can
     * still reach the recipient after a requeue, so a revoked grant or a removed contact must cancel them too.
     */
    private fun cancellable(): List<OutboxItem> = store.openItems() + store.parkedItems()

    fun cancelForGrant(grantId: String): CancelResult = synchronized(this) {
        var c = 0; var left = 0
        val cancelledIds = mutableListOf<String>()
        cancellable().filter { grantId in it.effectiveGrantRefs }.forEach {
            when (it.state) {
                DeliveryState.QUEUED -> {
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                    c++
                }
                DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION -> {
                    // Položka už sice jednou opustila telefon (hlásíme v alreadyLeft pro UI),
                    // ale převedeme ji do CANCELLED, aby ji due() nikdy znovu neodeslalo (Audit H-1).
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                    left++
                }
                DeliveryState.FAILED_PERMANENT, DeliveryState.REJECTED_BY_PEER -> {
                    // Audit 2026-12 (2): a parked permanent failure would be put back to QUEUED by
                    // requeuePermanentFailures and delivered to a revoked grant or removed contact.
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                }
                else -> Unit
            }
        }
        cancelledIds.forEach { id -> runCatchingCancellable { onItemCancelled?.invoke(id) } }
        CancelResult(c, left)
    }

    /**
     * A5-9: Zruší všechny otevřené položky fronty pro odebraný kontakt. Druhy v [keepKinds] zůstávají: požadavky na
     * odebrání a zrušení vazby, které odebrání kontaktu samo zařadilo, musí ještě odejít.
     */
    fun cancelForRecipient(recipient: String, keepKinds: Set<String> = emptySet()): CancelResult = synchronized(this) {
        var c = 0; var left = 0
        val cancelledIds = mutableListOf<String>()
        cancellable().filter { it.recipient == recipient && it.kind !in keepKinds }.forEach {
            when (it.state) {
                DeliveryState.QUEUED -> {
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                    c++
                }
                DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION -> {
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                    left++
                }
                DeliveryState.FAILED_PERMANENT, DeliveryState.REJECTED_BY_PEER -> {
                    // Audit 2026-12 (2): a parked permanent failure would be put back to QUEUED by
                    // requeuePermanentFailures and delivered to a revoked grant or removed contact.
                    store.update(it.copy(state = DeliveryState.CANCELLED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    cancelledIds += it.eventId
                }
                else -> Unit
            }
        }
        cancelledIds.forEach { id -> runCatchingCancellable { onItemCancelled?.invoke(id) } }
        CancelResult(c, left)
    }

    /**
     * Zruší položky, které vybere [select], a vrátí je tak, jak byly před zrušením. Vybírá se ze všeho, co ještě může
     * příjemci odejít ([cancellable]): otevřené položky, odložená trvalá selhání i zprávy, které čekají na aktualizaci
     * aplikace příjemce (I-09). Uzavřených položek se nedotkne.
     *
     * Je pro volající mimo tuto třídu, kteří ruší podle vlastního pravidla (člen vyřazený z kruhu, stažená žádost
     * o souhlas, přijetí vazby, které předběhlo její zrušení). Dřív si brali zámek fronty sami (`synchronized(outbox)`)
     * a teprve pod ním četli a přepisovali řádky v databázi, tedy v opačném pořadí, než jaké drží tato třída, a s vláknem,
     * které do fronty řadí zevnitř transakce, mohli uváznout. Každý z nich si navíc vedl vlastní seznam stavů, které
     * ještě mohou odejít, a zprávy čekající na aktualizaci příjemce v něm chyběly.
     */
    fun cancelWhere(select: (OutboxItem) -> Boolean): List<OutboxItem> = synchronized(this) {
        val cancelled = cancellable().filter(select)
        cancelled.forEach {
            store.update(it.copy(state = DeliveryState.CANCELLED))
            inFlightLocalFastTrackUntil.remove(it.eventId)
        }
        cancelled.forEach { runCatchingCancellable { onItemCancelled?.invoke(it.eventId) } }
        cancelled
    }

    /**
     * Provede [block] ve stejném pořadí zámků jako metody fronty: v transakci úložiště a pod zámkem fronty. Je pro
     * volajícího, který musí v jednom kroku ověřit vlastní stav a podle něj změnit řádky fronty (zrušení výměny klíče,
     * dokud žádné oznámení neodešlo): mezi ověřením a změnou pak fronta nic neodešle ani nezařadí. Zámek fronty si
     * nikdo mimo tuto třídu nebere přímo (`synchronized(outbox)`); hlídá to OutboxQueueLockUseTest.
     */
    fun <T> exclusively(block: () -> T): T = synchronized(this) { block() }

    /**
     * Nepotvrzený souhrn (a kopie plánu či odpověď na návrh) starší než TTL se nahradí aktuálním snapshotem. Návrhy
     * plánů a odvolání zůstávají čekat. Vrací klíče objektů, pro které má aplikace vygenerovat nový snapshot.
     */
    fun expireStale(nowMs: Long): List<Pair<String, String>> = store.inTransaction { synchronized(this) { expireStaleLocked(nowMs) } }

    private fun expireStaleLocked(nowMs: Long): List<Pair<String, String>> {
        val out = takeSnapshotResets()
        for (it in store.openItems()) {
            val age = nowMs - it.createdAtMs
            val summaryTtl = if (it.kind in Kinds.supersedable) summaryTtlMs(it.state) else null
            when {
                summaryTtl != null && age > summaryTtl -> {
                    store.update(it.copy(state = DeliveryState.EXPIRED_NEEDS_SNAPSHOT))
                    out += it.recipient to it.objectKey
                }
                // Řídicí zprávy a žádosti pro příjemce, který si je nevyzvedl: po vypršení se už nedrží ve frontě. Klíč se
                // nevrací jako žádost o snapshot; odebrání znovu vytvoří plánovač z evidence, až bude příjemce k zastižení.
                (it.kind in Kinds.control || it.kind in EXPIRING_REQUESTS) && age > limits.controlTtlMs -> {
                    store.update(it.copy(state = DeliveryState.EXPIRED_NEEDS_SNAPSHOT, lastError = CONTROL_TTL_EXPIRED))
                    inFlightLocalFastTrackUntil.remove(it.eventId)
                    runCatchingCancellable { onItemCancelled?.invoke(it.eventId) }
                }
            }
        }
        return out.distinct()
    }

    /** Žádosti o snapshot z přijatých ACK, včetně těch z minulého běhu procesu (stav je uložený u položky). */
    private fun takeSnapshotResets(): MutableList<Pair<String, String>> {
        val out = mutableListOf<Pair<String, String>>()
        val persisted = if (snapshotResetsLoaded && pendingSnapshotResets.isEmpty()) emptyList() else store.snapshotResetsPending()
        snapshotResetsLoaded = true
        for (it in persisted) {
            out += it.recipient to it.objectKey
            store.update(it.copy(nextAttemptAtMs = 0L))
        }
        out += pendingSnapshotResets
        pendingSnapshotResets.clear()
        return out
    }

    /** Po jaké době se nepotvrzený souhrn v daném stavu nahradí snapshotem; `null` = nevyprší. */
    private fun summaryTtlMs(state: DeliveryState): Long? = when (state) {
        DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT -> limits.unackedSummaryTtlMs
        DeliveryState.STORED_IN_PROPAGATION -> limits.storedPropagationTtlMs
        else -> null
    }

    companion object {
        /**
         * Zprávy, které po [ProtocolLimits.controlTtlMs] bez vyzvednutí ztrácejí smysl, stejně jako řídicí zprávy:
         * žádost o snapshot, pozdrav kontaktu (H2-01) a oznámení schopností (I-09; nové vznikne při další změně).
         */
        private val EXPIRING_REQUESTS = setOf(Kinds.SNAPSHOT_REQUEST, Kinds.CONTACT_HELLO, Kinds.CAPABILITIES)

        /** Značka v `nextAttemptAtMs` položky ve stavu EXPIRED_NEEDS_SNAPSHOT: žádost o snapshot ještě nebyla předána aplikaci. */
        const val SNAPSHOT_RESET_PENDING: Long = Long.MAX_VALUE

        /** `lastError` řídicí zprávy, která vypršela nevyzvednutá. */
        const val CONTROL_TTL_EXPIRED = "CONTROL_TTL_EXPIRED"

        /**
         * Jak dlouho zpráva odmítnutá jako neznámý druh čeká na aktualizaci aplikace příjemce (I-09): stejně dlouho,
         * jako by ji držel propagation uzel. Potom se z fronty smaže.
         */
        const val PEER_UPGRADE_WAIT_MS: Long = ProtocolLimits.NODE_MESSAGE_EXPIRY_MS

        /**
         * Jak dlouho po předání transportu se čeká na potvrzení příjemce, než položku smí znovu nabídnout
         * [resumeRecipient]. Příjemce potvrzuje až po uložení a během svého okna synchronizace potvrzení odkládá.
         */
        const val HANDED_ACK_GRACE_MS: Long = 30_000

        /** Odpovědi příjemce, které znamenají, že zprávu má (uložil ji, už ji měl, nebo má novější verzi). */
        private val DELIVERED_STATUSES = setOf(Ack.Status.ACCEPTED, Ack.Status.DUPLICATE, Ack.Status.STALE)

        /** Uzavřené stavy, ve kterých se ještě zapíše potvrzení doručení ([onAckLocked]); odmítnutí už ne. */
        private val CONFIRMABLE_WHEN_CLOSED =
            setOf(DeliveryState.FAILED_PERMANENT, DeliveryState.REJECTED_BY_PEER, DeliveryState.SUPERSEDED)

        /** Odmítnutá zpráva, kterou může vrátit do fronty aktualizace aplikace příjemce ([requeueRejectedByPeer]). */
        fun awaitsPeerUpgrade(item: OutboxItem): Boolean =
            item.state == DeliveryState.REJECTED_BY_PEER && item.lastError == RejectReason.UNKNOWN_SCHEMA.name

        /** Důvody odmítnutí příjemcem, které se opakováním stejné zprávy nezmění. */
        val DETERMINISTIC_REJECTIONS: Set<String> = setOf(
            RejectReason.UNKNOWN_SCHEMA.name,
            RejectReason.INVALID_PAYLOAD.name,
            RejectReason.TOO_LARGE.name,
            RejectReason.MALFORMED.name,
            RejectReason.HASH_MISMATCH.name,
        )
    }

    /** Exponenciální prodleva s náhodným rozptylem ±20 %. */
    internal fun backoff(attempts: Int): Long {
        val exp = baseBackoffMs * (1L shl min(attempts - 1, 20))
        val capped = min(exp, maxBackoffMs)
        val jitter = 0.8 + random.nextDouble() * 0.4
        return (capped * jitter).toLong()
    }
}

class InMemoryOutboxStore : OutboxStore {
    private val items = LinkedHashMap<String, OutboxItem>()
    override fun insert(item: OutboxItem) { items[item.eventId] = item }
    override fun update(item: OutboxItem) { items[item.eventId] = item }
    override fun find(eventId: String) = items[eventId]
    override fun all() = items.values.toList()
}
