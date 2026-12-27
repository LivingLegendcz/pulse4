package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.CharterCrypto
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleAdmission
import app.pulse4.sharing.CircleAdmissions
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleHistory
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleOp
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.CircleSuccessionCheck
import app.pulse4.sharing.Group
import app.pulse4.sharing.SuccessionWitness
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Audit 2026-12 (4): receipts are keyed by (author, eventId). The event id travels in clear, so with a key of the event
 * id alone any verified contact could pre-register another author's id and make the real event an ID_CONFLICT.
 */
object ReceiptKey {
    const val SEPARATOR = "|"
    fun of(author: String, eventId: String): String = author + SEPARATOR + eventId
    fun prefix(author: String): String = author + SEPARATOR
}

enum class RejectReason {
    TOO_LARGE, MALFORMED, UNKNOWN_SCHEMA, AUTHOR_MISMATCH, WRONG_RECIPIENT, HASH_MISMATCH, EXPIRED,
    UNKNOWN_CONTACT, ID_CONFLICT, NOT_PERMITTED, INVALID_PAYLOAD,
}

/**
 * What a store does with a copy of a circle it cannot simply take: nothing verifies who administers the circle
 * ([CircleAdmission.UNVERIFIED]), or the copy comes from somebody who has no say in the copy the device keeps.
 */
enum class UncertainCircle {
    /** Not taken; the sender is told so. */
    REFUSE,

    /** Stored like any other copy (a store without a user to ask, or one that asks somebody else afterwards). */
    TAKE,

    /** Kept aside as an invitation ([ReceiverStore.putInvitation]) until the user decides. */
    ASK,
}

/** Lokální stav příjemce. Implementace musí `inTransaction` provést atomicky (Room: `withTransaction`). */
@Suppress("TooManyFunctions") // úložný port příjemce: transakce, příjmy, objekty a kruhy včetně auditních rozšíření
interface ReceiverStore {
    fun <T> inTransaction(block: () -> T): T
    fun isVerifiedContact(identity: String): Boolean

    /**
     * Identita, která už není kontaktem, ale ještě se po ní uklízí (odebraný kontakt, kterému jsme poslali žádosti
     * o odebrání dat a zrušení vazby): její potvrzení těchto žádostí se přijímají, žádná jiná zpráva od ní ne.
     */
    fun acceptsAckFrom(identity: String): Boolean = false

    /**
     * Review I-01: [identity] je bývalá identita kontaktu, který podepsaně změnil klíč, a kontakt pod novou identitou
     * trvá. Smí jen zopakovat oznámení o té změně (odpověď na první doručení se mohla ztratit, a odesílatel by se
     * jinak nikdy nedozvěděl, že ho kontakt následoval); žádná jiná zpráva od ní se nepřijímá.
     */
    fun followedIdentity(identity: String): Boolean = false

    /**
     * Review H2-V01: kinds taken from [identity] although it is not a contact, because an admin of a circle shared
     * with [selfId] passed on its key: [Kinds.circleScoped] while both are members, [Kinds.circleCleanup] for a while
     * after it left, nothing otherwise.
     */
    fun kindsFromCircleMember(identity: String, selfId: String): Set<String> = emptySet()

    /**
     * Review B-13: when this device last took a message from any of [identities] (`null` = never or unknown). A
     * takeover of a circle that this device never saw claimed is taken only when its admins were silent here too.
     */
    fun lastHeardFrom(identities: Set<String>): Long? = null

    /**
     * Tenth audit, follow-up: when this device itself was last there before [beforeMs]: it took a message from
     * somebody, or its exchange reached its server or a peer (`null` = not, as far as the store knows; also the
     * answer of a store that keeps no such record). An admin's own device tells by it whether a takeover finds it
     * away ([app.pulse4.sharing.CircleSuccessionCheck.wasAway]).
     */
    fun lastThereBefore(beforeMs: Long): Long? = null
    fun receiptHash(eventId: String): String?
    fun recordReceipt(eventId: String, contentHash: String, author: String, appliedAtMs: Long)

    /**
     * Audit 2026-12 (4): a receipt written before receipts were scoped by author ([ReceiptKey]) under the plain
     * [eventId], and only when [author] wrote it. A receipt of another author never answers for this one.
     */
    fun legacyReceiptHash(eventId: String, author: String): String? = null
    fun objectVersion(author: String, objectType: String, objectId: String): Long?
    fun putObject(author: String, objectType: String, objectId: String, version: Long, payload: String)

    /**
     * Odebere objekt. Implementace si musí zapamatovat [version] (tombstone) a [objectVersion] ji dál vracet,
     * jinak by pozdě doručený starší upsert odvolaná data znovu uložil.
     */
    fun removeObject(author: String, objectType: String, objectId: String, version: Long)

    /**
     * ID objektů typu [objectType], které od [author] právě držíme (bez odebraných). Slouží handlerům, které omezují,
     * kolik objektů smí jeden kontakt uložit; úložiště, které to neumí, nevrací nic a limit se neuplatní.
     */
    fun objectIds(author: String, objectType: String): Collection<String> = emptyList()

    /** How many objects of [objectType] from [author] are held; the same as [objectIds] counted, faster where it can be. */
    fun objectCount(author: String, objectType: String): Int = objectIds(author, objectType).size

    /** Kolik záznamů o odebraných objektech typu [objectType] od [author] držíme; úložiště bez evidence vrací 0. */
    fun removedCount(author: String, objectType: String): Int = 0
    fun group(groupId: String): Group?
    fun putGroup(group: Group)

    /**
     * Authenticated author of the stored copy of [groupId] when it came from a peer; `null` when unknown or written
     * locally. Lets a removal by a current admin win over a copy that the removed identity wrote (audit 2026-12 (2)).
     */
    fun groupAuthor(groupId: String): String? = null

