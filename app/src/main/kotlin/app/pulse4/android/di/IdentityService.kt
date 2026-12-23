package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.GuardianConsentRow
import app.pulse4.android.data.IdentityAliasStore
import app.pulse4.android.data.Settings
import app.pulse4.android.security.SecretStore
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.ConsentCanonical
import app.pulse4.sharing.ConsentRecord
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.ConsentVerdict
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianCarryOver
import app.pulse4.sharing.GuardianConsentPolicy
import app.pulse4.sharing.GuardianConsentRequest
import app.pulse4.sharing.GuardianDecision
import app.pulse4.sharing.IdentityAlias
import app.pulse4.sharing.IdentityChangeKind
import app.pulse4.sharing.IdentityRotation
import app.pulse4.sharing.IdentityRotationCanonical
import app.pulse4.sharing.IdentityRotationNotice
import app.pulse4.sharing.IdentityRotationPolicy
import app.pulse4.sharing.LegacyCircleApproval
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.RejectReason
import app.pulse4.sync.SentMarkers
import app.pulse4.sync.Wire
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.serialization.Serializable
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/** The secrets of the own identity: production over [SecretStore], tests in memory. */
internal interface IdentitySecrets {
    /** The 32-byte seed of the identity in use (`null` before the first start of the bridge). */
    fun seed(): ByteArray?

    /** The seed of the identity a rotation moves to; kept before anything about it leaves the phone. */
    fun pendingSeed(): ByteArray?
    fun putPendingSeed(seed: ByteArray)
    fun deletePendingSeed()

    /** Makes [seed] the identity in use and drops what was bound to the previous key (ratchets, stamp, deposits). */
    fun replaceIdentity(seed: ByteArray)

    /** Review G-01: the seed of an identity taken over from a backup, until the next start puts it in use. */
    fun takeoverSeed(): ByteArray?
    fun putTakeoverSeed(seed: ByteArray)
    fun deleteTakeoverSeed()
}

internal class SecretStoreIdentitySecrets(
    private val secrets: SecretStore,
    private val filesDir: () -> File?,
) : IdentitySecrets {
    override fun seed(): ByteArray? =
        secrets.getString(SecretStore.RETICULUM_IDENTITY)?.let { runCatchingCancellable { Base64.getDecoder().decode(it) }.getOrNull() }

    override fun pendingSeed(): ByteArray? = secrets.get(PENDING_SEED)
    override fun putPendingSeed(seed: ByteArray) = secrets.put(PENDING_SEED, seed)
    override fun deletePendingSeed() = secrets.delete(PENDING_SEED)

    override fun takeoverSeed(): ByteArray? = secrets.get(TAKEOVER_SEED)
    override fun putTakeoverSeed(seed: ByteArray) = secrets.put(TAKEOVER_SEED, seed)
    override fun deleteTakeoverSeed() = secrets.delete(TAKEOVER_SEED)

    override fun replaceIdentity(seed: ByteArray) {
        secrets.putString(SecretStore.RETICULUM_IDENTITY, Base64.getEncoder().encodeToString(seed))
        // Ratchets and the announce stamp belong to the old destination; deposits were packed and signed by the old key.
        secrets.delete(SecretStore.RNS_RATCHETS)
        secrets.delete(SecretStore.RNS_ANNOUNCE_STAMP)
        filesDir()?.let { runCatchingCancellable { File(it, DEPOSIT_CACHE_DIR).deleteRecursively() } }
    }

    companion object {
        const val PENDING_SEED = "identity.rotation.next"
        const val TAKEOVER_SEED = "identity.takeover.next"
        const val DEPOSIT_CACHE_DIR = "rns_deposit_cache"
    }
}

/** An identity derived from its seed exactly as the bridge does (Ed25519 from the seed, X25519 from its SHA-256). */
internal class IdentityKeys private constructor(private val seed: ByteArray, val publicKeyB64: String, val id: String) {
    fun sign(bytes: ByteArray): ByteArray = E2eeCrypto.signDetached(seed.copyOf(SEED_BYTES), bytes)

    companion object {
        const val SEED_BYTES = 32

        /** A public key is the X25519 key followed by the Ed25519 key, 32 bytes each. */
        private const val PUBLIC_KEY_BYTES = 64
        private const val ED25519_OFFSET = 32

        fun of(seed: ByteArray): IdentityKeys {
            require(seed.size >= SEED_BYTES) { "Identity seed too short" }
            val edPub = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
            val xPub = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
            val pub = Base64.getEncoder().encodeToString(xPub + edPub)
            return IdentityKeys(seed.copyOf(), pub, ServiceMigrations.deriveDeliveryHashes(pub).first)
        }

        /** The id a 64-byte public key derives to, `null` for anything else. */
        fun idOfKey(publicKeyB64: String): String? {
            val bytes = runCatchingCancellable { Base64.getDecoder().decode(publicKeyB64) }.getOrNull() ?: return null
            return if (bytes.size == PUBLIC_KEY_BYTES) ServiceMigrations.deriveDeliveryHashes(publicKeyB64).first else null
        }

        /** Ed25519 check of [signatureHex] with the Ed25519 half of a 64-byte public key. */
        fun verify(publicKeyB64: String, bytes: ByteArray, signatureHex: String): Boolean {
            val pub = runCatchingCancellable { Base64.getDecoder().decode(publicKeyB64) }.getOrNull()?.takeIf { it.size == PUBLIC_KEY_BYTES }
            val sig = hexToBytesOrNull(signatureHex)
            if (pub == null || sig == null) return false
            return runCatchingCancellable { E2eeCrypto.verifyDetached(pub.copyOfRange(ED25519_OFFSET, PUBLIC_KEY_BYTES), bytes, sig) }
                .getOrDefault(false)
        }
    }
}

@Serializable
enum class OwnRotationPhase {
    /** The notices are on their way; the phone still runs under the old identity. */
    SENDING,

    /** The user decided to switch: the next start of the app replaces the identity before anything uses it. */
    SWITCH_REQUESTED,

    /** The phone runs under the new identity. */
    SWITCHED,
}

