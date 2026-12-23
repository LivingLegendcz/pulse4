package app.pulse4.sharing

import java.util.Base64
import kotlinx.serialization.Serializable

/**
 * Review G-01 / I-01: an identity (one Ed25519/X25519 key pair, its id is the LXMF delivery hash of the key) used to
 * be bound to one phone for ever. These types let a person move to a new identity without losing what hangs on the
 * old one: a key rotation signed by the old key ([IdentityRotation]), the in-person confirmation "this is the new
 * identity of X" and a guardian succession on a child's phone ([GuardianSuccession]). Each change is remembered as an
 * [IdentityAlias], which keeps the old public key so that what the old identity signed stays verifiable.
 */
@Serializable
enum class IdentityChangeKind {
    /** The old key signed the new one ([IdentityRotation]); every relationship moves, consent included. */
    SIGNED_ROTATION,

    /** Confirmed in person on this device after pairing the new identity; guardian consent does not move. */
    IN_PERSON,

    /** A guardian replaced through [GuardianSuccession] on the child's phone. */
    GUARDIAN_SUCCESSION,

    /** This device's own former identity (it rotated its key). */
    OWN_ROTATION,
}

/** [oldId] was replaced by [newId]; [oldPublicKeyB64] (64 B, X25519 ‖ Ed25519) verifies what [oldId] signed. */
@Serializable
data class IdentityAlias(
    val oldId: String,
    val newId: String,
    val oldPublicKeyB64: String,
    val kind: IdentityChangeKind,
    val atMs: Long,
)

/** Read-only view of the aliases of this device. Chains (A→B→C) are followed; cycles are cut. */
class IdentityAliases(entries: Collection<IdentityAlias>) {
    val entries: List<IdentityAlias> = entries.sortedBy { it.atMs }
    private val byOld: Map<String, IdentityAlias> = this.entries.associateBy { it.oldId }
    private val byNew: Map<String, List<IdentityAlias>> = this.entries.groupBy { it.newId }

    fun aliasOf(oldId: String): IdentityAlias? = byOld[oldId]

    /** The id [id] is known under now (itself when it never changed). */
    fun current(id: String): String {
        var cur = id
        val seen = HashSet<String>()
        while (seen.add(cur) && seen.size <= MAX_CHAIN) cur = byOld[cur]?.newId ?: return cur
        return cur
    }

    /** Every earlier id of [id], nearest first, [id] itself excluded. */
    fun formerIds(id: String): List<String> {
        val out = ArrayList<String>()
        val seen = hashSetOf(id)
        var frontier = listOf(id)
        while (frontier.isNotEmpty() && out.size < MAX_CHAIN) {
            frontier = frontier.flatMap { n -> byNew[n].orEmpty().map { it.oldId } }.filter { seen.add(it) }
            out += frontier
        }
        return out
    }

    /** The public key a retired id had, for checking what it signed while it was in use. */
    fun retiredKey(id: String): String? = byOld[id]?.oldPublicKeyB64

    /**
     * Audit 10 (24): the key of a retired id as far as it still says anything about a guardian's decisions, or
     * `null`. An id replaced by an in-person confirmation ([IdentityChangeKind.IN_PERSON]) was replaced because its
     * key is lost or in somebody else's hands: nothing vouches for what that key signs, so it verifies nothing.
     */
    fun standingKey(id: String): String? = byOld[id]?.takeIf { IdentityRotationPolicy.keepsStanding(it.kind) }?.oldPublicKeyB64

    /**
     * Audit 10 (24): the id whose standing as a guardian [id] has now. Like [current], but an in-person confirmation
     * is not followed: the new identity of that person starts with what it does itself, and the old id never
     * borrows the new one's standing.
     */
    fun standing(id: String): String {
        var cur = id
        val seen = HashSet<String>()
        while (seen.add(cur) && seen.size <= MAX_CHAIN) {
            cur = byOld[cur]?.takeIf { IdentityRotationPolicy.keepsStanding(it.kind) }?.newId ?: return cur
        }
        return cur
    }

    companion object {
        const val MAX_CHAIN = 16
        val NONE = IdentityAliases(emptyList())
    }
}

/**
 * The old identity hands everything over to a new one. Both keys sign the same canonical bytes
 * ([IdentityRotationCanonical]): the old key proves the change comes from the person, the new key that the new
 * identity really holds its key (nobody can name someone else's key as their successor).
 */
@Serializable
data class IdentityRotation(
    val schema: Int = SCHEMA,
    val oldId: String,
    val oldPublicKeyB64: String,
    val newId: String,
    val newPublicKeyB64: String,
    val issuedAtMs: Long,
    val oldSignatureHex: String = "",
    val newSignatureHex: String = "",
) {
    companion object {
        const val SCHEMA = 1
    }
}

/** Old guardian key → its ward: "my new identity is your guardian", as an ordinary signed `GUARDIAN_ADD` approval. */
@Serializable
data class GuardianCarryOver(
    val request: GuardianConsentRequest,
    val decision: GuardianDecision,
)

