package app.pulse4.android.di

import app.pulse4.android.data.CircleCharterStore
import app.pulse4.android.data.StoredCircleCharter
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.CharterCrypto
import app.pulse4.sharing.CharterFit
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CharterView
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.E2eeCrypto
import java.security.SecureRandom
import java.util.Base64

/** Ed25519 and the identity of a key, as circle charters need them ([CharterCrypto]). */
internal class CharterSignatures(
    /** The delivery identity of a public key, as the transport derives it. */
    private val deriveIdentity: (publicKeyB64: String) -> String = ReticulumBridge::derivePrimaryDeliveryHash,
) : CharterCrypto {
    private fun decode(b64: String, size: Int): ByteArray? =
        runCatchingCancellable { Base64.getDecoder().decode(b64) }.getOrNull()?.takeIf { it.size == size }

    override fun identityOf(publicKeyB64: String): String? =
        decode(publicKeyB64, KEY_BYTES)?.let { runCatchingCancellable { deriveIdentity(publicKeyB64) }.getOrNull() }

    override fun verify(publicKeyB64: String, message: ByteArray, signatureB64: String): Boolean {
        val key = decode(publicKeyB64, KEY_BYTES)
        val signature = decode(signatureB64, SIGNATURE_BYTES)
        if (key == null || signature == null) return false
        return runCatchingCancellable { E2eeCrypto.verifyDetached(key.copyOfRange(ED25519_OFFSET, KEY_BYTES), message, signature) }
            .getOrDefault(false)
    }

    private companion object {
        const val KEY_BYTES = 64
        const val ED25519_OFFSET = 32
        const val SIGNATURE_BYTES = 64
    }
}

/**
 * The signed admin histories of the circles on this device (sixth audit, finding 2; [CircleCharters]).
 *
 * - A circle founded here gets an id bound to this device's identity ([newCircle]) and a signed genesis record.
 * - Every change this device makes as an admin is signed before it is sent ([cover]): a promotion, a handover offer,
 *   a demotion, a removal, its own leaving. A takeover (review B-13) is recorded by the member that takes over.
 * - What other admins signed arrives with their membership updates and is kept ([absorb]).
 * - The whole history travels with every membership update of this device ([charter]), so a phone that does not
 *   know the circle yet can check that this device is one of its admins.
 *
 * Circles from before the history (any id that is not founder-bound) have none; nothing is kept for them here.
 * Every read-modify-write runs in a database transaction: the receive path and the planner both write.
 */
