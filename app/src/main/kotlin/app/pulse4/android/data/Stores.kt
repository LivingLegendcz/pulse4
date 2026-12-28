package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InFlight
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.OutboxStore
import app.pulse4.sync.PeerOutcome
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.SentLedger
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import app.pulse4.training.ChangeProposal
import app.pulse4.training.PlanHistory
import app.pulse4.training.PlanRejection
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanStore
import app.pulse4.training.ProposalRetention
import app.pulse4.training.ProposalStatus
import java.util.concurrent.Callable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull

/** Přijatá data a záznam přijetí se mění v jedné databázové transakci; ACK odchází až po commitu. */
class RoomReceiverStore(private val db: AppDatabase) : ReceiverStore {
    override fun <T> inTransaction(block: () -> T): T = db.runInTransaction(Callable { block() })

    override fun isVerifiedContact(identity: String) = db.contacts().count(identity) > 0
    override fun acceptsAckFrom(identity: String) =
        PendingContactRemovals.contains(db.settings().get(PendingContactRemovals.KEY), identity)

    /**
     * Review I-01: jen podepsaná změna klíče (ne osobní potvrzení ani náhrada zástupce) a jen dokud kontakt trvá.
     * Totéž platí pro člena společného kruhu, jehož klíč předal správce (review H2-V01): i jeho změnu klíče telefon
     * následuje, a dokud jeho nový klíč drží, smí mu bývalá identita oznámení zopakovat.
     */
    override fun followedIdentity(identity: String): Boolean {
        val aliases = IdentityAliasStore.load { key -> db.settings().get(key) }
        if (aliases.aliasOf(identity)?.kind != app.pulse4.sharing.IdentityChangeKind.SIGNED_ROTATION) return false
        val current = aliases.current(identity)
        return db.contacts().count(current) > 0 || CircleMemberKeys.decode(db.settings().get(CircleMemberKeys.KEY)).any { it.identity == current }
    }

    // Review H2-V01: a circle member whose key an admin passed on; read from the database inside the transaction.
    override fun kindsFromCircleMember(identity: String, selfId: String): Set<String> =
        CircleMemberKeys.kindsFrom(identity, selfId, db.settings().get(CircleMemberKeys.KEY)) {
            db.grants().groupsNow().mapNotNull { row ->
                runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
            }
        }
    // Review B-13: the newest message taken from any of them (receipts keep the newest one per author).
    override fun lastHeardFrom(identities: Set<String>): Long? = identities.mapNotNull { db.inbox().lastReceived(it) }.maxOrNull()

    // Tenth audit, follow-up: every message this phone took, and every exchange that reached somebody ([OwnPresence]).
    override fun lastThereBefore(beforeMs: Long): Long? = db.inbox().lastThereBefore(beforeMs)
    override fun receiptHash(eventId: String) = db.inbox().receiptHash(eventId)
    override fun legacyReceiptHash(eventId: String, author: String) = db.inbox().receiptHashBy(eventId, author)
    override fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long) =
        db.inbox().insertReceipt(ReceiptRow(eventId, contentHash, author, appliedAtMs))

    /** Verze objektu, nebo verze jeho odebrání (tombstone), pokud je vyšší – odvolaná data se starším upsertem nevrátí. */
    override fun objectVersion(author: String, objectType: String, objectId: String): Long? {
        val live = db.inbox().version(author, objectType, objectId)
        val removed = db.inbox().tombstoneVersion(author, objectType, objectId)
        return when {
            live == null -> removed
            removed == null -> live
            else -> maxOf(live, removed)
        }
    }

    override fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String) {
        db.inbox().putObject(ReceivedRow(author, objectType, objectId, version, payload))
        db.inbox().deleteTombstone(author, objectType, objectId)
    }

    override fun removeObject(author: String, objectType: String, objectId: String, version: Long) {
        db.inbox().removeObject(author, objectType, objectId)
        db.inbox().putTombstone(ReceivedTombstoneRow(author, objectType, objectId, version, System.currentTimeMillis()))
    }

    // Dotaz je v PlanDao: InboxDao mají testy jako ruční náhražky a nová povinná metoda by je rozbila.
    override fun objectIds(author: String, objectType: String): Collection<String> = db.plans().receivedObjectIds(author, objectType)
    override fun objectCount(author: String, objectType: String): Int = db.plans().receivedObjectCount(author, objectType)
    override fun removedCount(author: String, objectType: String): Int = db.plans().receivedTombstoneCount(author, objectType)

    override fun group(groupId: String): Group? =
        db.grants().group(groupId)?.let { Wire.json.decodeFromString(Group.serializer(), it.json) }

    // A copy without an author is this device's own combination (a merge): it is marked as changed here.
    override fun putGroup(group: Group) =
        db.grants().upsertGroup(groupRowWithOp(group, app.pulse4.sharing.CircleMerge.unchanged(group)))

    // Rows written before 0.2.16 carry neither an author nor a change; they count as a peer's copy, as before.
    override fun groupChangedLocally(groupId: String): Boolean =
        db.grants().group(groupId)?.let { groupJsonOp(it.json) != null } ?: false

    // The author is kept as an extra key of the stored JSON; Group decoders ignore unknown keys, and a local save
    // (which re-encodes the Group) drops it, so only a copy written by a peer carries one.
    override fun groupAuthor(groupId: String): String? =
        db.grants().group(groupId)?.let { row ->
            runCatchingCancellable {
                (Wire.json.parseToJsonElement(row.json) as? kotlinx.serialization.json.JsonObject)
                    ?.get(GROUP_AUTHOR_KEY)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
            }.getOrNull()
        }

    override fun putGroup(group: Group, author: String) {
        db.grants().upsertGroup(groupRowWithAuthor(group, author))
    }
}