    /**
     * Did this device change the stored copy of [groupId] itself (an own edit or a merge) since it last took a
     * peer's copy? Such a copy is never replaced as a whole by an update built on another base (review B-03).
     */
    fun groupChangedLocally(groupId: String): Boolean = groupAuthor(groupId).isNullOrBlank()

    /** Stores [group] as received from [author]. Implementations that can keep the author override this. */
    fun putGroup(group: Group, author: String) = putGroup(group)

    /**
     * Sixth audit (2): the cryptography that checks the signed admin history of a circle. Without it (`null`) no
     * copy of a circle counts as proven, so every first copy is one the store decides about ([uncertainCircle]).
     */
    val charterCrypto: CharterCrypto? get() = null

    /**
     * Sixth audit (2): what to do with [group] from [author] when the handler cannot decide by itself. Either nothing
     * proves that [author] administers the circle (it is older than the signed history, its admin took it over,
     * review B-13, or the copy came without a history), or ([replacesStored]) this device already keeps another
     * copy of the circle in which [author] has no say. The default refuses: such a copy is taken only by a store
     * that says how.
     */
    fun uncertainCircle(group: Group, author: String, replacesStored: Boolean): UncertainCircle = UncertainCircle.REFUSE

    /**
     * Tenth audit (35): the signed admin history this device keeps for [circleId], `null` when it keeps none (also
     * the answer of a store that keeps no histories). A copy of a circle the device already knows is judged with
     * it, not by the history its sender chose to show alone.
     */
    fun storedCharter(circleId: String): CircleCharter? = null

    /** Keeps [group] from [author] as an invitation the user has to confirm ([UncertainCircle.ASK]). */
    fun putInvitation(group: Group, author: String) = Unit

    /**
     * Je výjimka přechodná (DB zamčená/plná, I/O)? Taková zpráva se nesmí odmítnout ani potvrdit: odesílatel ji
     * zopakuje a propagation schránka ji nesmí smazat. Výchozí implementace pozná typické chyby úložiště podle typu.
     */
    fun isTransientFailure(e: Throwable): Boolean = TransientFailures.isTransient(e)
}

/** Heuristika pro přechodné chyby úložiště bez závislosti na Android API (SQLite/SQLCipher/Room, I/O). */
object TransientFailures {
    private val markers = listOf("SQLite", "SQLException", "Database", "IOException")

    fun isTransient(e: Throwable): Boolean {
        var cur: Throwable? = e
        var depth = 0
        while (cur != null && depth < 8) {
            if (cur is java.io.IOException) return true
            val name = cur.javaClass.name
            if (markers.any { name.contains(it) }) return true
            cur = cur.cause
            depth++
        }
        return false
    }
}

sealed interface HandlerResult {
    data object Applied : HandlerResult
    data object Stale : HandlerResult
    data object NeedSnapshot : HandlerResult
    data class Rejected(val reason: RejectReason) : HandlerResult
}

fun interface KindHandler {
    /** Voláno uvnitř transakce; změny stavu provádí jen zde. Nesmí vyvolat síťové operace. */
    fun handle(env: Envelope, payload: String, store: ReceiverStore, nowMs: Long): HandlerResult
}

fun interface AckSink {
    fun onAck(from: String, ack: Ack)
}

sealed interface Outcome {
    /** Aplikační ACK k odeslání *po* commitu transakce; `null` = neodpovídat (neověřený odesílatel). */
    val ack: WireMessage?

    data class Applied(override val ack: WireMessage?) : Outcome
    data class Duplicate(override val ack: WireMessage?) : Outcome
    data class Stale(override val ack: WireMessage?) : Outcome
    data class NeedSnapshot(override val ack: WireMessage?) : Outcome
    data class Rejected(val reason: RejectReason, override val ack: WireMessage?) : Outcome

    /**
     * Přechodná chyba (typicky DB): nic se neuložilo, neposílá se ACK ani odmítnutí a zpráva se nesmí smazat
     * ze schránky, aby ji šlo zpracovat znovu (odesílatel ji také zopakuje).
     */
    data class Retry(val cause: String) : Outcome { override val ack: WireMessage? = null }
    data object AckProcessed : Outcome { override val ack: WireMessage? = null }
}

/**
 * Příjem zprávy: podpis (autor) ověřil transport, zde se kontroluje shoda autora s obálkou, příjemce,
 * velikost, schéma, hash a oprávnění. Změna a záznam přijetí se uloží v jedné transakci; ACK odejde až po ní.
 */