@Suppress("TooManyFunctions") // one class on purpose: every write of a circle's history goes through here
internal class CircleCharterBook(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    /** This device's public key (Base64, 64 bytes), `null` while the transport has none. */
    private val ownPublicKey: () -> String?,
    /** Detached Ed25519 signature with the own identity key. */
    private val sign: (ByteArray) -> ByteArray,
    val crypto: CharterCrypto = CharterSignatures(),
    private val newNonce: () -> String = { ByteArray(NONCE_BYTES).also { SecureRandom().nextBytes(it) }.joinToString("") { "%02x".format(it) } },
) {
    private fun all(): Map<String, StoredCircleCharter> = CircleCharterStore.decode(settings.getRaw(CircleCharterStore.KEY))

    private fun update(circleId: String, change: (StoredCircleCharter) -> StoredCircleCharter): Unit = data.inTransaction {
        val before = all()
        val current = before[circleId] ?: StoredCircleCharter()
        val next = change(current)
        if (next != current) settings.put(CircleCharterStore.KEY, CircleCharterStore.encode(before + (circleId to next)))
    }

    /**
     * A takeover record proves nothing by itself; this device counts it when its own copy of the circle says the
     * same: the copy was taken by this device's own rules, or on its user's word.
     */
    private fun trustedBy(stored: Group?): (CharterRecord) -> Boolean = { r -> stored != null && stored.roleLength(r.subject) >= r.step }

    /** The history to send with a membership update about [circleId]; `null` when there is none. */
    fun charter(circleId: String): CircleCharter? =
        if (!CircleIds.isFounderBound(circleId)) null else all()[circleId]?.charter?.takeIf { !it.isEmpty }

    /** What the kept history proves about the admins of [g], as this device sees it. */
    fun view(g: Group): CharterView =
        if (!CircleIds.isFounderBound(g.id)) CharterView.NONE else CircleCharters.evaluate(g.id, all()[g.id]?.charter, crypto, trustedBy(g))

    /**
     * Does the kept history prove an admin of the stored copy [g], from the founder onwards? Such a circle is the
     * real one as far as anybody can tell, and its proven admins have a say in it, so a copy from somebody else is
     * refused. For any other circle (older than the history, taken over, joined on an invitation nothing could
     * verify) a copy from somebody else who calls itself its admin is shown to the user ([CircleInvitations])
     * instead of being dropped.
     */
    fun verified(g: Group): Boolean {
        if (!CircleIds.isFounderBound(g.id)) return false
        val proven = CircleCharters.evaluate(g.id, all()[g.id]?.charter, crypto).admins
        return g.effectiveAdmins.any { it in proven && it in g.members }
    }

    /** A new circle of [self]: its id is bound to this identity, and only this device can sign its first record. */
    fun newCircle(self: String, name: String, members: Set<String>): Group {
        val nonce = newNonce()
        val id = CircleIds.derive(self, nonce)
        update(id) { it.copy(nonce = nonce) }
        return Group(id, name, self, self, members + self, 1)
    }

    /**
     * Signs what the change of this device from [previous] to [updated] adds to the history. Only an admin signs:
     * this device has the role in [updated], or had it in [previous] and gave it up with this change. Returns true
     * when a record was added.
     */
    @Suppress("ReturnCount")
    fun cover(self: String, previous: Group?, updated: Group, nowMs: Long): Boolean {
        if (!CircleIds.isFounderBound(updated.id)) return false
        val had = previous != null && previous.id == updated.id && CircleAdminPolicy.hasAuthority(previous, self)
        if (!had && !CircleAdminPolicy.hasAuthority(updated, self)) return false
        val key = ownPublicKey()?.takeIf { crypto.identityOf(it) == self } ?: return false.also {
            PLog.w(TAG) { "circle history not signed: no own key" }
        }
        // Review B-13: this device took the circle over; no admin can sign that, so it says so itself.
        val tookOver = previous != null && !had && CircleMerge.between(previous, updated).takeover?.claimantId == self
        var added = false
        update(updated.id) { kept ->
            val known = kept.records.mapTo(HashSet()) { it.fact }
            val longer = extended(kept, self, key, updated, tookOver, nowMs)
            added = longer.records.any { it.fact !in known }
            // Ninth audit (22): this device's own records are added under the same cap as everybody else's.
            val charter = if (added) CharterFit.fitted(updated.id, longer, crypto, trustedBy(updated)) else longer
            if (added) kept.copy(keys = charter.keys, records = charter.records) else kept
        }
        return added
    }

    /** The history [kept] with what [self], an admin of [updated], has to sign so that it says what [updated] says. */
    @Suppress("LongParameterList")
    private fun extended(kept: StoredCircleCharter, self: String, key: String, updated: Group, tookOver: Boolean, nowMs: Long): CircleCharter {
        val drafts = ArrayList<CharterRecord>()
        val founded = kept.nonce.isNotEmpty() && CircleIds.derive(self, kept.nonce) == updated.id
        if (founded && kept.records.none { it.type == CircleCharters.GENESIS }) drafts += CircleCharters.genesis(self, kept.nonce, nowMs)
        if (tookOver) drafts += CircleCharters.takeover(self, updated.roleLength(self), nowMs)
        val charter = kept.charter.with(key, self, drafts.map { signed(updated.id, it) })
        val view = CircleCharters.evaluate(updated.id, charter, crypto, trustedBy(updated))
        return charter.with(key, self, CircleCharters.missing(updated, view, self, nowMs).map { signed(updated.id, it) })
    }

    private fun signed(circleId: String, draft: CharterRecord): CharterRecord =
        draft.copy(sig = Base64.getEncoder().encodeToString(sign(draft.canonical(circleId))))

    private fun CircleCharter.with(key: String, self: String, added: List<CharterRecord>): CircleCharter {
        val known = records.mapTo(HashSet()) { it.fact }
        val fresh = added.filter { it.fact !in known }
        return if (fresh.isEmpty()) this else CircleCharter(keys + (self to key), records + fresh)
    }

    /**
     * Keeps what the history [incoming] of a membership update adds; [stored] is the copy of the circle this device
     * keeps after the update (stored, or parked until the guardian decides). Records that prove nothing are not
     * kept. Runs inside the receive transaction.
     */
    fun absorb(stored: Group?, incoming: CircleCharter?, parked: Group? = null) {
        if (stored == null || !CircleIds.isFounderBound(stored.id)) return
        if (incoming == null || incoming.isEmpty) return
        val copies = listOfNotNull(stored, parked?.takeIf { it.id == stored.id })
        update(stored.id) { kept ->
            val known = kept.records.mapTo(HashSet()) { it.fact }
            val says = incoming.copy(records = incoming.records.filter { r -> r.fact in known || copies.any { agrees(it, r) } })
            val joined = CircleCharters.join(stored.id, kept.charter, says, crypto, trustedBy(stored))
            if (joined.records.toSet() == kept.records.toSet()) kept else kept.copy(keys = joined.keys, records = joined.records)
        }
    }

    /**
     * Ninth audit (29): the history this device keeps never says more about anybody's role than the copy of the
     * circle it keeps. A record is taken once that copy shows its subject at that role or beyond (or as the member
     * the circle is being offered to, whose record is signed with the offer).
     *
     * A signature cannot tell whether its signer still had the role when it signed: an admin that was demoted can
     * go on signing with the role it had. The copy can tell, it is joined by the rules of the circle itself. Before,
     * such a signer attached "the other admin lost the role" to a message every member takes (its own leaving), and
     * a phone that had not yet heard of the signer's demotion kept that for good: the real admin was no longer
     * proven there, and a stranger's copy of the circle was offered to the user instead of being refused. Whatever
     * is left out now comes again with every later update, and is taken once the copy agrees.
     */
    private fun agrees(copy: Group, r: CharterRecord): Boolean {
        val offered = copy.pendingAdminHandover?.takeIf { it.targetMemberId == r.subject && it.initiatedBy == r.signer }
        return r.type == CircleCharters.GENESIS || copy.roleLength(r.subject) >= r.step ||
            (offered != null && r.step == copy.roleLength(r.subject) + 1)
    }

    /**
     * Signs what the histories of the circles this device administers still lack: an admin that a co-admin on an
     * older release promoted has no record until somebody who can sign makes one. Returns the circles that got a
     * record; the caller sends them to their members.
     */
    fun maintain(self: String, groups: Collection<Group>, nowMs: Long): List<Group> =
        groups.filter { g -> CircleIds.isFounderBound(g.id) && CircleAdminPolicy.hasAuthority(g, self) }
            .filter { g -> CircleCharters.missing(g, view(g), self, nowMs).isNotEmpty() && cover(self, g, g, nowMs) }

    private companion object {
        const val TAG = "CircleCharter"
        const val NONCE_BYTES = 16
    }
}