/** Payload of `identity.rotate`. [guardianCarryOver] is set only in the copy sent to a ward of the rotating guardian. */
@Serializable
data class IdentityRotationNotice(
    val schema: Int = 1,
    val rotation: IdentityRotation,
    val guardianCarryOver: GuardianCarryOver? = null,
)

object IdentityRotationCanonical {
    const val HEADER = "P4-IR-v1"

    fun bytes(r: IdentityRotation): ByteArray {
        val sb = StringBuilder().append(HEADER).append('\n')
        fun line(key: String, value: String) = sb.append(key).append('=').append(value).append('\n')
        line("schema", r.schema.toString())
        line("oldId", ConsentCanonical.esc(r.oldId))
        line("oldKey", ConsentCanonical.esc(r.oldPublicKeyB64))
        line("newId", ConsentCanonical.esc(r.newId))
        line("newKey", ConsentCanonical.esc(r.newPublicKeyB64))
        line("issuedAtMs", r.issuedAtMs.toString())
        return sb.toString().toByteArray(Charsets.UTF_8)
    }
}

enum class RotationCheck {
    OK,
    UNSUPPORTED_SCHEMA,
    MALFORMED,
    SAME_IDENTITY,

    /** A key does not derive to the id it is given for. */
    KEY_ID_MISMATCH,

    /** The message did not come from the old identity itself. */
    NOT_FROM_OLD_IDENTITY,

    /** The old identity is not a contact of this device. */
    UNKNOWN_OLD_IDENTITY,

    /** The contact's stored key is not the old key of the record. */
    OLD_KEY_MISMATCH,
    BAD_OLD_SIGNATURE,
    BAD_NEW_SIGNATURE,
    ISSUED_IN_FUTURE,
    ;

    val ok: Boolean get() = this == OK
}

/** Verifies a signed public key with its own key: `(publicKeyB64, bytes, signatureHex) -> valid`. */
typealias KeySignatureVerifier = (publicKeyB64: String, bytes: ByteArray, signatureHex: String) -> Boolean

object IdentityRotationPolicy {
    /** A record may be dated this far ahead of the receiving phone's clock. */
    const val MAX_CLOCK_SKEW_MS: Long = 24L * 3600 * 1000
    private const val MAX_SIGNATURE_HEX = 1024
    private val HEX = Regex("^[0-9a-f]+$")

    /** The record before signing; both keys then sign [IdentityRotationCanonical.bytes] of it. */
    fun unsigned(oldId: String, oldKeyB64: String, newId: String, newKeyB64: String, nowMs: Long): IdentityRotation =
        IdentityRotation(oldId = oldId, oldPublicKeyB64 = oldKeyB64, newId = newId, newPublicKeyB64 = newKeyB64, issuedAtMs = nowMs)

    /**
     * Receiving contact: may [rotation], delivered by the authenticated [sender], replace the contact [rotation.oldId]?
     * [storedOldKeyB64] is the key this device holds for the old identity (`null` = not a contact). [idOfKey] derives the
     * identity id from a public key (`null` for a malformed key).
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongParameterList")
    fun verify(
        rotation: IdentityRotation,
        sender: String,
        storedOldKeyB64: String?,
        idOfKey: (String) -> String?,
        verifySignature: KeySignatureVerifier,
        nowMs: Long,
    ): RotationCheck {
        if (rotation.schema != IdentityRotation.SCHEMA) return RotationCheck.UNSUPPORTED_SCHEMA
        val fields = listOf(rotation.oldId, rotation.newId, rotation.oldPublicKeyB64, rotation.newPublicKeyB64)
        if (fields.any { it.isBlank() } || !isSignature(rotation.oldSignatureHex) || !isSignature(rotation.newSignatureHex)) {
            return RotationCheck.MALFORMED
        }
        if (rotation.oldId == rotation.newId || rotation.oldPublicKeyB64 == rotation.newPublicKeyB64) return RotationCheck.SAME_IDENTITY
        if (idOfKey(rotation.oldPublicKeyB64) != rotation.oldId || idOfKey(rotation.newPublicKeyB64) != rotation.newId) {
            return RotationCheck.KEY_ID_MISMATCH
        }
        if (sender != rotation.oldId) return RotationCheck.NOT_FROM_OLD_IDENTITY
        if (storedOldKeyB64 == null) return RotationCheck.UNKNOWN_OLD_IDENTITY
        if (storedOldKeyB64 != rotation.oldPublicKeyB64) return RotationCheck.OLD_KEY_MISMATCH
        val bytes = IdentityRotationCanonical.bytes(rotation)
        if (!verifySignature(rotation.oldPublicKeyB64, bytes, rotation.oldSignatureHex)) return RotationCheck.BAD_OLD_SIGNATURE
        if (!verifySignature(rotation.newPublicKeyB64, bytes, rotation.newSignatureHex)) return RotationCheck.BAD_NEW_SIGNATURE
        if (rotation.issuedAtMs > nowMs + MAX_CLOCK_SKEW_MS) return RotationCheck.ISSUED_IN_FUTURE
        return RotationCheck.OK
    }

    private fun isSignature(hex: String) = hex.length in 2..MAX_SIGNATURE_HEX && hex.length % 2 == 0 && HEX.matches(hex)

    /** SHA-256 hex of the decoded public key, the digest a `GUARDIAN_ADD` request carries for the new guardian. */
    fun keyDigest(publicKeyB64: String): String =
        ConsentCanonical.sha256Hex(runCatching { Base64.getDecoder().decode(publicKeyB64) }.getOrDefault(ByteArray(0)))