class Receiver(
    private val selfId: String,
    private val store: ReceiverStore,
    private val handlers: Map<String, KindHandler>,
    private val ackSink: AckSink,
    private val limits: ProtocolLimits = ProtocolLimits(),
    private val builder: MessageBuilder = MessageBuilder(selfId),
) {
    /** @param authenticatedSource identita odesílatele ověřená transportní vrstvou (LXMF podpis). */
    fun receive(authenticatedSource: String, bytes: ByteArray, nowMs: Long): Outcome {
        if (bytes.size > limits.maxEventBytes) return reject(RejectReason.TOO_LARGE, authenticatedSource, null, nowMs)
        val msg = Wire.decode(bytes) ?: return Outcome.Rejected(RejectReason.MALFORMED, null)
        val env = msg.envelope

        // Pořadí kontrol: nejdřív identita, aby neověřený odesílatel nezískal žádnou odpověď.
        if (env.author != authenticatedSource) return Outcome.Rejected(RejectReason.AUTHOR_MISMATCH, null)
        if (!admits(authenticatedSource, env.kind)) return Outcome.Rejected(RejectReason.UNKNOWN_CONTACT, null)
        if (env.recipient != selfId) return reject(RejectReason.WRONG_RECIPIENT, authenticatedSource, env, nowMs)
        if (env.v > Wire.VERSION || env.v < 1) return reject(RejectReason.UNKNOWN_SCHEMA, authenticatedSource, env, nowMs)
        if (Wire.hashOf(msg.payload) != env.contentHash) return reject(RejectReason.HASH_MISMATCH, authenticatedSource, env, nowMs)
        env.expiresAtMs?.let { if (it < nowMs) return reject(RejectReason.EXPIRED, authenticatedSource, env, nowMs) }

        if (env.kind == Kinds.ACK) return handleAck(env, msg.payload, nowMs)
        val handler = handlers[env.kind] ?: return reject(RejectReason.UNKNOWN_SCHEMA, authenticatedSource, env, nowMs)

        // Atomicky: kontrola opakování + změna + záznam přijetí.
        // Výjimku uvnitř handleru necháme propadnout mimo transakci, aby DB provedla rollback částečných zápisů (Audit M-11).
        val result: Result = try {
            store.inTransaction {
                val receiptKey = ReceiptKey.of(env.author, env.eventId)
                val seen = store.receiptHash(receiptKey) ?: store.legacyReceiptHash(env.eventId, env.author)
                when {
                    // Audit 2026-12 (32, 42): kontakt mohl být odebrán mezi kontrolou výše a touto transakcí. Odebrání
                    // maže kontakt i jeho přijatá data v jedné transakci, takže tady už platí konečný stav.
                    !admits(authenticatedSource, env.kind) -> Result.Gone
                    seen != null && seen == env.contentHash -> Result.Dup
                    seen != null -> Result.Conflict
                    else -> {
                        val handled = handler.handle(env, msg.payload, store, nowMs)
                        when (handled) {
                            HandlerResult.Applied, HandlerResult.Stale -> {
                                store.recordReceipt(receiptKey, env.contentHash, env.author, nowMs)
                                if (handled == HandlerResult.Applied) Result.Ok else Result.StaleOk
                            }
                            // Bez záznamu přijetí: pozdější doručení chybějící revize může událost ještě aplikovat.
                            HandlerResult.NeedSnapshot -> Result.Gap
                            is HandlerResult.Rejected -> throw HandlerRejectedException(handled.reason)
                        }
                    }
                }
            }
        } catch (e: HandlerRejectedException) {
            Result.Reject(e.reason)
        } catch (e: Exception) {
            if (store.isTransientFailure(e)) Result.Transient(e.javaClass.simpleName) else Result.Reject(RejectReason.INVALID_PAYLOAD)
        }
        return when (result) {
            Result.Ok -> Outcome.Applied(ack(env, Ack.Status.ACCEPTED, null, nowMs))
            Result.StaleOk -> Outcome.Stale(ack(env, Ack.Status.STALE, null, nowMs))
            Result.Dup -> Outcome.Duplicate(ack(env, Ack.Status.DUPLICATE, null, nowMs))
            Result.Gap -> Outcome.NeedSnapshot(ack(env, Ack.Status.NEED_SNAPSHOT, null, nowMs))
            Result.Conflict -> reject(RejectReason.ID_CONFLICT, authenticatedSource, env, nowMs)
            Result.Gone -> Outcome.Rejected(RejectReason.UNKNOWN_CONTACT, null)
            is Result.Reject -> reject(result.reason, authenticatedSource, env, nowMs)
            is Result.Transient -> Outcome.Retry(result.cause)
        }
    }

    /**
     * Smí se od [source] přijmout zpráva druhu [kind]? Od ověřeného kontaktu cokoli; od odebraného kontaktu, po kterém
     * se ještě uklízí, jen potvrzení našich zpráv; od bývalé identity kontaktu, který podepsaně změnil klíč, jen
     * zopakované oznámení o té změně (review I-01: dál projde stejnými kontrolami, na odmítnutí se jí neodpovídá,
     * protože [reject] odpovídá jen kontaktu a členu kruhu, a platnost změny řeší obsluha); od člena společného kruhu,
     * jehož klíč předal správce, jen provoz kruhu ([ReceiverStore.kindsFromCircleMember], review H2-V01). Jediné
     * místo, které o přijetí podle odesílatele rozhoduje: volá se před transakcí (neznámý odesílatel nestojí zápis
     * a nedostane odpověď) a znovu uvnitř ní, kde už nemůže proběhnout souběžné odebrání kontaktu ani člena kruhu
     * (audit 2026-12 (32, 42)).
     */
    private fun admits(source: String, kind: String): Boolean =
        store.isVerifiedContact(source) ||
            (kind == Kinds.ACK && store.acceptsAckFrom(source)) ||
            (kind == Kinds.IDENTITY_ROTATE && store.followedIdentity(source)) ||
            // Review H2-V01: a circle member whose key an admin passed on sends circle traffic only.
            kind in store.kindsFromCircleMember(source, selfId)

    private sealed interface Result {
        data object Ok : Result
        data object StaleOk : Result
        data object Dup : Result
        data object Gap : Result
        data object Conflict : Result

        /** Odesílatel přestal být kontaktem dřív, než se zpráva stihla zapsat. */
        data object Gone : Result
        data class Reject(val reason: RejectReason) : Result
        data class Transient(val cause: String) : Result
    }

    private class HandlerRejectedException(val reason: RejectReason) : RuntimeException()

    private fun handleAck(env: Envelope, payload: String, nowMs: Long): Outcome {
        val ack = runCatchingCancellable { Wire.json.decodeFromString<Ack>(payload) }.getOrNull()
            ?: return Outcome.Rejected(RejectReason.INVALID_PAYLOAD, null)
        // Deduplikace příchozích ACK proti replay útokům (Audit M-11).
        val dedup = try { store.inTransaction {
            val receiptKey = ReceiptKey.of(env.author, env.eventId)
            val seen = store.receiptHash(receiptKey) ?: store.legacyReceiptHash(env.eventId, env.author)
            when {
                // Audit 2026-12 (32, 42): stejná kontrola jako u ostatních zpráv, až nad konečným stavem kontaktů.
                !admits(env.author, Kinds.ACK) -> Result.Gone
                seen != null && seen == env.contentHash -> Result.Dup
                seen != null -> Result.Conflict
                else -> {
                    store.recordReceipt(receiptKey, env.contentHash, env.author, nowMs)
                    Result.Ok
                }
            }
        } } catch (e: Exception) {
            if (store.isTransientFailure(e)) return Outcome.Retry(e.javaClass.simpleName)
            throw e
        }
        return when (dedup) {
            Result.Ok -> {
                ackSink.onAck(env.author, ack)
                Outcome.AckProcessed
            }
            Result.Dup -> Outcome.Duplicate(null)
            Result.Gone -> Outcome.Rejected(RejectReason.UNKNOWN_CONTACT, null)
            else -> Outcome.Rejected(RejectReason.ID_CONFLICT, null)
        }
    }

    private fun reject(reason: RejectReason, to: String, env: Envelope?, nowMs: Long): Outcome.Rejected {
        // Na vlastní chybné zprávy odpovídáme jen ověřenému kontaktu a jen když známe ID události.
        val canReply = env != null && reason != RejectReason.WRONG_RECIPIENT &&
            (store.isVerifiedContact(to) || Kinds.ACK in store.kindsFromCircleMember(to, selfId))
        return Outcome.Rejected(reason, if (canReply) ack(env, Ack.Status.REJECTED, reason.name, nowMs) else null)
    }

    private fun ack(env: Envelope, status: Ack.Status, reason: String?, nowMs: Long): WireMessage =
        builder.build(
            recipient = env.author, kind = Kinds.ACK, objectType = "ack", objectId = env.eventId,
            objectVersion = 0, payload = Wire.json.encodeToString(Ack(env.eventId, status, reason)), nowMs = nowMs,
        )
}