/**
 * Review I-01 with the sixth audit (2): the signed admin history when this device's own identity changes.
 *
 * The history of a circle says which identities are its admins, and every record is signed by an identity the
 * history already shows as one. After a key rotation this device is an identity no record names. It could sign
 * nothing any more ([CircleCharters.missing] has only a proven admin sign), so a circle it administers alone would
 * be left without an admin anybody can verify: every new member would be asked whether to trust an invitation its
 * phone cannot check, and a circle with the same id from somebody else would no longer be refused.
 *
 * So, in the transaction of the switch and while the old key is still there, the old identity does what an admin
 * does for a successor:
 * - it signs the admin role of the new identity, as the remapped copy of the circle has it, and the end of its own;
 * - where its role rests on a takeover it made itself (review B-13: nobody else signed that record, and it counts
 *   only on a device whose own copy of the circle agrees), the new identity states the takeover again under its own
 *   key, because the devices that follow the rotation no longer have the old identity in their copy;
 * - a circle it founded and never signed gets its first record, which only the founder's key can make.
 *
 * The members get the records with the circle the new identity sends after the switch, and keep them
 * ([CircleCharterBook.absorb]). Nothing is signed for a circle whose history does not show the old identity as an
 * admin (a circle older than the history, an admin promoted by a co-admin on an older release): there another admin
 * signs, as before the rotation. A contact's rotation needs nothing here: a co-admin signs the role of the new
 * identity like any other it finds missing ([CircleCharterBook.cover]), and a plain member has no record.
 */
