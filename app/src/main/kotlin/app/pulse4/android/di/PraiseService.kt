package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sync.ActivityPraise
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Envelope
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OPEN_STATES
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.PeerCapabilityBook
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlinx.serialization.Serializable

/** Pochvala, kterou uživatel dal: platí, a jestli čeká, až bude mít druhý telefon verzi, která pochvaly zná. */
data class GivenPraise(val to: String, val activityId: String, val waitsForUpdate: Boolean)

/** Pochvala, kterou uživatel dostal za vlastní aktivitu. [repeated] = druhý ji mezitím vzal zpět a dal znovu. */
@Serializable
data class ReceivedPraise(val atMs: Long, val repeated: Boolean = false)

/**
 * Pochvala jedním klepnutím za aktivitu, kterou uživateli někdo poslal. Ví o ní jen ten, kdo chválí, a majitel
 * aktivity. Souhlas rodiče se nemění: dítě chválí jen v kruhu, který mu rodič schválil, nebo svého propojeného
 * rodiče ([mayPraise]), a přijímá se jen od toho, komu tento telefon aktivitu opravdu poslal ([receive]).
 */
class PraiseService internal constructor(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val consent: () -> GuardianConsentService,
    private val onQueued: () -> Unit = {},
) {
    /**
     * @property done majitel aktivity potvrdil, že toto znění má
     * @property again předcházelo mu jiné znění, které k majiteli mohlo dojít
     */
    @Serializable
    internal data class Given(
        val to: String,
        val id: String,
        val rev: Long,
        val on: Boolean,
        val event: String,
        val atMs: Long,
        val done: Boolean = false,
        val again: Boolean = false,
    )

    private val lock = Any()

    private fun load(): List<Given> = decode(settings.getRaw(KEY))

    /** Nejdřív transakce, potom zámek, stejně jako [CircleBroadcast]. */
    private fun <R> exclusively(block: () -> R): R =
        db().runInTransaction(java.util.concurrent.Callable { synchronized(lock) { block() } })

    private fun save(items: List<Given>) = settings.put(KEY, Wire.json.encodeToString(items.takeLast(MAX_KEPT)))

    /** Smí uživatel [self] pochválit člověka [author]? */
    fun mayPraise(self: String, author: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val inCircle = db().grants().groupsNow()
            .mapNotNull { row -> runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull() }
            .any { !it.dissolved && self in it.activeMembers && author in it.activeMembers && consent().mayBroadcastGroup(self, it, nowMs) }
        return inCircle || (db().contacts().count(author) > 0 && mayPraiseContact(self, author))
    }

    private fun mayPraiseContact(self: String, author: String): Boolean = when (consent().onboardingState(self)) {
        OnboardingState.ADULT -> true
        else -> consent().links().any { it.status == FamilyLinkStatus.VERIFIED && it.childId == self && it.parentId == author }
    }

    /** Pochválí aktivitu [activityId] od [author], nebo pochvalu vezme zpět ([on] `false`). */
    fun set(self: String, author: String, activityId: String, on: Boolean, nowMs: Long = System.currentTimeMillis()): Result<Unit> = runCatchingCancellable {
        check(!on || (holds(author, activityId) && mayPraise(self, author, nowMs))) { "Not allowed to praise" }
        // Zpráva, která telefon ještě neopustila, se jen stáhne: majitel aktivity by o pochvale nevěděl, ani kdyby přišla znovu.
        val unsent = if (on) null else load().firstOrNull { it.to == author && it.id == activityId && it.on && !it.again }?.let { g ->
            outbox.cancelWhere { it.eventId == g.event && (it.attempts == 0 || it.lastError == RejectReason.UNKNOWN_SCHEMA.name) }.firstOrNull()
        }
        val message = exclusively {
            val all = load()
            val last = all.firstOrNull { it.to == author && it.id == activityId }
            if ((last?.on ?: false) == on) return@exclusively null
            if (unsent != null && unsent.eventId == last?.event) {
                save(all.filter { it !== last })
                return@exclusively null
            }
            val item = message(self, author, ActivityPraise(activityId, maxOf(nowMs, (last?.rev ?: 0L) + 1), on), nowMs)
            save(all.filter { it !== last } + Given(author, activityId, item.objectVersion, on, item.eventId, nowMs, again = last != null))
            item
        }
        if (message != null) {
            outbox.enqueueReplacing(message)
            // Pochvala je uložená, i když se odeslání nepodaří naplánovat; pak odejde při nejbližší synchronizaci.
            runCatchingCancellable { onQueued() }
        }
    }

    private fun holds(author: String, activityId: String) = db().inbox().received(author, ACTIVITY, activityId) != null

    /** Co uživatel pochválil a nevzal zpět. */
    fun given(): List<GivenPraise> {
        val announced = PeerCapabilityBook(load = { settings.getRaw(PeerCapabilityExchange.KEY) }, save = {}).announcedKinds()
        return load().filter { it.on }.map { g ->
            val waits = !g.done && (announced[g.to]?.let { Kinds.ACTIVITY_PRAISE !in it } ?: awaitsUpdate(g))
            GivenPraise(g.to, g.id, waits)
        }
    }

    private fun awaitsUpdate(g: Given): Boolean = db().outbox().find(g.event)?.let {
        it.state == DeliveryState.REJECTED_BY_PEER.name && it.lastError == RejectReason.UNKNOWN_SCHEMA.name
    } == true

    /**
     * Spouští se před každou synchronizací: poznamená doručené a ztracené pošle po dni znovu, dokud uživatel aktivitu
     * ještě má, chválit smí a od pochvaly neuběhlo [GIVE_UP_MS].
     */
    fun maintain(self: String, nowMs: Long = System.currentTimeMillis()) {
        if (load().isEmpty()) return
        val messages = exclusively {
            val before = load()
            val queued = ArrayList<OutboxItem>()
            val next = before.mapNotNull { g ->
                val old = nowMs - g.rev > GIVE_UP_MS
                val state = if (g.done) null else db().outbox().find(g.event)?.state
                val held = holds(g.to, g.id)
                when {
                    !held && old -> null
                    state == DeliveryState.ACKED.name -> g.copy(done = true)
                    g.done || old || !held || nowMs - g.atMs < RETRY_MS || state in WAITING || awaitsUpdate(g) -> g
                    g.on && !mayPraise(self, g.to, nowMs) -> g
                    else -> message(self, g.to, ActivityPraise(g.id, g.rev, g.on), nowMs).let { queued += it; g.copy(event = it.eventId, atMs = nowMs) }
                }
            }.filter { it.on || !it.done }
            if (next != before) save(next)
            queued
        }
        messages.forEach(outbox::enqueueReplacing)
    }

    private fun message(self: String, to: String, praise: ActivityPraise, nowMs: Long): OutboxItem {
        val wire = MessageBuilder(self).build(
            recipient = to, kind = Kinds.ACTIVITY_PRAISE, objectType = ActivityPraise.OBJECT_TYPE, objectId = praise.activityId,
            objectVersion = praise.rev, payload = praise.encode(), nowMs = nowMs,
        )
        return OutboxItem(
            eventId = wire.envelope.eventId, recipient = to, kind = Kinds.ACTIVITY_PRAISE, objectType = ActivityPraise.OBJECT_TYPE,
            objectId = praise.activityId, objectVersion = praise.rev, grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
        )
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.ACTIVITY_PRAISE to KindHandler { env, payload, store, nowMs ->
            val praise = ActivityPraise.parse(payload)
                ?.takeIf { env.objectType == ActivityPraise.OBJECT_TYPE && env.objectId == it.activityId && env.objectVersion == it.rev }
            if (praise == null || !praise.isPlausible(nowMs)) HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD) else receive(env, praise, store, nowMs)
        },
    )

    /**
     * Pochvala se bere jen k vlastní aktivitě, kterou tento telefon odesílateli poslal: sdílení už prošlo pravidly
     * i souhlasem rodiče, a nikdo jiný o aktivitě vědět nemá. Zpět ji odesílatel smí vzít vždycky.
     */
    private fun receive(env: Envelope, praise: ActivityPraise, store: ReceiverStore, nowMs: Long): HandlerResult {
        val known = store.objectVersion(env.author, ActivityPraise.OBJECT_TYPE, praise.activityId)
        if (known != null && praise.rev <= known) return HandlerResult.Stale
        val held = db().inbox().received(env.author, ActivityPraise.OBJECT_TYPE, praise.activityId) != null
        if (!(held && !praise.given) && !sentTo(env.author, praise.activityId)) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        if (praise.given) {
            val note = ReceivedPraise(nowMs, repeated = known != null)
            store.putObject(env.author, ActivityPraise.OBJECT_TYPE, praise.activityId, praise.rev, Wire.json.encodeToString(note))
        } else {
            store.removeObject(env.author, ActivityPraise.OBJECT_TYPE, praise.activityId, praise.rev)
        }
        return HandlerResult.Applied
    }

    private fun sentTo(recipient: String, activityId: String): Boolean =
        !ImportService.isMultisportLegId(activityId) && db().activities().exists(activityId) && db().inbox().sent(recipient, "$ACTIVITY/$activityId") != null

    /** Nové pochvaly k oznámení; znovu daná po vzetí zpět se podruhé nehlásí. */
    fun news(nowMs: Long = System.currentTimeMillis()): List<ReceivedRow> = db().inbox().objectsNow(ActivityPraise.OBJECT_TYPE)
        .filter { row -> note(row)?.let { !it.repeated && nowMs - it.atMs < NEWS_MS } == true && db().activities().exists(row.objectId) }
        .sortedBy { it.version }

    companion object {
        /** Patří k identitě stejně jako [CircleGoalService.KEY]. Pochvaly přijaté od ostatních jsou mezi přijatými objekty. */
        const val KEY = "circles.praises"
        private const val ACTIVITY = "activity"
        private const val MAX_KEPT = 1_000
        private const val DAY_MS = 24L * 3600 * 1000
        internal const val RETRY_MS = DAY_MS
        internal const val GIVE_UP_MS = 30 * DAY_MS
        internal const val NEWS_MS = 7 * DAY_MS
        private val WAITING = (OPEN_STATES + DeliveryState.FAILED_PERMANENT).mapTo(HashSet()) { it.name }

        private fun note(row: ReceivedRow): ReceivedPraise? =
            runCatchingCancellable { Wire.json.decodeFromString<ReceivedPraise>(row.payload) }.getOrNull()

        internal fun decode(raw: String?): List<Given> =
            raw?.let { runCatchingCancellable { Wire.json.decodeFromString<List<Given>>(it) }.getOrNull() }.orEmpty()

        /** Majitel aktivity přešel z identity [oldId] na [newId]; `null`, když se nic nemění. */
        fun remap(raw: String?, oldId: String, newId: String): String? {
            val before = decode(raw)
            return if (before.none { it.to == oldId }) null else Wire.json.encodeToString(before.map { if (it.to == oldId) it.copy(to = newId) else it })
        }

        /** Aktivita [from] dostala nové číslo [to] (soubor z hodinek převzal účet): pochvaly za ni jdou s ní. */
        fun follow(db: AppDatabase, from: String, to: String) {
            val inbox = db.inbox()
            inbox.objectsNow(ActivityPraise.OBJECT_TYPE).filter { it.objectId == from }.forEach { row ->
                if (inbox.received(row.author, row.objectType, to) == null) inbox.putObject(row.copy(objectId = to))
                inbox.removeObject(row.author, row.objectType, from)
            }
        }
    }
}