class RoomOutboxStore(private val db: AppDatabase) : OutboxStore {
    override fun insert(item: OutboxItem) = db.outbox().insert(item.toRow())
    override fun update(item: OutboxItem) = db.outbox().update(item.toRow())
    override fun find(eventId: String) = db.outbox().find(eventId)?.toItem()
    override fun all() = db.outbox().all().map { it.toItem() }
    override fun openItems() = db.outbox().openRows().map { it.toItem() }
    override fun openBytes() = db.outbox().openBytes()
    override fun parkedItems() = db.outbox().parkedRows().map { it.toItem() }
    override fun <T> inTransaction(block: () -> T): T = db.runInTransaction(Callable { block() })

    override fun inFlight(): List<InFlight> = db.sharePlan().inFlight().mapNotNull { row ->
        val state = DeliveryState.entries.firstOrNull { it.name == row.state } ?: return@mapNotNull null
        InFlight(row.recipient, "${row.objectType}/${row.objectId}", row.objectVersion, row.kind, state)
    }

    override fun openFor(recipient: String, objectKey: String): List<OutboxItem> =
        db.sharePlan().openFor(recipient, objectKey.substringBefore('/'), objectKey.substringAfter('/')).map { it.toItem() }

    override fun snapshotResetsPending(): List<OutboxItem> =
        db.sharePlan().snapshotResetsPending(OutboxManager.SNAPSHOT_RESET_PENDING).map { it.toItem() }

    override val tracksPeerOutcomes: Boolean get() = true

    override fun onPeerOutcome(item: OutboxItem, outcome: PeerOutcome, nowMs: Long) =
        SentLedgerOutcomes.apply(db.inbox(), item, outcome, nowMs)

    private fun OutboxItem.toRow(): OutboxRow {
        val serializedGrantIds = effectiveGrantRefs.takeIf { it.isNotEmpty() }?.joinToString(",")
        return OutboxRow(
            eventId, recipient, kind, objectType, objectId, objectVersion, serializedGrantIds, wire,
            createdAtMs, state.name, attempts, nextAttemptAtMs, lastError,
        )
    }

    private fun OutboxRow.toItem(): OutboxItem {
        val refs = grantId?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        return OutboxItem(
            eventId, recipient, kind, objectType, objectId, objectVersion, refs.firstOrNull(), wire,
            createdAtMs, DeliveryState.valueOf(state), attempts, nextAttemptAtMs, lastError, refs,
        )
    }
}

/** Klíč stavu = `prefix + oblast`, aby se Garmin a Withings/Health Connect nepřepisovaly (prázdný prefix = Garmin). */
class RoomAreaStateStore(private val db: AppDatabase, private val prefix: String = "") : AreaStateStore {
    override fun get(area: SyncArea): AreaState =
        db.areaStates().get(prefix + area.name)?.let { AreaState(it.cursorMs, it.lastSuccessMs, it.lastAttemptMs, it.lastError, it.retryNotBeforeMs) } ?: AreaState()

    override fun put(area: SyncArea, state: AreaState) =
        db.areaStates().put(AreaStateRow(prefix + area.name, state.cursorMs, state.lastSuccessMs, state.lastAttemptMs, state.lastError, state.retryNotBeforeMs))
}