internal object CircleCharterHandover {
    /** `circles.charters` after the hand-over ([raw] is the value now), or `null` when no circle needs one. */
    @Suppress("LongParameterList")
    fun apply(
        raw: String?,
        /** The circles as they are after the change: they name the new identity. */
        groups: Collection<Group>,
        change: IdentityChange,
        signers: RemapSigners,
        crypto: CharterCrypto,
        nowMs: Long,
    ): String? {
        val oldKey = change.oldPublicKeyB64?.takeIf { crypto.identityOf(it) == change.oldId }
        val newKey = change.newPublicKeyB64?.takeIf { crypto.identityOf(it) == change.newId }
        if (oldKey == null || newKey == null) return null
        val before = CircleCharterStore.decode(raw)
        val after = before.toMutableMap()
        for (g in groups) {
            val kept = before[g.id]?.takeIf { CircleIds.isFounderBound(g.id) && !g.dissolved && change.newId in g.effectiveAdmins } ?: continue
            after[g.id] = Circle(g, change, oldKey, newKey, signers, crypto, nowMs).handOver(kept)
        }
        return if (after == before) null else CircleCharterStore.encode(after)
    }

    @Suppress("LongParameterList")
    private class Circle(
        private val g: Group,
        private val change: IdentityChange,
        private val oldKey: String,
        private val newKey: String,
        private val signers: RemapSigners,
        private val crypto: CharterCrypto,
        private val nowMs: Long,
    ) {
        private val old = change.oldId
        private val new = change.newId

        fun handOver(kept: StoredCircleCharter): StoredCircleCharter {
            var charter = kept.charter
            val founded = kept.nonce.isNotEmpty() && CircleIds.derive(old, kept.nonce) == g.id
            if (founded && charter.records.none { it.type == CircleCharters.GENESIS }) {
                charter = charter.with(old, oldKey, CircleCharters.genesis(old, kept.nonce, nowMs), signers.old)
            }
            // The role of the old identity as others can check it, and as it is with this device's own takeover
            // (which the copy of the circle now knows under the new id).
            val proven = CircleCharters.evaluate(g.id, charter, crypto) { r -> r.subject != old && g.roleLength(r.subject) >= r.step }.step(old)
            val withOwnTakeover = CircleCharters.evaluate(g.id, charter, crypto) { r -> g.roleLength(if (r.subject == old) new else r.subject) >= r.step }.step(old)
            val role = g.roleLength(new)
            charter = when {
                proven % 2 == 1 -> charter
                    .with(old, oldKey, CharterRecord(CircleCharters.ROLE, new, role, old, proven, atMs = nowMs), signers.old)
                    .with(old, oldKey, CharterRecord(CircleCharters.ROLE, old, proven + 1, old, proven, atMs = nowMs), signers.old)
                withOwnTakeover % 2 == 1 -> charter.with(new, newKey, CircleCharters.takeover(new, role, nowMs), signers.new)
                else -> charter
            }
            return if (charter.records.size == kept.records.size) kept else kept.copy(keys = charter.keys, records = charter.records)
        }

        private fun CircleCharter.with(signer: String, key: String, draft: CharterRecord, sign: (ByteArray) -> ByteArray): CircleCharter {
            if (records.any { it.fact == draft.fact }) return this
            val record = draft.copy(sig = Base64.getEncoder().encodeToString(sign(draft.canonical(g.id))))
            return CircleCharter(keys + (signer to key), records + record)
        }
    }
}
