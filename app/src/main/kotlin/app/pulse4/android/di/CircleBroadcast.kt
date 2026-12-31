package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleNote
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** Druh zadání kruhu: kde je uložený, jakou zprávou putuje a jak se čte. */
internal class CircleNoteType<T : CircleNote>(
    val key: String,
    val kind: String,
    val objectType: String,
    private val serializer: KSerializer<T>,
    val parse: (String) -> T?,
) {
    fun encode(state: CircleBroadcast.State<T>): String = json.encodeToString(CircleBroadcast.State.serializer(serializer), state)

    fun decode(raw: String?): CircleBroadcast.State<T>? =
        raw?.let { runCatchingCancellable { json.decodeFromString(CircleBroadcast.State.serializer(serializer), it) }.getOrNull() }

    /**
     * Změna identity [oldId] na [newId] v uloženém stavu [raw]; `null`, když se nic nemění. Nové identitě se zadání
     * pošle znovu; při změně vlastní identity ([own]) všem.
     */
    fun remap(raw: String?, oldId: String, newId: String, own: Boolean): String? {
        val state = decode(raw) ?: return null
        val next = CircleBroadcast.State(
            state.notes.mapValues { (_, stored) ->
                stored.copy(
                    from = if (stored.from == oldId) newId else stored.from,
                    sent = if (own) emptyMap() else stored.sent - oldId - newId,
                )
            },
        )
        return encode(next).takeIf { next != state }
    }

    private companion object {
        val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    }
}

/**
 * Rozeslání jednoho zadání kruhu ([CircleNote]) od správce členům a jeho příjem: společný cíl ([CircleGoalService])
 * a co se má v kruhu sdílet ([CircleSharingService]). Každý člen dostane platné znění jednou, i když přibyl později.
 */