    /**
     * Rotating guardian: the `GUARDIAN_ADD` request its old identity approves for [childId], so that the child's
     * phone knows the new identity as a qualified guardian through the ordinary approval record. It is addressed to the
     * old identity only; the decision is signed with the old key by the caller.
     */
    @Suppress("LongParameterList")
    fun carryOverRequest(
        requestId: String,
        nonce: String,
        rotation: IdentityRotation,
        childId: String,
        guardianName: String,
        permissionVersion: Long,
        nowMs: Long,
    ): GuardianConsentRequest = GuardianConsentPolicy.newGuardianAddRequest(
        requestId = requestId,
        nonce = nonce,
        existingGuardianIds = setOf(rotation.oldId),
        childId = childId,
        newGuardianId = rotation.newId,
        newGuardianName = guardianName,
        newGuardianKeyDigest = keyDigest(rotation.newPublicKeyB64),
        permissionVersion = permissionVersion,
        nowMs = nowMs,
    )

    /**
     * Child side, before the rotation is applied: is [carry] the old guardian's own approval of the new identity?
     * The old identity must be a qualified guardian now ([GuardianConsentPolicy.verifiedGuardians]), the request must
     * name exactly the new identity and its key, and the decision must carry the old key's signature. The record is
     * then stored as an ordinary APPROVED `GUARDIAN_ADD`; nothing else about guardian qualification changes.
     */
    @Suppress("ReturnCount", "CyclomaticComplexMethod", "LongParameterList")
    fun verifyCarryOver(
        childId: String,
        rotation: IdentityRotation,
        carry: GuardianCarryOver,
        links: List<FamilyLink>,
        records: List<ConsentRecord>,
        verifierFor: SignatureVerifierResolver,
    ): ConsentCheck {
        val req = carry.request
        val d = carry.decision
        if (req.schema != GuardianConsentPolicy.SCHEMA || d.schema != GuardianConsentPolicy.SCHEMA) return ConsentCheck.UNSUPPORTED_SCHEMA
        if (req.subject != ConsentSubject.GUARDIAN_ADD || !req.wellFormed || req.expiresAtMs <= req.issuedAtMs) return ConsentCheck.MALFORMED
        if (req.childId != childId || d.childId != childId || d.requestId != req.requestId) return ConsentCheck.ID_MISMATCH
        if (req.subjectId != rotation.newId || req.guardianIds != setOf(rotation.oldId) || d.guardianId != rotation.oldId) {
            return ConsentCheck.ID_MISMATCH
        }
        if (req.subjectKeyDigest != keyDigest(rotation.newPublicKeyB64)) return ConsentCheck.ID_MISMATCH
        if (d.verdict != ConsentVerdict.APPROVED) return ConsentCheck.NOT_APPROVED
        if (d.requestDigest != ConsentCanonical.requestDigestHex(req)) return ConsentCheck.DIGEST_MISMATCH
        if (rotation.oldId !in GuardianConsentPolicy.verifiedGuardians(childId, links, records)) return ConsentCheck.NOT_A_GUARDIAN
        val verifier = verifierFor(rotation.oldId) ?: return ConsentCheck.NO_GUARDIAN_KEY
        if (!verifier(ConsentCanonical.decision(d), d.signatureHex)) return ConsentCheck.BAD_SIGNATURE
        return ConsentCheck.OK
    }

    /**
     * Which change of a contact's identity may be applied on a device of [ageState] and with what reach. Consent that
     * a guardian gave moves only with a signed rotation (the old key vouches for the new one); an in-person
     * confirmation on a child's phone moves sharing and circles, but their approvals have to be asked for again.
     */
    fun consentMoves(kind: IdentityChangeKind): Boolean =
        kind == IdentityChangeKind.SIGNED_ROTATION || kind == IdentityChangeKind.OWN_ROTATION

    /**
     * Audit 10 (24): does what the replaced key signed as a guardian keep its worth, and does the old id share the
     * standing of the new one? Yes where the old key itself vouched for the change (a signed rotation, this
     * device's own rotation) and for a guardian that the child's phone replaced after the veto period (what that
     * guardian approved while it was one stays in force on the child's phone). Never for an in-person confirmation.
     */
    fun keepsStanding(kind: IdentityChangeKind): Boolean = kind != IdentityChangeKind.IN_PERSON
}
