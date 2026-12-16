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

    /** Atomické provedení více změn (Room: `runInTransaction`); paměťové implementace mohou blok jen zavolat. */
    fun <T> inTransaction(block: () -> T): T = block()
}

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
    )
    private val pendingSnapshotResets = LinkedHashSet<Pair<String, String>>()
    private val inFlightLocalFastTrackUntil = HashMap<String, Long>()

    fun queuedBytes(): Long = synchronized(this) {
        store.openItems().filter { it.state in open }.sumOf { it.sizeBytes.toLong() }
    }

    fun hasPendingFor(recipient: String): Boolean = synchronized(this) {
        store.openItems().any { it.recipient == recipient && it.state in open }
    }

    /** Počet položek čekajících na odeslání z telefonu (mimo již uložené v LXMF propagaci). */
    fun pendingCountFor(recipient: String): Int = synchronized(this) {
        store.openItems().count {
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
        store.all().filter {
            it.state == DeliveryState.FAILED_PERMANENT &&
                (recipient == null || it.recipient == recipient) &&
                (reasonPrefix == null || it.lastError?.startsWith(reasonPrefix) == true)
        }.forEach {
            inFlightLocalFastTrackUntil.remove(it.eventId)
            store.update(it.copy(state = DeliveryState.QUEUED, nextAttemptAtMs = 0L, lastError = null))
            count++
        }
        count
    }

    /**
     * Nahrazení starších verzí a vložení nové položky proběhne v jedné transakci (žádný stav „nahrazeno, ale nové
     * chybí“). Pořadí zámků DB → monitor odpovídá handlerům příjmu, které volají enqueue uvnitř transakce.
     */
    fun enqueue(item: OutboxItem): EnqueueResult = store.inTransaction { synchronized(this) { enqueueLocked(item) } }

    private fun enqueueLocked(item: OutboxItem): EnqueueResult {
        if (item.sizeBytes > limits.maxEventBytes) return EnqueueResult.OverQuota
        if (queuedBytes() + item.sizeBytes > limits.maxQueueBytes) return EnqueueResult.OverQuota
        val superseded = mutableListOf<String>()
        val isProjectionMutation = item.kind == Kinds.PROJECTION_UPSERT || item.kind == Kinds.PROJECTION_REMOVE
        if (item.kind in Kinds.supersedable || isProjectionMutation) {
            // Nahrazuje se jen to, co ještě neopustilo telefon; co už leží na cizím uzlu, vyřeší pořadí verzí u příjemce.
            // Zároveň nový upsert ruší neodeslaný PROJECTION_REMOVE stejného klíče a naopak (N-2).
            store.openItems().filter { existing ->
                existing.state == DeliveryState.QUEUED &&
                    existing.recipient == item.recipient &&
                    existing.objectKey == item.objectKey &&
                    (
                        (existing.kind == item.kind && existing.objectVersion < item.objectVersion) ||
                            (isProjectionMutation &&
                                existing.kind != item.kind &&
                                (existing.kind == Kinds.PROJECTION_UPSERT || existing.kind == Kinds.PROJECTION_REMOVE) &&
                                existing.createdAtMs <= item.createdAtMs)
                        )
            }.forEach {
                store.update(it.copy(state = DeliveryState.SUPERSEDED))
                superseded += it.eventId
            }
        }
        store.insert(item)
        return EnqueueResult.Queued(superseded)
    }

    /** Položky připravené k pokusu, v pořadí vzniku (stabilní pro jednoho příjemce). */
    fun due(nowMs: Long, recipient: String? = null, localPeers: Set<String> = emptySet()): List<OutboxItem> = synchronized(this) {
        val allItems = store.openItems()
        val newestOpenRemoveAt = HashMap<Pair<String, String>, Long>()
        for (it in allItems) {
            if (it.kind == Kinds.PROJECTION_REMOVE && it.state in open && (recipient == null || it.recipient == recipient)) {
                val key = it.recipient to it.objectKey
                val prev = newestOpenRemoveAt[key]
                if (prev == null || it.createdAtMs > prev) newestOpenRemoveAt[key] = it.createdAtMs
            }
        }
        allItems.filter {
            val isLocalFastTrack = it.state == DeliveryState.STORED_IN_PROPAGATION &&
                it.recipient in localPeers &&
                (inFlightLocalFastTrackUntil[it.eventId] ?: 0L) <= nowMs
            val isStoredRetry = it.state == DeliveryState.STORED_IN_PROPAGATION && it.nextAttemptAtMs <= nowMs
            val maskedByNewerRemove = it.kind == Kinds.PROJECTION_UPSERT &&
                newestOpenRemoveAt[it.recipient to it.objectKey]?.let { rmAt -> it.createdAtMs <= rmAt } == true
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
                store.update(it.copy(state = DeliveryState.HANDED_TO_TRANSPORT, attempts = attempts, nextAttemptAtMs = retryAt))
            }
            TransportResult.StoredInPropagation -> {
                // C-02: STORED po HANDED je výsledek téhož odeslání, ne další pokus.
                val attempts = if (it.state == DeliveryState.HANDED_TO_TRANSPORT) it.attempts else it.attempts + 1
                val retryAt = nowMs + limits.storedPropagationRetryMs
                store.update(it.copy(state = DeliveryState.STORED_IN_PROPAGATION, attempts = attempts, nextAttemptAtMs = retryAt))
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
     * Položka byla předána transportu a čeká se na výsledek: do [waitMs] se neodesílá znovu (bez duplicit v letu),
     * pak ji `due` vrátí k dalšímu pokusu. Stav zůstává „čeká na spojení“ – nic se netvrdí o doručení.
     */
    fun markAttempt(eventId: String, nowMs: Long, waitMs: Long) = synchronized(this) {
        val it = store.find(eventId) ?: return@synchronized
        if (it.state != DeliveryState.QUEUED && it.state != DeliveryState.HANDED_TO_TRANSPORT && it.state != DeliveryState.STORED_IN_PROPAGATION) return@synchronized
        inFlightLocalFastTrackUntil[eventId] = nowMs + waitMs
        store.update(it.copy(nextAttemptAtMs = nowMs + waitMs))
    }

    /** Přijetí ACK platí jen od příjemce dané události; cizí identita cizí událost nepotvrdí. */
    fun onAck(from: String, ack: Ack): Boolean = synchronized(this) {
        val it = store.find(ack.refEventId) ?: return@synchronized false
        if (it.recipient != from) return@synchronized false
        if (it.state == DeliveryState.ACKED) return@synchronized true
        return@synchronized when (ack.status) {
            Ack.Status.ACCEPTED, Ack.Status.DUPLICATE, Ack.Status.STALE -> {
                store.update(it.copy(state = DeliveryState.ACKED))
                if (it.kind == Kinds.PROJECTION_REMOVE) {
                    store.openItems().filter { old ->
                        old.state in open &&
                            old.kind == Kinds.PROJECTION_UPSERT &&
                            old.recipient == it.recipient &&
                            old.objectKey == it.objectKey &&
                            old.createdAtMs <= it.createdAtMs
                    }.forEach { old ->
                        store.update(old.copy(state = DeliveryState.SUPERSEDED))
                    }
                }
                true
            }
            Ack.Status.REJECTED if ack.reason == RejectReason.NOT_PERMITTED.name -> {
                // Oprávnění bylo odepřeno (např. příjemce vypnul příjem): ponecháme položku CANCELLED
                // a pro family.weight.push nemažeme contentHash (resync vyvolá až SNAPSHOT_REQUEST, R3-4).
                store.update(it.copy(state = DeliveryState.CANCELLED, lastError = ack.reason))
                if (it.kind != "family.weight.push") {
                    onPermissionDenied?.invoke(it.recipient, it.objectKey)
                }
                true
            }
            // Odmítnutí (jiný důvod) a mezera nejsou doručení: položka se zastaví s chybou, aplikace vygeneruje snapshot.
            Ack.Status.REJECTED, Ack.Status.NEED_SNAPSHOT -> {
                store.update(it.copy(state = DeliveryState.EXPIRED_NEEDS_SNAPSHOT, lastError = ack.reason ?: ack.status.name))
                pendingSnapshotResets += (it.recipient to it.objectKey)
                true
            }
        }
    }

    /** Odvolání před odesláním: zruší se čekající položky grantu. Vrací počet těch, které už opustily telefon. */
    data class CancelResult(val cancelled: Int, val alreadyLeft: Int)

    /** Open items plus parked permanent failures: both can still reach the recipient (the latter after a requeue). */
    private fun cancellable(): List<OutboxItem> =
        store.openItems() + store.all().filter { it.state == DeliveryState.FAILED_PERMANENT }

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
                DeliveryState.FAILED_PERMANENT -> {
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

    /** A5-9: Zruší všechny otevřené položky fronty pro odebraný kontakt. */
    fun cancelForRecipient(recipient: String): CancelResult = synchronized(this) {
        var c = 0; var left = 0
        val cancelledIds = mutableListOf<String>()
        cancellable().filter { it.recipient == recipient }.forEach {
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
                DeliveryState.FAILED_PERMANENT -> {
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
     * Nepotvrzený souhrn starší než TTL se nahradí aktuálním snapshotem. Revize plánů a odvolání zůstávají
     * čekat. Vrací klíče objektů, pro které má aplikace vygenerovat nový snapshot.
     */
    fun expireStale(nowMs: Long): List<Pair<String, String>> = synchronized(this) {
        val out = mutableListOf<Pair<String, String>>()
        if (pendingSnapshotResets.isNotEmpty()) {
            out += pendingSnapshotResets
            pendingSnapshotResets.clear()
        }
        store.openItems().filter {
            val ttl = when (it.state) {
                DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT -> limits.unackedSummaryTtlMs
                DeliveryState.STORED_IN_PROPAGATION -> limits.storedPropagationTtlMs
                else -> return@filter false
            }
            it.kind in Kinds.supersedable && nowMs - it.createdAtMs > ttl
        }
            .forEach {
                store.update(it.copy(state = DeliveryState.EXPIRED_NEEDS_SNAPSHOT))
                out += it.recipient to it.objectKey
            }
        out.distinct()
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