internal class CircleBroadcast<T : CircleNote>(
    private val type: CircleNoteType<T>,
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    /** Smí z tohoto telefonu odejít zpráva o kruhu? (`GuardianConsentService.mayBroadcastGroup`) */
    private val mayBroadcast: (self: String, group: Group, nowMs: Long) -> Boolean,
    /** Zprávy pro členy čekají na odeslání. */
    private val onQueued: () -> Unit,
) {
    /** @property tries kolikrát po sobě člen totéž znění odmítl; další pokus se podle toho odkládá */
    @Serializable
    internal data class Sent(val rev: Long, val eventId: String, val atMs: Long, val done: Boolean = false, val tries: Int = 0)

    /** @property from správce, od kterého zadání přišlo; `null` = rozesílá ho tento telefon */
    @Serializable
    internal data class Stored<T>(@SerialName("goal") val note: T, val from: String? = null, val sent: Map<String, Sent> = emptyMap())

    /** Jména v JSON pocházejí od společného cíle a jsou uložená v telefonech, proto se nemění. */
    @Serializable
    internal data class State<T>(@SerialName("goals") val notes: Map<String, Stored<T>> = emptyMap())

    private val lock = Any()

    /** Stejné pořadí jako v [ContactMailboxService]: nejdřív transakce, potom zámek (příjem běží uvnitř transakce). */
    private fun <R> exclusively(block: () -> R): R =
        db().runInTransaction(java.util.concurrent.Callable { synchronized(lock) { block() } })

    private fun load(): State<T> = type.decode(settings.getRaw(type.key)) ?: State()

    private fun save(state: State<T>) = settings.put(type.key, type.encode(state))

    fun group(circleId: String): Group? = db().grants().group(circleId)?.json?.let { raw ->
        runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), raw) }.getOrNull()
    }

    fun stored(circleId: String): Stored<T>? = load().notes[circleId]

    /** Smí uživatel [self] zadání kruhu [group] nastavit a změnit? */
    fun canManage(self: String, group: Group, nowMs: Long = System.currentTimeMillis()): Boolean =
        takesPart(self, group) && CircleAdminPolicy.hasAuthority(group, self) && mayBroadcast(self, group, nowMs)

    fun takesPart(self: String, group: Group): Boolean = !group.dissolved && self in group.activeMembers

    fun change(circleId: String, nowMs: Long, next: (T?) -> T?): Result<Unit> = runCatchingCancellable {
        val self = selfId()
        val group = requireNotNull(group(circleId)) { "Unknown circle" }
        check(canManage(self, group, nowMs)) { "Only an admin may change what the circle was given" }
        exclusively {
            val state = load()
            val note = next(state.notes[circleId]?.note) ?: return@exclusively
            require(note.isValid) { "Invalid circle note" }
            save(State(state.notes + (circleId to Stored(note))))
        }
        maintain(nowMs)
        // Zadání je uložené, i když se odeslání nepodaří naplánovat; pak odejde při nejbližší synchronizaci.
        runCatchingCancellable { onQueued() }
    }

    /**
     * Spouští se před každou synchronizací: zapomene zadání kruhů, do kterých uživatel už nepatří, a členům, kteří
     * ještě nemají platné znění, ho zařadí do fronty. Tak ho dostane i člen přidaný nebo vrácený později.
     */
    fun maintain(nowMs: Long = System.currentTimeMillis()) {
        if (load().notes.isEmpty()) return
        val self = selfId()
        val reachable = db().contacts().allNow().mapTo(HashSet()) { it.identity }
        CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).mapTo(reachable) { it.identity }
        val messages = exclusively {
            val before = load()
            val queued = ArrayList<OutboxItem>()
            val notes = LinkedHashMap<String, Stored<T>>()
            for ((circleId, stored) in before.notes) {
                val row = db().grants().group(circleId) ?: continue
                val group = runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
                when {
                    // Nečitelný řádek kruhu není důvod zadání zapomenout.
                    group == null -> notes[circleId] = stored
                    !takesPart(self, group) -> Unit
                    !distributes(stored, group) || !canManage(self, group, nowMs) -> notes[circleId] = stored
                    else -> notes[circleId] = distribute(self, stored, group.activeMembers.filter { it != self && it in reachable }, nowMs, queued)
                }
            }
            if (notes != before.notes) save(State(notes))
            queued
        }
        messages.forEach(outbox::enqueueReplacing)
    }

    /** Zadání rozesílá správce, který ho nastavil; když jím už není, převezmou to zbývající správci. */
    private fun distributes(stored: Stored<T>, group: Group): Boolean =
        stored.from == null || !CircleAdminPolicy.hasAuthority(group, stored.from)

    private fun distribute(self: String, stored: Stored<T>, recipients: List<String>, nowMs: Long, queued: MutableList<OutboxItem>): Stored<T> {
        val sent = LinkedHashMap<String, Sent>()
        for (recipient in recipients) {
            val last = stored.sent[recipient]?.let(::withDeliveryState)
            if (last != null && isCurrent(last, stored.note.rev, nowMs)) {
                sent[recipient] = last
            } else {
                val item = message(self, recipient, stored.note, nowMs)
                queued += item
                sent[recipient] = Sent(stored.note.rev, item.eventId, nowMs, tries = if (last?.rev == stored.note.rev) last.tries + 1 else 0)
            }
        }
        return Stored(stored.note, from = null, sent = sent)
    }

    private fun row(sent: Sent) = db().outbox().find(sent.eventId)

    private fun withDeliveryState(sent: Sent): Sent =
        if (!sent.done && row(sent)?.state == DeliveryState.ACKED.name) sent.copy(done = true) else sent

    /**
     * Člen znění má, je na cestě, nebo se do fronty vrátí samo (nedostupný příjemce, starší verze aplikace, která druh
     * zprávy nezná). Ztracené se pošle znovu po [RETRY_MS]. Odmítnuté většinou předběhlo zprávu o členství, proto se
     * zkouší už za [REFUSED_RETRY_MS] a pak pokaždé čtyřikrát později, nejvýš po [RETRY_MS].
     */
    private fun isCurrent(sent: Sent, rev: Long, nowMs: Long): Boolean {
        val row = if (sent.done) null else row(sent)
        // „Nesmíš“ (člen o kruhu nebo o správci ještě neví) fronta ukládá jako zrušenou položku s důvodem.
        val refused = row?.state == DeliveryState.REJECTED_BY_PEER.name || row?.lastError == RejectReason.NOT_PERMITTED.name
        val wait = if (refused) (REFUSED_RETRY_MS shl (2 * sent.tries.coerceAtMost(MAX_TRIES))).coerceAtMost(RETRY_MS) else RETRY_MS
        val fresh = sent.done || nowMs - sent.atMs < wait
        return sent.rev == rev && (fresh || row?.let(::willArrive) == true)
    }

    private fun willArrive(row: OutboxRow): Boolean =
        row.state in WAITING || (row.state == DeliveryState.REJECTED_BY_PEER.name && row.lastError == RejectReason.UNKNOWN_SCHEMA.name)

    private fun message(self: String, recipient: String, note: T, nowMs: Long): OutboxItem {
        val wire = MessageBuilder(self).build(
            recipient = recipient,
            kind = type.kind,
            objectType = type.objectType,
            objectId = note.circleId,
            objectVersion = note.rev,
            payload = note.encode(),
            nowMs = nowMs,
        )
        return OutboxItem(
            eventId = wire.envelope.eventId, recipient = recipient, kind = type.kind,
            objectType = type.objectType, objectId = note.circleId, objectVersion = note.rev,
            grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
        )
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        type.kind to KindHandler { env, payload, _, nowMs ->
            // Hlavička musí mluvit o témže zadání jako obsah: podle ní se zpráva řadí a zahazuje jako zastaralá.
            val note = type.parse(payload)?.takeIf { env.objectId == it.circleId && env.objectVersion == it.rev }
            if (note == null || env.objectType != type.objectType) {
                HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            } else {
                receive(env.author, env.recipient, note, nowMs)
            }
        },
    )

    /** Zadání se bere jen od současného správce kruhu, ve kterém je i uživatel. */
    fun receive(author: String, self: String, note: T, nowMs: Long): HandlerResult = synchronized(lock) {
        val group = group(note.circleId)
        if (group == null || !takesPart(self, group) || !CircleAdminPolicy.hasAuthority(group, author)) {
            return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        val state = load()
        val known = state.notes[note.circleId]
        if (!note.plausibleAfter(known?.note, nowMs)) return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val next = when {
            note.supersedes(known?.note) -> Stored(note, from = author)
            // Totéž znění od jiného správce: zadání převzal po tom, kdo ho nastavil.
            note == known?.note && known.from != null && known.from != author -> known.copy(from = author)
            else -> return HandlerResult.Stale
        }
        save(State(state.notes + (note.circleId to next)))
        HandlerResult.Applied
    }

    companion object {
        internal const val RETRY_MS = 24L * 3600 * 1000
        internal const val REFUSED_RETRY_MS = 15L * 60 * 1000
        private const val MAX_TRIES = 5
        private val WAITING = setOf(
            DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.FAILED_PERMANENT,
        ).mapTo(HashSet()) { it.name }
    }
}
