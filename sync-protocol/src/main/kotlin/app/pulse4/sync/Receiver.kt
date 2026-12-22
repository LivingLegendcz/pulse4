package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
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
     * protože [reject] odpovídá jen kontaktu, a platnost změny řeší obsluha). Jediné místo, které o přijetí podle
     * odesílatele rozhoduje: volá se před transakcí (neznámý odesílatel nestojí zápis a nedostane odpověď) a znovu
     * uvnitř ní, kde už nemůže proběhnout souběžné odebrání kontaktu (audit 2026-12 (32, 42)).
     */
    private fun admits(source: String, kind: String): Boolean =
        store.isVerifiedContact(source) ||
            (kind == Kinds.ACK && store.acceptsAckFrom(source)) ||
            (kind == Kinds.IDENTITY_ROTATE && store.followedIdentity(source))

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
        val canReply = env != null && store.isVerifiedContact(to) && reason != RejectReason.WRONG_RECIPIENT
        return Outcome.Rejected(reason, if (canReply) ack(env, Ack.Status.REJECTED, reason.name, nowMs) else null)
    }

    private fun ack(env: Envelope, status: Ack.Status, reason: String?, nowMs: Long): WireMessage =
        builder.build(
            recipient = env.author, kind = Kinds.ACK, objectType = "ack", objectId = env.eventId,
            objectVersion = 0, payload = Wire.json.encodeToString(Ack(env.eventId, status, reason)), nowMs = nowMs,
        )
}

/** Vestavěné obsluhy druhů událostí, které nepotřebují znalost plánů. */
object BuiltInHandlers {
    private val json = Json { ignoreUnknownKeys = true }
    private val allowedProjectionTypes = setOf("daily", "activity")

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
        if (runCatchingCancellable { json.parseToJsonElement(payload) }.isFailure) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val cur = store.objectVersion(env.author, env.objectType, env.objectId)
        if (cur != null && env.objectVersion <= cur) return@KindHandler HandlerResult.Stale
        store.putObject(env.author, env.objectType, env.objectId, env.objectVersion, payload)
        HandlerResult.Applied
    }

    val projectionRemove = KindHandler { env, _, store, _ ->
        if (env.objectType !in removableTypes || env.objectId.isBlank() || env.objectId.length > 128) {
            return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val cur = store.objectVersion(env.author, env.objectType, env.objectId)
        if (cur != null && env.objectVersion < cur) return@KindHandler HandlerResult.Stale
        store.removeObject(env.author, env.objectType, env.objectId, env.objectVersion)
        HandlerResult.Applied
    }

    /**
     * Změnu členství podepisuje správce nebo cíl probíhajícího předání; samo o sobě nerozšiřuje souhlas vlastníků dat.
     *
     * Review B-03: an update that carries its author's change ([CircleWire.OP_KEY]) is merged into the stored copy
     * ([CircleMerge]) instead of replacing it, so concurrent edits of two admins converge and a removal is never
     * undone by a copy built before it. An update without one (an older release) is taken by version as before.
     */
    val membershipUpdate = KindHandler { env, payload, store, nowMs ->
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
                // A removal of the stored copy's author at a lower version keeps its own rule below (audit 2026-12 (2)).
                val supersedes = g.version < existing.version &&
                    CircleAdminPolicy.removalSupersedes(existing, store.groupAuthor(g.id), g, env.author)
                if (op != null && !supersedes) {
                    val merged = CircleMerge.merge(existing, !store.groupChangedLocally(g.id), g, op)
                    return@KindHandler when (merged.kind) {
                        CircleMerge.Kind.UNCHANGED -> HandlerResult.Stale
                        CircleMerge.Kind.TAKEN -> HandlerResult.Applied.also { store.putGroup(merged.group, env.author) }
                        // A merged copy is this device's own combination: it is stored without a peer as its author.
                        CircleMerge.Kind.MERGED -> HandlerResult.Applied.also { store.putGroup(merged.group) }
                    }
                }
                if (g.version <= existing.version &&
                    !CircleAdminPolicy.removalSupersedes(existing, store.groupAuthor(g.id), g, env.author)
                ) {
                    return@KindHandler HandlerResult.Stale
                }
            } else {
                val handover = existing.pendingAdminHandover
                val validHandover = handover != null &&
                    handover.targetMemberId == env.author &&
                    nowMs <= handover.expiresAtMs &&
                    handover.initiatedBy in existing.effectiveAdmins &&
                    env.author in existing.members
                if (!validHandover) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                if (g.version <= existing.version) return@KindHandler HandlerResult.Stale
                // The handover result is exactly one step on the stored copy (audit 2026-12 (2): no version jump).
                if (g.version != existing.version + 1) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                val expectedKeep = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = false)
                val expectedRemove = CircleAdminPolicy.acceptHandover(existing, env.author, nowMs, removeInitiator = true)
                val matchesKeep = expectedKeep != null && g == expectedKeep.copy(version = g.version)
                val matchesRemove = expectedRemove != null && g == expectedRemove.copy(version = g.version)
                if (!matchesKeep && !matchesRemove) {
                    return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
                }
            }
        } else {
            if (g.version > CircleAdminPolicy.MAX_VERSION_STEP) return@KindHandler HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            if (!CircleAdminPolicy.hasAuthority(g, env.author)) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            if (env.recipient !in g.members) return@KindHandler HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        store.putGroup(g, env.author)
        HandlerResult.Applied
    }

    fun all(): Map<String, KindHandler> = mapOf(
        Kinds.PROJECTION_UPSERT to projectionUpsert,
        Kinds.PROJECTION_REMOVE to projectionRemove,
        Kinds.MEMBERSHIP_UPDATE to membershipUpdate,
    )
}