/** Where one contact stands with the notice of this phone's rotation. */
enum class RotationContactState { WAITING, APPLIED, REFUSED }

/** The own rotation, kept in the settings key [IdentityService.ROTATION_KEY]. */
@Serializable
internal data class OwnRotation(
    val schema: Int = 1,
    val phase: OwnRotationPhase = OwnRotationPhase.SENDING,
    val rotation: IdentityRotation,
    val startedAtMs: Long,
    /** Contact id -> event id of the notice sent to it. */
    val notices: Map<String, String> = emptyMap(),
    /** Answers already seen, of contacts and of the circle members in [circleNotices] (the outbox may purge finished rows). */
    val answers: Map<String, RotationContactState> = emptyMap(),
    val switchedAtMs: Long? = null,
    /** Circles this phone administered at the switch, as they were before it (the follow-up broadcasts the change). */
    val circlesBefore: Map<String, String> = emptyMap(),
    val followUpDone: Boolean = false,
    /**
     * The notices wait in the queue until this moment; only until then can the rotation be cancelled
     * ([IdentityService.cancelRotation]). `0` in a record written before this field existed: never cancellable.
     */
    val sendNotBeforeMs: Long = 0,
    /**
     * Review H2-V01: member id -> event id of the notice sent to a member of a shared circle this phone never
     * paired with (an admin passed its key on). Such members are told too, so that they keep what this phone shared
     * with them under the new key, but the switch does not wait for them: the person cannot reach them the way it
     * reaches a contact, and an admin of the circle passes the new key on in any case.
     */
    val circleNotices: Map<String, String> = emptyMap(),
)

data class RotationContact(val id: String, val name: String, val state: RotationContactState, val ward: Boolean)

data class RotationProgress(
    val phase: OwnRotationPhase,
    val oldId: String,
    val newId: String,
    val startedAtMs: Long,
    val contacts: List<RotationContact>,
    /** Until when the rotation can still be cancelled: no notice has left the phone yet. `null` once one may have. */
    val cancellableUntilMs: Long? = null,
    /** Members of shared circles this phone never paired with that get the notice too ([OwnRotation.circleNotices]). */
    val circleMembers: Int = 0,
) {
    /** Everybody a notice was written for. */
    val recipients: Int get() = contacts.size + circleMembers
    val applied: Int get() = contacts.count { it.state == RotationContactState.APPLIED }
    val waiting: Int get() = contacts.count { it.state == RotationContactState.WAITING }
    val refused: Int get() = contacts.count { it.state == RotationContactState.REFUSED }
    val complete: Boolean get() = contacts.all { it.state == RotationContactState.APPLIED }

    /** A child of this guardian has not taken the change: its supervision would break with the switch. */
    val wardBehind: Boolean get() = contacts.any { it.ward && it.state != RotationContactState.APPLIED }

    /**
     * The rotation can be undone only while no notice has left the phone. A notice that left cannot be called back:
     * a contact may take it days later from a propagation node, and it would then follow a key this phone threw away.
     */
    val cancellable: Boolean get() = phase == OwnRotationPhase.SENDING && cancellableUntilMs != null
}

/** Why the own identity cannot rotate now. */
enum class RotationBlock { NONE, NO_IDENTITY, IN_PROGRESS, SUPERVISED_CHILD, HANDED_OVER }

/** Result of "this is the new identity of X". */
enum class InPersonOutcome { MERGED, MERGED_CHILD_LINK_ENDED }

class GuardianSuccessionRequiredException : IllegalStateException("A guardian is replaced through a guardian succession")

/**
 * Review I-01 / G-01: moving a person to a new identity without losing what hangs on the old one.
 *
 * - Own rotation ([startRotation]): a new key is created and kept, the old and the new key sign one record, every
 *   contact gets it as `identity.rotate` (a ward also gets its guardian's approval of the new identity). Once the
 *   contacts took it, [requestSwitch] has the next start of the app replace the identity ([completePendingSwitch]).
 * - A contact's rotation ([onRotationNotice]): verified with the stored key of the contact, then every relationship
 *   moves to the new id ([IdentityRemap], [RemapScope.SIGNED]) and the old key stays as an [IdentityAlias].
 * - In person ([confirmNewIdentity]): after pairing the new identity through the normal pairing, the user confirms
 *   that it belongs to the same person; the same remap runs with [RemapScope.IN_PERSON].
 */