/** Years a daily projection may name. */
private val PLAUSIBLE_YEARS = 1900..2200

/**
 * Audit 2026-12-23 (10, finding 34): a daily projection is named by its day ([ShareBuilder] sends
 * `LocalDate.toString()`). Any other id is refused, so the per-sender bound counts real days only, and the same
 * day cannot be stored again under another spelling.
 */
private fun plausibleDay(objectId: String): Boolean {
    val day = runCatchingCancellable { java.time.LocalDate.parse(objectId) }.getOrNull() ?: return false
    return day.toString() == objectId && day.year in PLAUSIBLE_YEARS
}

/** Vestavěné obsluhy druhů událostí, které nepotřebují znalost plánů. */
object BuiltInHandlers {
    private val json = Json { ignoreUnknownKeys = true }
    private val allowedProjectionTypes = setOf("daily", "activity")

    /** About a century of days, and of activities at several a day: far above any real history of one person. */
    private const val MAX_DAILY_OBJECTS = 36_600
    private const val MAX_OTHER_OBJECTS = 100_000


    /**
     * Co smí autor u příjemce odebrat: své projekce a kopii svého plánu (odvolané právo k plánu, A-02). Klíč úložiště
     * obsahuje autora, takže nikdo nemůže odebrat cizí objekt. Starší verze aplikace odebrání plánu odmítnou jako
     * neplatné; kopii plánu ale nikde nezobrazovaly.
     */
    private val removableTypes = allowedProjectionTypes + "plan"