class RoomSentLedger(private val db: AppDatabase) : SentLedger {
    /** Otisk se vrací bez značky „čeká na potvrzení“; ta se promítne do [SentRecord.ackedVersion]. */
    override fun last(recipient: String, objectKey: String) =
        db.inbox().sent(recipient, objectKey)?.let { SentMarkers.decode(it.version, it.contentHash) }

    /** Zápis bez sledování potvrzení (váhy posílané dítěti, značky k opětovnému odeslání). */
    fun record(recipient: String, objectKey: String, version: Long, hash: String) =
        db.inbox().putSent(SentRow(recipient, objectKey, version, hash))
}

/**
 * Promítnutí odpovědi příjemce do evidence odeslaného. Týká se jen sdílených projekcí a kopií plánů a jen řádku,
 * který popisuje právě tu verzi, na kterou příjemce odpověděl, a ještě čeká na potvrzení.
 */
internal object SentLedgerOutcomes {
    /** Jak dlouho se příjemci znovu nenabízí obsah, který jeho aplikace odmítla z důvodu, jenž se opakováním nezmění. */
    const val REJECTED_RETRY_MS: Long = 7L * 24 * 3600 * 1000

    fun apply(dao: InboxDao, item: OutboxItem, outcome: PeerOutcome, nowMs: Long) {
        // Kopie plánu a odpovědi na návrhy vede plánovač ve stejné evidenci jako projekce (A-02).
        if (item.kind !in Kinds.supersedable && item.kind != Kinds.PROJECTION_REMOVE) return
        val row = dao.sent(item.recipient, item.objectKey) ?: return
        // Značka „novější verze odložena“ se zachovává: odpověď se týká verze, která je na cestě.
        val stored = SentMarkers.withoutDeferral(row.contentHash)
        if (row.version != item.objectVersion || !stored.startsWith(SentMarkers.PENDING_PREFIX)) return
        val hash = stored.removePrefix(SentMarkers.PENDING_PREFIX)
        val isRemoval = hash == SentMarkers.REMOVED
        fun put(version: Long, value: String) =
            dao.putSent(row.copy(version = version, contentHash = if (SentMarkers.isDeferred(row.contentHash)) SentMarkers.deferred(value) else value))
        when (outcome) {
            PeerOutcome.CONFIRMED -> put(row.version, hash)
            PeerOutcome.STALE -> afterStale(row.version, stored, nowMs).let { (version, value) -> put(version, value) }
            // Stejný obsah by příjemce odmítl znovu: nabídne se až po změně obsahu nebo po uplynutí lhůty.
            // Totéž platí, když příjemce obsah nesmí přijmout (vypnutý příjem, chybějící souhlas): řádek dřív zůstal
            // „na cestě“ ke zrušené položce, plánovač ho vyhodnotil jako neodeslaný a den nabízel každý den znovu.
            // Když příjemce příjem zapne, vyžádá si snapshot a evidence se vynuluje.
            PeerOutcome.REJECTED, PeerOutcome.NOT_PERMITTED ->
                put(row.version, if (isRemoval) SentMarkers.REMOVED else SentMarkers.retryAfter(nowMs + REJECTED_RETRY_MS, hash))
            // Žádost o nový snapshot řeší fronta sama.
            PeerOutcome.NEEDS_SNAPSHOT -> Unit
        }
    }

    /**
     * Verze a hodnota řádku po odpovědi „mám novější“ na zařazenou verzi [version] s uloženou hodnotou [stored].
     *
     * Příjemce má vyšší verzi, než evidujeme (např. po obnově ze zálohy): další pokus dostane verzi podle hodin, tedy
     * nad čímkoli, co dřív vzniklo. Je-li už naše verze takto vysoko, víc udělat nelze.
     *
     * Je-li verze podle hodin už z posledních dnů a příjemce odpověděl stejně, skok nepomáhá. Starší aplikace porovnává
     * kopii plánu podle čísla revize, ne podle verze zprávy, takže stejnou revizi (změna práva, nové odeslání po žádosti
     * o snapshot) odmítne vždy; totéž udělá příjemce s kopií označenou časem z budoucnosti. Další skok by stejný obsah
     * posílal v každém cyklu, proto se nabídne až po změně obsahu nebo po uplynutí lhůty. Odebrání se takto
     * neodkládá: to se musí zkoušet dál.
     */
    private fun afterStale(version: Long, stored: String, nowMs: Long): Pair<Long, String> {
        val hash = stored.removePrefix(SentMarkers.PENDING_PREFIX)
        val isRemoval = hash == SentMarkers.REMOVED
        return when {
            version >= nowMs -> version to hash
            !isRemoval && version >= nowMs - REJECTED_RETRY_MS -> version to SentMarkers.retryAfter(nowMs + REJECTED_RETRY_MS, hash)
            else -> nowMs to if (isRemoval) stored else SentMarkers.STALE
        }
    }
}