@Suppress("TooManyFunctions", "LongParameterList")
internal class IdentityService(
    private val db: AppDatabase,
    private val settings: Settings,
    private val share: ShareService,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    private val selfPublicKey: () -> String,
    private val signWithOwnKey: (ByteArray) -> ByteArray,
    private val secrets: IdentitySecrets,
    /** The transport stops accepting the key of a contact that moved (only outside a receive). */
    private val dropContactKey: (id: String) -> Unit = {},
    private val onUrgent: () -> Unit = {},
    /** Device handed over to another phone (review G-01): no rotation from here. */
    private val handedOver: () -> Boolean = { false },
    private val newId: () -> String = { UUID.randomUUID().toString() },
    private val random: SecureRandom = SecureRandom(),
    /** Review B-05: guardian succession and the end of minority, ticked from [maintenance]. */
    private val familyMaintenance: (self: String, nowMs: Long) -> Unit = { _, _ -> },
    /** How long the notices of a started rotation wait before they leave the phone (the time to cancel it). */
    private val cancelWindowMs: () -> Long = { CANCEL_WINDOW_MS },
    /**
     * A contact moved to a new key by a signed rotation (the argument is the contact's id now), for a system
     * notification: this phone follows the new key without a question, so the person at least learns of it and can
     * ask the contact whether it was them. Called inside the receive transaction: it may post a notification, nothing
     * else, and its failure changes nothing.
     */
    private val onContactRotated: (newId: String) -> Unit = {},
) {
    private val json = Wire.json
    private val lock = Any()

    // ------------------------------------------------------------------ aliases

    fun aliases() = IdentityAliasStore.load(settings::getRaw)

    private fun addAlias(alias: IdentityAlias) {
        IdentityAliasStore.add(settings::getRaw, settings::put, alias, runCatchingCancellable { guardianRecordIds(db) }.getOrDefault(emptySet()))
    }

    // ------------------------------------------------------------------ own rotation

    internal fun ownRotation(): OwnRotation? = loadRotation(settings::getRaw)

    private fun saveRotation(state: OwnRotation?) {
        if (state == null) settings.put(ROTATION_KEY, "") else settings.put(ROTATION_KEY, json.encodeToString(OwnRotation.serializer(), state))
    }

    fun rotationBlock(): RotationBlock {
        val state = ownRotation()
        return when {
            secrets.seed() == null -> RotationBlock.NO_IDENTITY
            handedOver() -> RotationBlock.HANDED_OVER
            state != null && !(state.phase == OwnRotationPhase.SWITCHED && state.followUpDone) -> RotationBlock.IN_PROGRESS
            // A child's consent records and links are bound to its id: it moves with an identity backup instead.
            isSupervisedChild(selfId()) -> RotationBlock.SUPERVISED_CHILD
            else -> RotationBlock.NONE
        }
    }

    private fun isSupervisedChild(self: String): Boolean =
        share.ageState() != AgeState.ADULT &&
            share.familyLinks().any { it.childId == self && it.status in setOf(FamilyLinkStatus.VERIFIED, FamilyLinkStatus.PENDING) }

    /** Creates the new key, signs the record with both keys and sends it to every contact. */
    fun startRotation(nowMs: Long = System.currentTimeMillis()): Result<RotationProgress> = synchronized(lock) {
        val block = rotationBlock()
        if (block != RotationBlock.NONE) return Result.failure(IllegalStateException("Rotation blocked: $block"))
        val self = selfId()
        val selfKey = selfPublicKey()
        // The new key is stored before anything names it: contacts must never move to a key this phone lost.
        val seed = secrets.pendingSeed()?.takeIf { it.size >= IdentityKeys.SEED_BYTES && IdentityKeys.of(it).id != self }
            ?: ByteArray(IdentityKeys.SEED_BYTES).also(random::nextBytes).also(secrets::putPendingSeed)
        val next = IdentityKeys.of(seed)
        val unsigned = IdentityRotationPolicy.unsigned(self, selfKey, next.id, next.publicKeyB64, nowMs)
        val bytes = IdentityRotationCanonical.bytes(unsigned)
        val rotation = unsigned.copy(oldSignatureHex = bytesToHex(signWithOwnKey(bytes)), newSignatureHex = bytesToHex(next.sign(bytes)))
        val check = IdentityRotationPolicy.verify(rotation, self, selfKey, IdentityKeys::idOfKey, IdentityKeys::verify, nowMs)
        if (!check.ok) return Result.failure(IllegalStateException("Own rotation record does not verify: $check"))
        db.runInTransaction {
            val state = OwnRotation(rotation = rotation, startedAtMs = nowMs, sendNotBeforeMs = nowMs + cancelWindowMs().coerceAtLeast(0L))
            saveRotation(sendNotices(state, self, nowMs))
        }
        onUrgent()
        Result.success(checkNotNull(rotationProgress(nowMs)))
    }

    /**
     * Sends the notice to every contact that has none yet (also to contacts paired after the start), and to the
     * members of shared circles whose key an admin passed on (review H2-V01, [OwnRotation.circleNotices]).
     */
    private fun sendNotices(state: OwnRotation, self: String, nowMs: Long): OwnRotation {
        val notices = state.notices.toMutableMap()
        val circleNotices = state.circleNotices.toMutableMap()
        val wards = wardsOf(self)
        val builder = MessageBuilder(self)
        val contacts = db.contacts().allNow().mapTo(LinkedHashSet()) { it.identity }
        for (id in contacts) {
            if (id in notices || id == state.rotation.newId) continue
            // A circle member that was told already and paired since: the one notice now counts as a contact's.
            notices[id] = circleNotices.remove(id)
                ?: enqueueNotice(builder, state, id, wards[id]?.let { carryOver(state.rotation, it, nowMs) }, nowMs)
        }
        for (id in share.circleKeys.byIdentity().keys - contacts - setOf(state.rotation.newId, self)) {
            if (id !in circleNotices) circleNotices[id] = enqueueNotice(builder, state, id, null, nowMs)
        }
        return state.copy(notices = notices, circleNotices = circleNotices)
    }

    /** Queues the notice for [recipient] and returns its event id. */
    private fun enqueueNotice(builder: MessageBuilder, state: OwnRotation, recipient: String, carryOver: GuardianCarryOver?, nowMs: Long): String {
        val notice = IdentityRotationNotice(rotation = state.rotation, guardianCarryOver = carryOver)
        val msg = builder.build(
            recipient = recipient,
            kind = Kinds.IDENTITY_ROTATE,
            objectType = OBJECT_TYPE,
            objectId = state.rotation.oldId,
            objectVersion = state.rotation.issuedAtMs,
            payload = json.encodeToString(IdentityRotationNotice.serializer(), notice),
            nowMs = nowMs,
        )
        val e = msg.envelope
        // Not before the time to cancel has passed: until then nothing about the rotation leaves the phone.
        outbox.enqueue(
            OutboxItem(
                e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs,
                nextAttemptAtMs = state.sendNotBeforeMs.takeIf { it > nowMs } ?: 0L,
            ),
        )
        return e.eventId
    }

    /**
     * No notice has left the phone and none can before [OwnRotation.sendNotBeforeMs]: every one of them is queued as
     * it was written, never handed to the transport and never rescheduled (a manual sync or a deferral changes the
     * time and from then on the notice counts as possibly sent).
     */
    private fun nothingLeft(state: OwnRotation, nowMs: Long): Boolean {
        if (state.phase != OwnRotationPhase.SENDING || nowMs >= state.sendNotBeforeMs) return false
        return (state.notices.values + state.circleNotices.values).all { eventId ->
            val row = db.outbox().find(eventId)
            row != null && row.state == DeliveryState.QUEUED.name && row.attempts == 0 && row.nextAttemptAtMs == state.sendNotBeforeMs
        }
    }

    /** Children of this guardian (VERIFIED MINOR links where this phone is the parent), by child id. */
    private fun wardsOf(self: String): Map<String, FamilyLink> =
        share.familyLinks().filter { it.parentId == self && GuardianConsentPolicy.isGuardianLink(it, it.childId) }.associateBy { it.childId }

    /** The old identity approves the new one as a guardian of [link]'s child, as an ordinary `GUARDIAN_ADD`. */
    private fun carryOver(rotation: IdentityRotation, link: FamilyLink, nowMs: Long): GuardianCarryOver {
        val request = IdentityRotationPolicy.carryOverRequest(
            requestId = newId(),
            nonce = bytesToHex(ByteArray(NONCE_BYTES).also(random::nextBytes)),
            rotation = rotation,
            childId = link.childId,
            guardianName = settings.displayName,
            permissionVersion = nowMs,
            nowMs = nowMs,
        )
        val unsigned = GuardianDecision(
            verdict = ConsentVerdict.APPROVED, requestId = request.requestId, guardianId = rotation.oldId, childId = link.childId,
            requestDigest = ConsentCanonical.requestDigestHex(request), decidedAtMs = nowMs, signatureHex = "",
        )
        return GuardianCarryOver(request, unsigned.copy(signatureHex = bytesToHex(signWithOwnKey(ConsentCanonical.decision(unsigned)))))
    }

    fun rotationProgress(nowMs: Long = System.currentTimeMillis()): RotationProgress? = synchronized(lock) {
        val state = ownRotation() ?: return null
        val updated = state.copy(answers = state.answers + freshAnswers(state))
        if (updated != state) saveRotation(updated)
        val names = db.contacts().allNow().associate { it.identity to it.displayName }
        val wards = if (updated.phase == OwnRotationPhase.SWITCHED) emptyMap() else wardsOf(updated.rotation.oldId)
        RotationProgress(
            phase = updated.phase,
            oldId = updated.rotation.oldId,
            newId = updated.rotation.newId,
            startedAtMs = updated.startedAtMs,
            contacts = updated.notices.keys.sorted().map { id ->
                RotationContact(id, names[id] ?: names[aliases().current(id)].orEmpty(), updated.answers[id] ?: RotationContactState.WAITING, id in wards)
            },
            cancellableUntilMs = updated.sendNotBeforeMs.takeIf { nothingLeft(updated, nowMs) },
            circleMembers = updated.circleNotices.size,
        )
    }

    private fun freshAnswers(state: OwnRotation): Map<String, RotationContactState> = freshAnswers(db, state)

    /**
     * Undo while nothing has left the phone: the notices are cancelled and the new key is forgotten. Later there is no
     * way back, even when no contact answered yet. The check and the cancellation run in one transaction and under
     * the outbox's own lock ([OutboxManager.exclusively]), so no notice can be handed to the transport in between.
     */
    fun cancelRotation(nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val state = ownRotation() ?: return false
        val cancelled = outbox.exclusively {
            val open = nothingLeft(state, nowMs)
            if (open) {
                for (eventId in state.notices.values + state.circleNotices.values) {
                    val row = db.outbox().find(eventId) ?: continue
                    db.outbox().update(row.copy(state = DeliveryState.CANCELLED.name, lastError = "rotation cancelled"))
                }
                saveRotation(null)
            }
            open
        }
        if (cancelled) secrets.deletePendingSeed()
        cancelled
    }

    /**
     * The user switches to the new identity: with every contact on board, or anyway ([force]); contacts that did not
     * take the change pair again in person. The switch itself runs at the next start ([completePendingSwitch]).
     */
    fun requestSwitch(force: Boolean, nowMs: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val progress = rotationProgress(nowMs) ?: return false
        if (progress.phase != OwnRotationPhase.SENDING) return progress.phase == OwnRotationPhase.SWITCH_REQUESTED
        if (!progress.complete && !force) return false
        // While the notices still wait for the time to cancel, a switch would throw them away unsent.
        if (progress.cancellable && progress.recipients > 0) return false
        val state = ownRotation() ?: return false
        if (secrets.pendingSeed()?.let { IdentityKeys.of(it).id } != state.rotation.newId) return false
        saveRotation(state.copy(phase = OwnRotationPhase.SWITCH_REQUESTED))
        settings.flushPendingWrites()
        true
    }

    // ------------------------------------------------------------------ a contact's rotation

    /** Handler of `identity.rotate` (inside the receive transaction). */
    @Suppress("ReturnCount", "CyclomaticComplexMethod")
    fun onRotationNotice(self: String, author: String, payload: String, nowMs: Long): HandlerResult {
        val notice = runCatchingCancellable { json.decodeFromString(IdentityRotationNotice.serializer(), payload) }.getOrNull()
            ?: return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        val r = notice.rotation
        // Only the identity that changes speaks about its change: a contact naming somebody else's ids would otherwise
        // learn from the answer what this phone knows about that person's change.
        if (r.oldId != author) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        // The contact is gone under the old id and an alias says where it went: this phone followed a change of that
        // identity before. The very notice it applied never gets here again (the receiver answers a repeated message
        // by itself, see `ReceiverStore.followedIdentity`), so this is another record of a retired identity: it changes
        // nothing, leaves nothing behind and, the sender being no contact, gets no answer. An alias next to a contact
        // that is still there proves nothing (a receive that was rolled back leaves it in the settings cache; the old
        // key may also have been paired again): the record is then checked and applied like any other.
        // Review H2-V01: a member of a shared circle that this phone never paired with is known by the key an admin
        // passed on. Its change is checked against that key, as a contact's is against the key from the pairing.
        val circleKey = if (db.contacts().get(r.oldId) != null) null else share.circleKeys.byIdentity()[r.oldId]?.publicKeyB64
        val followed = aliases().aliasOf(r.oldId) != null && db.contacts().get(r.oldId) == null && circleKey == null
        if (followed) return HandlerResult.Rejected(RejectReason.ID_CONFLICT)
        val stored = db.contacts().get(author)?.publicKeyB64 ?: circleKey
        // Audit 2026-12-22 (9, finding 32): the record is verified first. Only a record whose new key really belongs to
        // the sender gets as far as the alias store, so an unsigned guess at a retired id learns nothing from the answer.
        val check = IdentityRotationPolicy.verify(r, author, stored, IdentityKeys::idOfKey, IdentityKeys::verify, nowMs)
        if (!check.ok) {
            PLog.w(TAG) { "Rotation of a contact refused: $check" }
            return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        // Neither this phone's own identity nor an identity somebody already gave up: a retired key never comes back.
        if (r.newId == self || aliases().aliasOf(r.newId) != null) return HandlerResult.Rejected(RejectReason.ID_CONFLICT)
        // Audit 2026-12-22 (9, finding 33): every applied change remaps the whole database and goes out to the circles.
        // One person changes identity at most once a day here, and an identity keeps at most a bounded history.
        if (rotatedTooOften(author, nowMs)) {
            PLog.w(TAG) { "Rotation of a contact refused: too soon after its last change" }
            return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        }
        // A supervised child moves only with an identity backup or a new link: its guardian's records name its id.
        if (wardsOf(self).containsKey(author)) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        val minor = share.ageState() != AgeState.ADULT
        if (minor) share.consent.legacyBinding(self, "")
        notice.guardianCarryOver?.let { storeCarryOver(self, r, it, nowMs) }
        val change = IdentityChange(r.oldId, r.newId, r.oldPublicKeyB64, r.newPublicKeyB64)
        val report = IdentityRemap(db).apply(change, RemapScope.SIGNED, self, nowMs)
        settings.invalidate(report.settingKeys)
        addAlias(IdentityAlias(r.oldId, r.newId, r.oldPublicKeyB64, IdentityChangeKind.SIGNED_ROTATION, nowMs))
        afterRemap(self, change, report, IdentityChangeKind.SIGNED_ROTATION, nowMs)
        runCatchingCancellable { onContactRotated(r.newId) }.onFailure { e -> PLog.w(TAG, e) { "Rotation notice hook failed" } }
        return HandlerResult.Applied
    }

    private fun rotatedTooOften(author: String, nowMs: Long): Boolean {
        val all = aliases()
        val chain = all.formerIds(author)
        if (chain.size >= MAX_ROTATION_CHAIN) return true
        val last = all.entries.lastOrNull { it.newId == author } ?: return false
        return nowMs - last.atMs < MIN_ROTATION_INTERVAL_MS
    }

    /** The rotating guardian's own approval of its new identity, stored as an ordinary approved `GUARDIAN_ADD`. */
    private fun storeCarryOver(self: String, r: IdentityRotation, carry: GuardianCarryOver, nowMs: Long) {
        if (carry.request.childId != self) return
        val consent = share.consent
        val check = IdentityRotationPolicy.verifyCarryOver(self, r, carry, consent.links(), consent.verifiedChildRecords(self), consent.verifierFor)
        if (!check.ok) {
            PLog.w(TAG) { "Guardian carry-over not stored: $check" }
            return
        }
        val req = carry.request
        db.guardianConsents().upsert(
            GuardianConsentRow(
                requestId = req.requestId, role = ConsentRole.CHILD_OUT.name, peerId = r.oldId, subject = req.subject.name,
                subjectId = req.subjectId, linkId = null, permissionVersion = req.permissionVersion, status = ConsentStatus.APPROVED.name,
                createdAtMs = nowMs, expiresAtMs = req.expiresAtMs, decidedAtMs = carry.decision.decidedAtMs,
                requestJson = json.encodeToString(app.pulse4.sharing.GuardianConsentRequest.serializer(), req),
                proposedGrantJson = null, decisionJson = json.encodeToString(GuardianDecision.serializer(), carry.decision),
            ),
        )
    }

    /**
     * What follows a remap on this phone: circles it administers go out with the change, and on a child's phone what
     * the change took out of an approval is asked for again (a signed rotation of an approved admin keeps the circle).
     */
    private fun afterRemap(self: String, change: IdentityChange, report: RemapReport, kind: IdentityChangeKind, nowMs: Long) {
        for (c in report.administered) {
            runCatchingCancellable {
                val next = c.after.copy(version = c.after.version + 1)
                share.consent.circles.saveLocal(self, next, base = c.before)
                share.broadcastMembershipUpdate(next, nowMs, selfOverride = self)
            }.onFailure { e -> PLog.w(TAG, e) { "Circle after identity change not sent" } }
        }
        if (share.ageState() == AgeState.ADULT) return
        if (IdentityRotationPolicy.consentMoves(kind)) widenCircleApprovals(self, change)
        runCatchingCancellable { askAgain(self, change, report, nowMs) }.onFailure { e -> PLog.w(TAG, e) { "Approvals not asked again" } }
    }

    /**
     * Review I-01: a guardian approved a circle with the old identity as its admin; a signed rotation proves the new
     * identity is the same person, so the approval is widened to it through the existing per-approval binding.
     */
    private fun widenCircleApprovals(self: String, change: IdentityChange) {
        val consent = share.consent
        val records = consent.verifiedChildRecords(self)
        val bindings = consent.age.legacyCircleBindings().orEmpty().toMutableList()
        val widened = share.groups().values
            .filter { self in it.members && !it.dissolved }
            .mapNotNull { g -> widenedBinding(self, g.id, change, records, bindings) }
        if (widened.isEmpty()) return
        val circles = widened.mapTo(HashSet()) { it.circleId }
        consent.age.setLegacyCircleBindings(bindings.filter { it.circleId !in circles } + widened)
    }

    /** The binding of [circleId] with the new identity added, or `null` when the approval does not name the old one. */
    private fun widenedBinding(
        self: String,
        circleId: String,
        change: IdentityChange,
        records: List<ConsentRecord>,
        bindings: List<LegacyCircleApproval>,
    ): LegacyCircleApproval? {
        val req = GuardianConsentPolicy.approvedCircleRequest(self, circleId, records)?.takeIf { change.oldId in it.approvedCircleAdmins }
        val existing = req?.let { r -> bindings.firstOrNull { it.circleId == circleId && it.requestId == r.requestId } }
        return when {
            req == null -> null
            existing != null && change.newId in existing.admins -> null
            else -> LegacyCircleApproval(
                circleId = circleId,
                requestId = req.requestId,
                name = existing?.name ?: req.subjectName.orEmpty(),
                admins = existing?.admins.orEmpty() + change.newId,
            )
        }
    }

    /** Child's phone: grants and circles the change took out of their approval, and requests the old id cannot answer. */
    private fun askAgain(self: String, change: IdentityChange, report: RemapReport, nowMs: Long) {
        val consent = share.consent
        if (share.ageState() != AgeState.MINOR) return
        reissuePending(change, nowMs)
        share.grants()
            .filter { it.ownerId == self && it.active && it.id in report.changedGrantIds }
            .forEach { grant -> if (!consent.canActivate(self, grant, nowMs)) consent.requestGuardianConsent(grant, nowMs) }
        share.groups().values
            .filter { g -> self in g.members && !g.dissolved && consent.circles.head(g.id) == null }
            .filter { g -> change.newId in g.effectiveAdmins || change.newId in g.members }
            .forEach { g -> if (!consent.isMembershipAllowed(self, g.id, nowMs, g)) consent.requestCircleMembership(g, MembershipAction.JOIN, nowMs) }
    }

    /** Open requests that went to the old identity: superseded and asked again of the guardians as they are now. */
    private fun reissuePending(change: IdentityChange, nowMs: Long) {
        for (row in db.guardianConsents().byRole(ConsentRole.CHILD_OUT.name)) {
            val item = row.takeIf { it.status == ConsentStatus.PENDING.name }?.let { share.consent.decode(it) }
            if (item == null || change.oldId !in item.request.guardianIds) continue
            db.guardianConsents().upsert(row.copy(status = ConsentStatus.SUPERSEDED.name))
            reissue(item, nowMs)
        }
    }

    /** The same question again, now to the guardians as they are after the change. */
    private fun reissue(item: ConsentItem, nowMs: Long) {
        val consent = share.consent
        val id = item.subjectId
        when (item.subject) {
            // A widening waits as the proposed grant of its request; it is not stored as a grant yet.
            ConsentSubject.SHARE_GRANT -> (item.proposedGrant ?: share.grants().firstOrNull { it.id == id })
                ?.let { consent.requestGuardianConsent(it, nowMs) }
            ConsentSubject.CIRCLE_MEMBERSHIP -> {
                val group = consent.circles.head(id)?.group ?: share.groups()[id] ?: share.circleInvites().firstOrNull { it.group.id == id }?.group
                group?.let { consent.requestCircleMembership(it, item.request.action ?: MembershipAction.JOIN, nowMs, item.request.inviterId) }
            }
            ConsentSubject.GUARDIAN_ADD -> db.contacts().get(id)?.let { consent.requestGuardianAdd(it, nowMs) }
        }
    }

    // ------------------------------------------------------------------ in person

    /**
     * "[newIdentity] is the new identity of [oldIdentity]", confirmed by the user after pairing [newIdentity] in
     * person through the normal pairing. Consent does not move with it; a link in which this phone supervises the
     * old identity ends (the child links its new identity again). A guardian of this phone is replaced through a
     * guardian succession instead ([GuardianSuccessionRequiredException]).
     */
    fun confirmNewIdentity(oldIdentity: String, newIdentity: String, nowMs: Long = System.currentTimeMillis()): Result<InPersonOutcome> =
        runCatchingCancellable {
            val self = selfId()
            require(oldIdentity != newIdentity && oldIdentity != self && newIdentity != self) { "Invalid identities" }
            val old = requireNotNull(db.contacts().get(oldIdentity)) { "Unknown old identity" }
            val new = requireNotNull(db.contacts().get(newIdentity)) { "The new identity must be paired first" }
            require(new.verifiedAtMs > 0) { "The new identity must be paired first" }
            val links = share.familyLinks()
            if (links.any { it.childId == self && it.parentId == oldIdentity && it.status == FamilyLinkStatus.VERIFIED }) {
                throw GuardianSuccessionRequiredException()
            }
            val supervised = links.filter {
                it.parentId == self && it.childId == oldIdentity && it.status in setOf(FamilyLinkStatus.VERIFIED, FamilyLinkStatus.PENDING)
            }
            val change = IdentityChange(oldIdentity, newIdentity, old.publicKeyB64, new.publicKeyB64)
            synchronized(lock) {
                inTransactionOrForget {
                    val report = IdentityRemap(db).apply(change, RemapScope.IN_PERSON, self, nowMs)
                    settings.invalidate(report.settingKeys)
                    addAlias(IdentityAlias(oldIdentity, newIdentity, old.publicKeyB64, IdentityChangeKind.IN_PERSON, nowMs))
                    afterRemap(self, change, report, IdentityChangeKind.IN_PERSON, nowMs)
                }
            }
            // Outside the lock: these take the share planner's lock, which the share run holds while it calls [maintenance].
            supervised.forEach { share.revokeFamilyLink(it.id, nowMs) }
            runCatchingCancellable { dropContactKey(oldIdentity) }
            share.requestFullSharePlan()
            share.scheduleShare()
            if (supervised.isEmpty()) InPersonOutcome.MERGED else InPersonOutcome.MERGED_CHILD_LINK_ENDED
        }

    /**
     * Review B-05: the end of a guardian succession on this (the child's) phone. [oldId] is replaced by [newContact]
     * in every relationship like an in-person confirmation, and [retire] ends the old guardian link, in one transaction
     * between [before] and [after] of the caller. The old key is kept as retired first, so the approvals it signed
     * stay verifiable throughout. Called from the share run (the planner's lock is held), never from a receive.
     */
    @Suppress("LongParameterList")
    internal fun applyGuardianSuccession(
        self: String,
        oldId: String,
        oldKeyB64: String,
        newContact: ContactRow,
        nowMs: Long,
        before: () -> Unit,
        retire: () -> Unit,
        after: () -> Unit,
    ) = synchronized(lock) {
        val change = IdentityChange(oldId, newContact.identity, oldKeyB64.takeIf { it.isNotBlank() }, newContact.publicKeyB64)
        inTransactionOrForget {
            before()
            if (oldKeyB64.isNotBlank()) {
                addAlias(IdentityAlias(oldId, newContact.identity, oldKeyB64, IdentityChangeKind.GUARDIAN_SUCCESSION, nowMs))
            }
            val report = IdentityRemap(db).apply(change, RemapScope.IN_PERSON, self, nowMs)
            retire()
            settings.invalidate(report.settingKeys)
            afterRemap(self, change, report, IdentityChangeKind.GUARDIAN_SUCCESSION, nowMs)
            after()
        }
    }

    /**
     * One database transaction around an identity change. The settings cache shows what the change wrote (the alias,
     * the remapped keys) before the transaction commits; when it rolls back, the cache is read again from the
     * database, so nothing keeps answering for a change that did not happen.
     */
    private fun inTransactionOrForget(change: () -> Unit) {
        runCatchingCancellable { db.runInTransaction { change() } }.onFailure { settings.reloadFromDb() }.getOrThrow()
    }

    // ------------------------------------------------------------------ maintenance

    /** From the share run: notices to contacts paired since the start, the follow-up after the switch, B-05 timers. */
    fun maintenance(self: String, nowMs: Long) {
        // Review G-01: nothing is due while the identity is away (handed over, or a takeover waits for the restart).
        if (IdentityTransfer.suspended(settings::getRaw)) return
        synchronized(lock) {
            val state = ownRotation()
            when {
                state == null -> Unit
                state.phase == OwnRotationPhase.SENDING && self == state.rotation.oldId -> {
                    val next = sendNotices(state, self, nowMs)
                    if (next != state) {
                        saveRotation(next)
                        onUrgent()
                    }
                }
                state.phase == OwnRotationPhase.SWITCHED && !state.followUpDone && self == state.rotation.newId -> followUp(state, self, nowMs)
                else -> Unit
            }
        }
        familyMaintenance(self, nowMs)
    }

    /** After the switch: circles this phone administers go out with the new id, everything is compared again. */
    private fun followUp(state: OwnRotation, self: String, nowMs: Long) {
        for ((id, beforeJson) in state.circlesBefore) {
            runCatchingCancellable {
                val before = json.decodeFromString(app.pulse4.sharing.Group.serializer(), beforeJson)
                val after = share.groups()[id] ?: return@runCatchingCancellable
                if (after.dissolved || self !in after.effectiveAdmins) return@runCatchingCancellable
                val next = after.copy(version = maxOf(after.version, before.version) + 1)
                share.consent.circles.saveLocal(self, next, base = before)
                share.broadcastMembershipUpdate(next, nowMs, selfOverride = self)
            }.onFailure { e -> PLog.w(TAG, e) { "Circle after own rotation not sent" } }
        }
        resendToMembersThatMissed(state)
        share.requestFullSharePlan()
        saveRotation(state.copy(followUpDone = true))
    }

    /**
     * Review H2-V01: a circle member this phone never paired with that did not take the notice before the switch
     * (the switch does not wait for it) learns the new identity from an admin of the circle, as a member that came
     * in place of the old one. It cannot tell that the two are one person, so what the old identity shared with it
     * stays under the old id and goes away with that member's key. A shared day names its owner and is sent again
     * to everybody anyway; an activity does not, and by this phone's records the member holds it. Everything
     * shared with such a member is therefore compared and sent again. A member that answered holds it under the
     * new id already ([OwnRotation.answers], written down for the last time just before the switch).
     */
    private fun resendToMembersThatMissed(state: OwnRotation) {
        val missed = state.circleNotices.keys.filter { state.answers[it] != RotationContactState.APPLIED }
        missed.forEach { db.sharePlan().markRecipient(it, SentMarkers.RESET) }
    }

    internal companion object {
        private const val TAG = "IdentityService"
        /** Audit 2026-12-22 (9, finding 33): the shortest time between two identity changes of one contact. */
        const val MIN_ROTATION_INTERVAL_MS: Long = 24L * 3600 * 1000

        /** How many earlier identities one contact may have on this phone. */
        const val MAX_ROTATION_CHAIN: Int = 32
        const val ROTATION_KEY = "identity.rotation"
        const val OBJECT_TYPE = "identity"
        private const val NONCE_BYTES = 16

        /**
         * The notices of a started rotation leave the phone only after this time, and only until then can the user
         * cancel it. Short on purpose: it is there for a change started by mistake, not as a waiting period.
         */
        const val CANCEL_WINDOW_MS = 2L * 60 * 1000
        private val OPEN_STATES = setOf(
            DeliveryState.QUEUED.name, DeliveryState.HANDED_TO_TRANSPORT.name, DeliveryState.STORED_IN_PROPAGATION.name,
        )

        fun loadRotation(getRaw: (String) -> String?): OwnRotation? =
            getRaw(ROTATION_KEY)?.takeIf { it.isNotBlank() }
                ?.let { runCatchingCancellable { Wire.json.decodeFromString(OwnRotation.serializer(), it) }.getOrNull() }

        /**
         * Answers to the notices that are not written down yet, of contacts and of circle members alike (the queue
         * may purge finished rows, so each answer is kept in the record once it was seen).
         */
        private fun freshAnswers(db: AppDatabase, state: OwnRotation): Map<String, RotationContactState> =
            (state.notices + state.circleNotices).filterKeys { it !in state.answers }.mapNotNull { (recipient, eventId) ->
                val row = db.outbox().find(eventId) ?: return@mapNotNull null
                when (row.state) {
                    DeliveryState.ACKED.name -> recipient to RotationContactState.APPLIED
                    DeliveryState.QUEUED.name, DeliveryState.HANDED_TO_TRANSPORT.name, DeliveryState.STORED_IN_PROPAGATION.name -> null
                    else -> recipient to RotationContactState.REFUSED
                }
            }.toMap()

        /**
         * Audit 2026-12-23 (10, finding 22): the identities whose retired keys stay when the record of key changes
         * is full ([IdentityAliasStore.add]): this phone's family links, and whoever its guardian consent rows name
         * as a guardian, as one who decides, as one who decided, or as one to be added.
         *
         * The rows are part of it since audit 10 (10, 24). A guardian's phone knows the other guardians of a child
         * from those rows alone (they are no family links of its own), and the rows keep the id a guardian had when
         * they were signed. What a replaced key of such a guardian is still worth is read from the record of key
         * changes; with its entry pushed out, a key that the child's phone passes on answered for the old id again,
         * and vouched for anything.
         */
        internal fun guardianRecordIds(db: AppDatabase): Set<String> {
            val ids = HashSet<String>()
            db.familyLinks().allNow().forEach { ids += it.parentId; ids += it.childId }
            for (row in db.guardianConsents().allNow()) {
                val request = runCatchingCancellable { Wire.json.decodeFromString(GuardianConsentRequest.serializer(), row.requestJson) }.getOrNull()
                    ?: continue
                ids += request.guardianIds
                if (request.subject == ConsentSubject.GUARDIAN_ADD) ids += request.subjectId
                row.decisionJson?.let { raw -> runCatchingCancellable { Wire.json.decodeFromString(GuardianDecision.serializer(), raw) }.getOrNull() }
                    ?.let { ids += it.guardianId }
            }
            return ids
        }

        /**
         * Startup, before the bridge reads the identity: a requested switch is carried out. The database moves first
         * (one transaction, phase SWITCHED), the secret second; a crash in between is finished at the next start
         * because the pending seed is deleted only after the identity secret was replaced.
         */
        fun completePendingSwitch(db: AppDatabase, settings: Settings, secrets: IdentitySecrets, nowMs: Long): Boolean {
            val state = loadRotation(settings::getRaw)?.takeIf { it.phase != OwnRotationPhase.SENDING }
            val pending = state?.let { secrets.pendingSeed() }
            if (state == null || pending == null || !switchMayRun(state, pending, secrets)) return false
            val r = state.rotation
            if (state.phase == OwnRotationPhase.SWITCH_REQUESTED) {
                db.runInTransaction {
                    val circlesBefore = db.grants().groupsNow().mapNotNull { row ->
                        val g = runCatchingCancellable { Wire.json.decodeFromString(app.pulse4.sharing.Group.serializer(), row.json) }.getOrNull()
                        if (g != null && r.oldId in g.effectiveAdmins && !g.dissolved) g.id to row.json else null
                    }.toMap()
                    // Who answered is written down now: the notices that are still open go away with the old key.
                    val answers = state.answers + freshAnswers(db, state)
                    // The last thing the old key signs: the admin role in its circles goes to the new identity.
                    val signers = secrets.seed()?.let { RemapSigners(old = IdentityKeys.of(it)::sign, new = IdentityKeys.of(pending)::sign) }
                    val report = IdentityRemap(db).apply(
                        IdentityChange(r.oldId, r.newId, r.oldPublicKeyB64, r.newPublicKeyB64), RemapScope.OWN, r.oldId, nowMs, signers,
                    )
                    supersedeUndecidable(db, r.oldId)
                    settings.invalidate(report.settingKeys)
                    IdentityAliasStore.add(
                        settings::getRaw, settings::put,
                        IdentityAlias(r.oldId, r.newId, r.oldPublicKeyB64, IdentityChangeKind.OWN_ROTATION, nowMs),
                        guardianRecordIds(db),
                    )
                    settings.put(
                        ROTATION_KEY,
                        Wire.json.encodeToString(
                            OwnRotation.serializer(),
                            state.copy(phase = OwnRotationPhase.SWITCHED, switchedAtMs = nowMs, circlesBefore = circlesBefore, answers = answers),
                        ),
                    )
                    // A saved backup that moved the old key no longer takes over what the contacts now follow.
                    if (!settings.getRaw(IdentityTransfer.KEY_MOVE_SAVED).isNullOrBlank()) settings.put(IdentityTransfer.KEY_MOVE_SAVED, "")
                }
            }
            if (secrets.seed()?.let { IdentityKeys.of(it).id } != r.newId) secrets.replaceIdentity(pending)
            secrets.deletePendingSeed()
            PLog.i(TAG) { "Own identity switched to the rotated key" }
            return true
        }

        /** The kept key is the one of the record, and a switch not carried out yet starts from the rotated identity. */
        private fun switchMayRun(state: OwnRotation, pending: ByteArray, secrets: IdentitySecrets): Boolean {
            val r = state.rotation
            val problem = when {
                IdentityKeys.of(pending).id != r.newId -> "Pending identity does not match the rotation record; switch not done"
                state.phase == OwnRotationPhase.SWITCH_REQUESTED && secrets.seed()?.let { IdentityKeys.of(it).id } != r.oldId ->
                    "Identity in use is not the rotated one; switch not done"
                else -> null
            }
            if (problem != null) PLog.e(TAG) { problem }
            return problem == null
        }

        /** Requests addressed to the old identity that it can no longer decide: the child asks the new one again. */
        private fun supersedeUndecidable(db: AppDatabase, oldId: String) {
            for (row in db.guardianConsents().byRole(ConsentRole.GUARDIAN_IN.name)) {
                if (row.status != ConsentStatus.PENDING.name || !asksGuardian(row.requestJson, oldId)) continue
                db.guardianConsents().upsert(row.copy(status = ConsentStatus.SUPERSEDED.name))
            }
        }

        /**
         * Is [guardianId] one of the guardians the stored request asks? The ids of the request are compared, not the
         * text searched: a request that only mentions the id elsewhere (a name, another field) is somebody else's. A
         * request that cannot be read cannot be decided either.
         */
        private fun asksGuardian(requestJson: String, guardianId: String): Boolean {
            val request = runCatchingCancellable {
                Wire.json.decodeFromString(app.pulse4.sharing.GuardianConsentRequest.serializer(), requestJson)
            }.getOrNull()
            return request == null || guardianId in request.guardianIds
        }
    }
}