    /**
     * Projekce o autorovi smí publikovat jen on sám: klíč úložiště vždy obsahuje autora z ověřené obálky,
     * takže cizí objekt nelze přepsat. Starší verze nikdy nevrací stav zpět.
     */
    val projectionUpsert = KindHandler { env, payload, store, _ ->
        if (env.objectType !in allowedProjectionTypes || env.objectId.isBlank() || env.objectId.length > 128) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (env.objectType == "daily" && !plausibleDay(env.objectId)) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (runCatchingCancellable { json.parseToJsonElement(payload) }.isFailure) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val cur = store.objectVersion(env.author, env.objectType, env.objectId)
        if (cur != null && env.objectVersion <= cur) return@KindHandler HandlerResult.Stale
        // Audit 2026-12-22 (9, finding 43): one sender keeps a bounded number of objects of each type here. A new object
        // over the bound is refused; updates of held objects still go through.
        if (cur == null && store.objectCount(env.author, env.objectType) >= (if (env.objectType == "daily") MAX_DAILY_OBJECTS else MAX_OTHER_OBJECTS)) {
            return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        store.putObject(env.author, env.objectType, env.objectId, env.objectVersion, payload)
        HandlerResult.Applied
    }

    val projectionRemove = KindHandler { env, _, store, _ ->
        if (env.objectType !in removableTypes || env.objectId.isBlank() || env.objectId.length > 128) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val cur = store.objectVersion(env.author, env.objectType, env.objectId)
        if (cur != null && env.objectVersion < cur) return@KindHandler HandlerResult.Stale
        // Odebrání objektu, který tu nikdy nebyl, se musí zapamatovat (starší upsert může dorazit až po něm), ale
        // jen ve stejných mezích, jaké mají objekty samy: den musí být skutečný den a záznamů je omezený počet.
        if (cur == null) {
            if (env.objectType == "daily" && !plausibleDay(env.objectId)) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            val bound = if (env.objectType == "daily") MAX_DAILY_OBJECTS else MAX_OTHER_OBJECTS
            if (store.removedCount(env.author, env.objectType) >= bound) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        store.removeObject(env.author, env.objectType, env.objectId, env.objectVersion)
        HandlerResult.Applied
    }

    /**
     * Změnu členství podepisuje správce nebo cíl probíhajícího předání; samo o sobě nerozšiřuje souhlas vlastníků dat.
     *
     * Review B-03: an update that carries its author's change ([CircleWire.OP_KEY]) is merged into the stored copy
     * ([CircleMerge]) instead of replacing it, so concurrent edits of two admins converge and a removal is never
     * undone by a copy built before it. An update without one (an older release) is taken by version as before.
     * Review B-08 (rest): a plain member may send one change, its own departure ([CircleOp.isLeaveOf]).
     */
    val membershipUpdate = KindHandler { env, payload, store, nowMs -> circleUpdate.handle(env, payload, ClaimSight(store, nowMs), nowMs) }

    /**
     * Review B-13: notes since when this device holds a member's open claim on a circle, whatever message brought
     * it. The time the admins get to keep their role is counted from that moment on this device, by its own clock
     * ([CircleSuccessionCheck.acceptTakeover]); the dates a claimant writes into its claim cannot shorten it.
     *
     * Ninth audit (5, 7): the moment is noted again whenever the copy before did not hold this very claim open.
     * The mark used to be written once and never again, so a claim that an admin had kept, or that another claim
     * had replaced, came back with the wait it had served the first time: a member re-sent its old claim and took
     * the circle over at once.
     */
    private class ClaimSight(private val store: ReceiverStore, private val nowMs: Long) : ReceiverStore by store {
        private fun note(before: Group?, group: Group) {
            val claim = group.adminClaim?.takeIf { it.keptBy == null } ?: return
            val key = claimKey(group.id, claim)
            val heldOpen = before?.adminClaim?.let { it.keptBy == null && it.sameAs(claim) } == true
            if (!heldOpen || store.objectVersion(claim.claimantId, CLAIM_SEEN_TYPE, key) == null) {
                store.removeObject(claim.claimantId, CLAIM_SEEN_TYPE, key, nowMs)
            }
        }

        override fun putGroup(group: Group) {
            val before = store.group(group.id)
            store.putGroup(group)
            note(before, group)
        }

        override fun putGroup(group: Group, author: String) {
            val before = store.group(group.id)
            store.putGroup(group, author)
            note(before, group)
        }

        override fun putInvitation(group: Group, author: String) {
            val before = store.group(group.id)
            store.putInvitation(group, author)
            note(before, group)
        }
    }

    /**
     * Object type of the marks that keep since when this device holds a claim open: author = the claimant, id =
     * [claimKey], version = that time.
     */
    const val CLAIM_SEEN_TYPE = "circle_claim_seen"

    /**
     * Object type of the marks the claimant's own device writes when it takes a circle over: author = an admin that
     * this takeover replaced, id = [claimKey] of the claim, version = when. Only such an admin can still keep the
     * role afterwards ([lateKeep]) and gets the circle back ([CircleSuccession.giveBack]); ninth audit, 1 and 6.
     */
    const val TAKEOVER_REPLACED_TYPE = "circle_takeover_replaced"

    /**
     * Object type of the marks that an admin kept its role after this device, the claimant, had taken the circle
     * over: author = that admin, version = when the word arrived. The app then gives the circle back
     * ([CircleSuccession.giveBack]).
     */
    const val KEPT_LATE_TYPE = "circle_claim_kept_late"

    /**
     * Object type of the marks that this device itself followed a takeover of a circle: author = an admin the
     * takeover replaced, id = the circle, version = when. A copy such an admin still sends as admin (its phone came
     * back and has not followed yet) is the circle as it was, not another version of it: the user is not asked to
     * switch to it ([fromOutsider]).
     */
    const val REPLACED_TYPE = "circle_admin_replaced"

    /**
     * Object type of the marks an admin's own device writes when the claimant's takeover reached it and found it
     * away ([CircleSuccessionCheck.wasAway]): author = the claimant, id = [claimKey], version = when. Only such a
     * takeover is followed there, after the wait; a claim without the mark is answered by the device being there
     * (tenth audit, follow-up to 6 and 7).
     */
    const val TAKEOVER_CROSSED_TYPE = "circle_takeover_crossed"

    /** The id of a mark about [claim] on the circle [circleId]. */
    fun claimKey(circleId: String, claim: AdminClaim): String = "$circleId|${claim.claimedAtMs}"

    private val circleUpdate = KindHandler { env, payload, store, nowMs ->
        val decoded = runCatchingCancellable { json.decodeFromString<Group>(payload) }.getOrNull()
            ?: return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val idOk = decoded.id.isNotBlank() && decoded.id == env.objectId
        if (!idOk || decoded.version <= 0L || decoded.version >= Long.MAX_VALUE) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (!decoded.dissolved && decoded.effectiveAdmins.isEmpty()) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        if (!decoded.members.containsAll(decoded.invited)) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        if (!CircleHistory.wellFormed(decoded)) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val op = when (val read = CircleWire.readOp(payload)) {
            CircleWire.OpRead.None -> null
            CircleWire.OpRead.Malformed -> return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            is CircleWire.OpRead.Present -> read.op
        }
        val existing = store.group(decoded.id)
        val g = if (op == null) CircleMerge.carryInvited(decoded, existing) else decoded
        if (existing != null) {
            if (g.version - existing.version > CircleAdminPolicy.MAX_VERSION_STEP) {
                return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            }
            // Audit 2026-12: an identity listed in admins but no longer a member (removed) has no authority.
            if (CircleAdminPolicy.hasAuthority(existing, env.author)) {
                // A removal of the stored copy's author at a lower version needs no rule of its own here (audit
                // 2026-12 (2)): the merge joins what the update knows about members, so the removal is applied.
                if (op != null) {
                    val merged = CircleMerge.merge(existing, !store.groupChangedLocally(g.id), g, op, author = env.author)
                    return@KindHandler when (merged.kind) {
                        CircleMerge.Kind.UNCHANGED -> HandlerResult.Stale
                        CircleMerge.Kind.TAKEN -> HandlerResult.Applied.also { store.putGroup(merged.group, env.author) }
                        // A merged copy is this device's own combination: it is stored without a peer as its author.
                        CircleMerge.Kind.MERGED -> HandlerResult.Applied.also { store.putGroup(merged.group) }
                    }
                }
                // An update without a change (an older release) is taken by version.
                if (g.version <= existing.version &&
                    !CircleAdminPolicy.removalSupersedes(existing, store.groupAuthor(g.id), g, env.author)
                ) {
                    return@KindHandler HandlerResult.Stale
                }
            } else {
                // Reviews B-08 and B-13: what a plain member may change by itself (leave, claim, take over).
                if (op != null) {
                    plainMemberChange(env, existing, op, store, nowMs)?.let { return@KindHandler it }
                    followTakeover(env, existing, g, op, payload, store, nowMs)?.let { return@KindHandler it }
                }
                val handover = existing.pendingAdminHandover
                val validHandover = handover != null &&
                    handover.targetMemberId == env.author &&
                    nowMs <= handover.expiresAtMs &&
                    handover.initiatedBy in existing.effectiveAdmins &&
                    env.author in existing.members
                if (!validHandover) return@KindHandler fromOutsider(env, g, existing, payload, store)
                if (g.version <= existing.version) return@KindHandler HandlerResult.Stale
                // The handover result is exactly one step on the stored copy (audit 2026-12 (2): no version jump).
                if (g.version != existing.version + 1) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                val expectedKeep = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = false)
                val expectedRemove = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = true)
                // Review B-03: the history of both copies is joined when stored, so it does not have to agree here.
                val matchesKeep = expectedKeep != null && CircleHistory.sameExceptHistory(g, expectedKeep.copy(version = g.version))
                val matchesRemove = expectedRemove != null && CircleHistory.sameExceptHistory(g, expectedRemove.copy(version = g.version))
                if (!matchesKeep && !matchesRemove) {
                    return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                }
            }
        } else {
            if (g.version > CircleAdminPolicy.MAX_VERSION_STEP) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            return@KindHandler firstCopy(env, g, payload, store)
        }
        // A copy taken by version (older release, handover result) never forgets a removal or demotion this device
        // knows of. Tenth audit (5): and it adds nothing to the history but the step this device counts itself. Such
        // a copy is compared without its history, so the member a circle was being handed to (no admin yet) could
        // write any count next to any name ([CircleHistory.carryKnown]).
        // It says nothing about a succession claim either (ninth audit, 4): the claim this device holds
        // stays, and an admin on an older release, which cannot keep the role with a tap, ends it by its change.
        val whole = CircleSuccessionCheck.wholeCopy(
            CircleHistory.carryKnown(g, existing), existing,
            // Tenth audit (6, 7): also the member that just took the circle from its admin's hands: an admin is there.
            keptBy = env.author.takeIf { CircleAdminPolicy.hasAuthority(existing, it) || CircleAdminPolicy.hasAuthority(g, it) },
        )
        store.putGroup(whole, env.author)
        HandlerResult.Applied
    }