/** Stav plánů u vlastníka (autority). Oprávnění se odvozují z aktuálních účinných grantů a členství v kruzích (Audit H-3). */
@Suppress("TooManyFunctions") // úplná implementace [PlanStore]: revize, návrhy a jejich úklid
class RoomPlanStore(
    private val db: AppDatabase,
    private val effectiveGrantsProvider: (() -> List<ShareGrant>)? = null,
) : PlanStore {
    private val json = Wire.json

    override fun head(planId: String) = db.plans().head(planId)?.let { json.decodeFromString(PlanRevision.serializer(), it.json) }
    override fun revisions(planId: String) = db.plans().revisions(planId).map { json.decodeFromString(PlanRevision.serializer(), it.json) }

    /** Uloží novou hlavu plánu a smaže revize starší než okno [PlanHistory] (každá revize nese celý plán). */
    override fun saveRevision(r: PlanRevision) {
        db.plans().insertRevision(PlanRevisionRow(r.planId, r.revision, json.encodeToString(PlanRevision.serializer(), r)))
        db.plans().pruneRevisions(r.planId, PlanHistory.oldestKept(r.revision))
    }

    override fun saveProposal(p: ChangeProposal, status: ProposalStatus) =
        db.plans().putProposal(ProposalRow(p.id, p.planId, status.name, json.encodeToString(ChangeProposal.serializer(), p)))

    /**
     * Čas změny stavu a důvod zamítnutí se ukládají jako další klíče JSON návrhu ([PROPOSAL_AT_KEY],
     * [PROPOSAL_WHY_KEY]); kdo čte jen návrh, je přeskočí. Sloupec navíc by znamenal změnu schématu databáze.
     */
    override fun record(p: ChangeProposal, status: ProposalStatus, nowMs: Long, why: PlanRejection?) {
        val extra = buildMap {
            put(PROPOSAL_AT_KEY, JsonPrimitive(nowMs))
            if (why != null && status == ProposalStatus.REJECTED) put(PROPOSAL_WHY_KEY, JsonPrimitive(why.name))
        }
        val stored = JsonObject(json.encodeToJsonElement(ChangeProposal.serializer(), p).jsonObject + extra)
        db.plans().putProposal(ProposalRow(p.id, p.planId, status.name, stored.toString()))
    }

    override fun rejections(planId: String): Map<String, PlanRejection> =
        db.plans().decidedProposals(planId).filter { it.status == ProposalStatus.REJECTED.name }.mapNotNull { row ->
            PlanRejection.of((stored(row)?.get(PROPOSAL_WHY_KEY) as? JsonPrimitive)?.contentOrNull)?.let { row.id to it }
        }.toMap()

    override fun decided(planId: String, nowMs: Long): List<ProposalRetention.Decided> =
        db.plans().decidedProposals(planId).mapNotNull { row ->
            val obj = stored(row) ?: return@mapNotNull null
            val author = (obj["authorId"] as? JsonPrimitive)?.contentOrNull ?: return@mapNotNull null
            val at = (obj[PROPOSAL_AT_KEY] as? JsonPrimitive)?.longOrNull ?: nowMs.also {
                // Návrh vyřízený starší verzí čas nemá: doba uchování mu běží odteď.
                db.plans().putProposal(row.copy(json = JsonObject(obj + (PROPOSAL_AT_KEY to JsonPrimitive(it))).toString()))
            }
            ProposalRetention.Decided(row.id, author, at)
        }

    override fun deleteProposals(ids: Collection<String>) {
        ids.chunked(SQL_IN_CHUNK).forEach { db.plans().deleteProposals(it) }
    }

    /** Uložený návrh jako JSON objekt; vlastní odeslané návrhy (jiný tvar) a nečitelné řádky sem nepatří. */
    private fun stored(row: ProposalRow): JsonObject? =
        runCatchingCancellable { json.parseToJsonElement(row.json).jsonObject }.getOrNull()

    override fun proposal(id: String): Pair<ChangeProposal, ProposalStatus>? = db.plans().proposal(id)?.let(::decodeProposal)

    override fun proposals(planId: String): List<Pair<ChangeProposal, ProposalStatus>> =
        db.plans().proposalsFor(planId).mapNotNull(::decodeProposal)

    override fun planIds(): List<String> = db.plans().planIds()

    /** Návrh v plánu vlastníka; vlastní odeslané návrhy (stav `OUTGOING`) a nečitelné řádky sem nepatří. */
    private fun decodeProposal(row: ProposalRow): Pair<ChangeProposal, ProposalStatus>? {
        val status = ProposalStatus.entries.firstOrNull { it.name == row.status } ?: return null
        return runCatchingCancellable { json.decodeFromString(ChangeProposal.serializer(), row.json) }.getOrNull()?.let { it to status }
    }

    override fun rightOf(planId: String, authorId: String): PlanRight? {
        val ownerId = head(planId)?.ownerId
        val grants = effectiveGrantsProvider?.invoke()
            ?: db.grants().activeNow().mapNotNull { runCatchingCancellable { json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
        val allGroups = db.grants().groupsNow().mapNotNull { row ->
            runCatchingCancellable { json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
        }.associateBy { it.id }
        return grants
            .filter { g ->
                g.active &&
                    (ownerId == null || g.ownerId == ownerId) &&
                    authorId in MembershipPolicy.effectiveRecipients(g, g.groupId?.let(allGroups::get))
            }
            .mapNotNull { it.planRight(planId) }
            .maxByOrNull { it.ordinal }
    }
}

/** Klíč času poslední změny stavu v uloženém JSON návrhu (viz [RoomPlanStore.record]). */
internal const val PROPOSAL_AT_KEY = "_at"

/** Klíč důvodu zamítnutí ([PlanRejection]) v uloženém JSON návrhu. */
internal const val PROPOSAL_WHY_KEY = "_why"

private const val SQL_IN_CHUNK = 500

/** Key of the peer author kept in a stored circle's JSON (see [RoomReceiverStore.groupAuthor]). */
internal const val GROUP_AUTHOR_KEY = "_receivedFrom"

/** A circle row that records [author] as the authenticated peer who wrote this copy (audit 2026-12 (2)/(3)). */
internal fun groupRowWithAuthor(group: Group, author: String): GroupRow {
    val base = Wire.json.encodeToJsonElement(Group.serializer(), group) as kotlinx.serialization.json.JsonObject
    val withAuthor = kotlinx.serialization.json.JsonObject(base + (GROUP_AUTHOR_KEY to kotlinx.serialization.json.JsonPrimitive(author)))
    return GroupRow(group.id, group.version, withAuthor.toString())
}

/** Key of the change this device made last, kept in a locally saved circle's JSON (review B-03). */
internal const val GROUP_OP_KEY = "_op"

/**
 * A circle row saved by this device: no peer author, and [op] (the change against the copy stored before) next to
 * the circle, so that the membership update sent for it carries the change and not only the full state.
 */
internal fun groupRowWithOp(group: Group, op: app.pulse4.sharing.CircleOp?): GroupRow {
    val base = Wire.json.encodeToJsonElement(Group.serializer(), group) as kotlinx.serialization.json.JsonObject
    if (op == null) return GroupRow(group.id, group.version, base.toString())
    val withOp = kotlinx.serialization.json.JsonObject(
        base + (GROUP_OP_KEY to Wire.json.encodeToJsonElement(app.pulse4.sharing.CircleOp.serializer(), op)),
    )
    return GroupRow(group.id, group.version, withOp.toString())
}

/** The peer author recorded in a stored circle JSON ([GROUP_AUTHOR_KEY]), or `null` for a local copy. */
internal fun groupJsonAuthor(json: String): String? = runCatchingCancellable {
    (Wire.json.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject)
        ?.get(GROUP_AUTHOR_KEY)?.let { (it as? kotlinx.serialization.json.JsonPrimitive)?.content }
}.getOrNull()

/** The change recorded in a locally saved circle JSON ([GROUP_OP_KEY]), or `null`. */
internal fun groupJsonOp(json: String): app.pulse4.sharing.CircleOp? = runCatchingCancellable {
    (Wire.json.parseToJsonElement(json) as? kotlinx.serialization.json.JsonObject)
        ?.get(GROUP_OP_KEY)?.let { Wire.json.decodeFromJsonElement(app.pulse4.sharing.CircleOp.serializer(), it) }
}.getOrNull()