    /**
     * Sixth audit (2, 28, 30): the check every first copy of a circle passes, whatever message brings it
     * ([CircleAdmissions.firstCopy]). The sender is a contact only when the user paired with it in person; a member
     * whose key an admin merely passed on is none.
     */
    fun admission(env: Envelope, g: Group, payload: String, store: ReceiverStore): CircleAdmission =
        CircleAdmissions.firstCopy(
            g, env.author, env.recipient, CircleWire.readCharter(payload), store.charterCrypto, store.isVerifiedContact(env.author),
        )

    /**
     * The first copy of a circle this device does not know. It used to be taken from any contact that called itself
     * admin in it, so whoever knew the id of a circle could get in before its real admin (sixth audit, 2).
     */
    private fun firstCopy(env: Envelope, g: Group, payload: String, store: ReceiverStore): HandlerResult =
        when (admission(env, g, payload, store)) {
            // Ninth audit (4): a first copy never brings an open succession claim; nobody judged it here.
            CircleAdmission.VERIFIED -> HandlerResult.Applied.also { store.putGroup(CircleSuccessionCheck.wholeCopy(g, null), env.author) }
            CircleAdmission.UNVERIFIED -> askStore(env, g, store, replacesStored = false)
            CircleAdmission.REFUSED -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }

    private fun askStore(env: Envelope, sent: Group, store: ReceiverStore, replacesStored: Boolean): HandlerResult {
        val g = CircleSuccessionCheck.wholeCopy(sent, null)
        return when (store.uncertainCircle(g, env.author, replacesStored)) {
            UncertainCircle.TAKE -> HandlerResult.Applied.also { store.putGroup(g, env.author) }
            UncertainCircle.ASK -> HandlerResult.Applied.also { store.putInvitation(g, env.author) }
            UncertainCircle.REFUSE -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
    }

    /**
     * A copy of a circle this device knows, from somebody who has no say in the stored copy. It used to be refused
     * without a word, which is what made a squatted circle final: the real admin could never get through. Now:
     * - when this device is no member of the stored copy any more (it left or was removed) and the signed history
     *   proves the sender an admin, the copy is taken: an admin this device never heard of can add it back;
     * - any other copy that could be a first copy is handed to the store as one the user may switch to
     *   ([ReceiverStore.uncertainCircle] with `replacesStored`); the default store refuses it as before.
     */
    @Suppress("ReturnCount")
    private fun fromOutsider(env: Envelope, g: Group, existing: Group, payload: String, store: ReceiverStore): HandlerResult {
        val admission = admission(env, g, payload, store)
        if (admission == CircleAdmission.REFUSED || existing.dissolved) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        if (admission == CircleAdmission.VERIFIED && env.recipient !in existing.members) {
            // Tenth audit (35): the sender is proven by the history it shows. A former admin shows the one from
            // before it lost the role; what this device itself knows (its copy, the history it keeps) decides.
            val stillAdmin = CircleAdmissions.provesToKnown(
                existing, env.author, store.storedCharter(g.id), CircleWire.readCharter(payload), store.charterCrypto,
            )
            if (!stillAdmin) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            store.putGroup(CircleSuccessionCheck.wholeCopy(CircleHistory.carry(g, existing), existing), env.author)
            return HandlerResult.Applied
        }
        // Review B-13: an admin this device saw replaced by a takeover sends the circle as it was before.
        val replaced = env.recipient in existing.members && store.objectVersion(env.author, REPLACED_TYPE, existing.id) != null
        if (replaced) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        return askStore(env, g, store, replacesStored = true)
    }

    /**
     * A membership change of the author, who has no authority on [existing], that other devices still take: its own
     * departure (review B-08, rest), a claim of a circle whose admins went silent, and the takeover after the claim
     * (review B-13, [CircleSuccession]). The result is this device's own combination (stored without a peer as its
     * author), so an admin that is still there sends it on. `null` = none of these.
     */
    @Suppress("ReturnCount")
    private fun plainMemberChange(env: Envelope, existing: Group, op: CircleOp, store: ReceiverStore, nowMs: Long): HandlerResult? {
        val author = env.author
        if (op.isLeaveOf(author)) {
            if (author !in existing.members) return HandlerResult.Stale
            store.putGroup(CircleAdminPolicy.withoutMember(existing, author))
            return HandlerResult.Applied
        }
        CircleSuccessionCheck.keepIn(op, author)?.let { kept -> return lateKeep(env, existing, kept, store, nowMs) }
        val claim = CircleSuccessionCheck.claimIn(op, author) ?: CircleSuccessionCheck.passedOnClaimIn(op, author)
        val basis = CircleSuccessionCheck.takeoverIn(op, author)
        if (claim == null && basis == null) return null
        if (ClaimMarks.noteUnmarked(existing, store, nowMs)) return HandlerResult.Stale
        val result = when {
            claim != null -> CircleSuccessionCheck.acceptClaim(existing, claim, author, witness(env, existing, claim, store), nowMs)
            basis != null -> takenOrNoted(env, existing, basis, store, nowMs)
            else -> return null
        } ?: return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        if (result == existing) return HandlerResult.Stale
        if (CircleAdminPolicy.hasAuthority(result, author)) noteReplaced(existing, result, store, nowMs)
        store.putGroup(result)
        return HandlerResult.Applied
    }

    /** The marks of [CLAIM_SEEN_TYPE] and [TAKEOVER_CROSSED_TYPE] as the handlers read, repair and write them. */
    private object ClaimMarks {
        /** Since when this device holds [claim] open on the circle [circleId], by the mark it wrote itself. */
        fun seenAt(circleId: String, claim: AdminClaim, store: ReceiverStore): Long? =
            store.objectVersion(claim.claimantId, CLAIM_SEEN_TYPE, claimKey(circleId, claim))

        /**
         * Ninth audit (5, 7): the stored copy holds an open claim, and this device does not know since when (the copy
         * was stored by a path that wrote no mark, or the marks did not come with a restored backup). Without the mark
         * nothing has been waited, so the claim counts as held from now. `true` = the mark was written; the message
         * that brought it up is answered as stale, so that the mark is kept, and its sender repeats it.
         */
        fun noteUnmarked(existing: Group, store: ReceiverStore, nowMs: Long): Boolean {
            val unmarked = existing.adminClaim?.takeIf { it.keptBy == null && seenAt(existing.id, it, store) == null }
            unmarked?.let { store.removeObject(it.claimantId, CLAIM_SEEN_TYPE, claimKey(existing.id, it), nowMs) }
            return unmarked != null
        }

        /**
         * Tenth audit, follow-up: on the device of an admin of [existing], a takeover on [basis] that is not followed
         * now is noted when it finds the device away ([CircleSuccessionCheck.wasAway]); the admin then has the wait
         * from this moment to keep the role. `true` = the mark was written now. Every other device, a device that was
         * there, and a takeover that was noted before for the time the claim is held now: nothing.
         */
        fun noteCrossing(env: Envelope, existing: Group, basis: AdminClaim, seen: SuccessionWitness, store: ReceiverStore, nowMs: Long): Boolean {
            val admin = env.recipient in CircleSuccession.admins(existing)
            val noted = CircleSuccessionCheck.followsAtMs(seen.claimSeenAtMs, seen.takeoverCrossedAtMs) != null
            if (!admin || noted || !CircleSuccessionCheck.wasAway(nowMs, store::lastThereBefore)) return false
            store.removeObject(basis.claimantId, TAKEOVER_CROSSED_TYPE, claimKey(existing.id, basis), nowMs)
            return true
        }
    }

    /** What this device itself has seen of the admins of [existing], of [claim] and of the open claim it holds. */
    private fun witness(env: Envelope, existing: Group, claim: AdminClaim, store: ReceiverStore) = SuccessionWitness(
        self = env.recipient,
        lastHeardFromAdminsMs = store.lastHeardFrom(CircleSuccession.admins(existing)),
        claimSeenAtMs = ClaimMarks.seenAt(existing.id, claim, store),
        heldSinceMs = existing.adminClaim?.takeIf { it.keptBy == null }?.let { ClaimMarks.seenAt(existing.id, it, store) },
        takeoverCrossedAtMs = store.objectVersion(claim.claimantId, TAKEOVER_CROSSED_TYPE, claimKey(existing.id, claim)),
    )

    /**
     * The author says it took [existing] over on [basis]. This device follows when it agrees by its own rules.
     * When it does not know the claim at all, the takeover is the first it hears of it: the claim is stored as if it
     * arrived now, and the time the admins get starts on this device. `null` = neither (too early here, the claim
     * was kept, or this device still hears the admins). [existing] itself = nothing changes in the copy, but an
     * admin's own device noted that the takeover found it away ([ClaimMarks.noteCrossing]).
     */
    private fun takenOrNoted(env: Envelope, existing: Group, basis: AdminClaim, store: ReceiverStore, nowMs: Long): Group? {
        val seen = witness(env, existing, basis, store)
        val taken = CircleSuccessionCheck.acceptTakeover(existing, basis, env.author, seen, nowMs)
        val noted = if (taken == null) CircleSuccessionCheck.acceptClaim(existing, basis, env.author, seen, nowMs) else null
        if (taken != null || noted == null) return taken
        // The claim it names is news here (stored now, and held from now), or it is the open claim this device holds.
        val news = noted != existing
        val held = news || CircleSuccession.openClaim(existing)?.sameAs(basis) == true
        val crossing = held && ClaimMarks.noteCrossing(env, existing, basis, if (news) seen.copy(claimSeenAtMs = null) else seen, store, nowMs)
        return noted.takeIf { news || crossing }
    }

    /**
     * Review B-13: an update of a member that took the circle over while this device did not agree (yet). The
     * sender names its claim with every update ([CircleWire.TAKEOVER_KEY]); once this device agrees, it follows the
     * takeover and takes the update as the admin's. `null` = the update names no takeover, or this device does not
     * agree and does not learn of the claim from it either.
     */
    @Suppress("LongParameterList", "ReturnCount")
    private fun followTakeover(
        env: Envelope, existing: Group, g: Group, op: CircleOp, payload: String, store: ReceiverStore, nowMs: Long,
    ): HandlerResult? {
        val basis = CircleWire.readTakeover(payload)?.takeIf { it.claimantId == env.author } ?: return null
        if (ClaimMarks.noteUnmarked(existing, store, nowMs)) return HandlerResult.Stale
        val seen = witness(env, existing, basis, store)
        val taken = CircleSuccessionCheck.acceptTakeover(existing, basis, env.author, seen, nowMs)
        if (taken == null) {
            // Not followed (yet): the claim is noted when this is the first the device hears of it, and so is, on an
            // admin's own device, a takeover that finds it away. Nothing of that: the update is refused.
            val noted = takenOrNoted(env, existing, basis, store, nowMs) ?: return null
            if (noted == existing) return HandlerResult.Stale
            store.putGroup(noted)
            return HandlerResult.Applied
        }
        noteReplaced(existing, taken, store, nowMs)
        val merged = CircleMerge.merge(taken, false, g, op)
        store.putGroup(if (merged.kind == CircleMerge.Kind.UNCHANGED) taken else merged.group)
        return HandlerResult.Applied
    }

    /**
     * Review B-13: an admin says it kept its role, but this device, the claimant, has taken the circle over already
     * (the word was on its way). The admin's keep wins: it is marked here ([KEPT_LATE_TYPE]) and the app gives the
     * circle back with its next share run. `null` = it is no such keep (the message is then refused as before).
     *
     * Ninth audit (1, 6): the keep counts only from an admin that this very takeover replaced, which this device
     * noted when it took over ([TAKEOVER_REPLACED_TYPE], by the claim). It used to be enough to have lost the admin
     * role at any time: a member the admins had demoted long before got the circle "back".
     */
    private fun lateKeep(env: Envelope, existing: Group, kept: AdminClaim, store: ReceiverStore, nowMs: Long): HandlerResult? {
        val mine = kept.claimantId == env.recipient && CircleAdminPolicy.hasAuthority(existing, env.recipient)
        val key = claimKey(existing.id, kept)
        val replaced = env.author in existing.activeMembers && store.objectVersion(env.author, TAKEOVER_REPLACED_TYPE, key) != null
        if (!mine || !replaced || existing.adminClaim != null) return null
        store.removeObject(env.author, KEPT_LATE_TYPE, key, nowMs)
        return HandlerResult.Stale
    }

    fun all(): Map<String, KindHandler> = mapOf(
        Kinds.PROJECTION_UPSERT to projectionUpsert,
        Kinds.PROJECTION_REMOVE to projectionRemove,
        Kinds.MEMBERSHIP_UPDATE to membershipUpdate,
    )
}

/** Notes the admins of [existing] that the takeover [taken], which this device follows, replaced ([BuiltInHandlers.REPLACED_TYPE]). */
private fun noteReplaced(existing: Group, taken: Group, store: ReceiverStore, nowMs: Long) {
    CircleSuccession.admins(existing).filterNot { CircleAdminPolicy.hasAuthority(taken, it) }
        .forEach { store.removeObject(it, BuiltInHandlers.REPLACED_TYPE, existing.id, nowMs) }
}
