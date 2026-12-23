package app.pulse4.sharing

/** A public key that a phone can check the signatures of one identity with. */
class GuardianSignerKey(
    val verify: SignatureVerifier,
    /**
     * The identity is a contact of this phone: its user paired with it (scanned or entered its code, or accepted its
     * request after comparing the check code). The key came from that pairing and not through a child's phone.
     */
    val pairedInPerson: Boolean,
    /**
     * Audit 10 (24): can this key say anything about the signature at all? The key of an identity that was replaced
     * since vouches only for what this phone already held when it learnt of the change; about anything that turns
     * up later the phone cannot tell (the key may be in other hands by now), which is not the same as a bad signature.
     */
    val speaksFor: (signatureHex: String) -> Boolean = { true },
)

/**
 * The key of an identity as this phone holds it, or `null`. Whoever answers here has to make sure that the key
 * belongs to the identity (an id is derived from its key); where the key came from is said by
 * [GuardianSignerKey.pairedInPerson].
 */
typealias GuardianSignerKeys = (identityId: String) -> GuardianSignerKey?

/** One consent row of a guardian's phone: the request, what became of it and the decision stored with it. */
data class HeldConsent(val request: GuardianConsentRequest, val status: ConsentStatus, val decision: GuardianDecision?)

/** How a guardian's phone knows the decision that is stored with a request. */
enum class DecisionProof {
    /** This phone signed it. */
    OWN,

    /** A guardian that this phone knows signed it, and the signature was checked with that guardian's key. */
    VERIFIED,

    /** Only the child's phone says so. It is never shown, or used, as the decision of a guardian. */
    UNVERIFIED,
}

/**
 * Audit 9 (24): what a guardian's phone may believe about the other guardians of one child.
 *
 * All that a guardian's phone hears about another guardian comes through the child's phone: the requests (whose
 * `guardianIds` the child wrote), the decisions of the others, and their public keys. A child's phone that runs a
 * changed app can make up all three, so none of them says who a guardian is. A key that comes with a decision shows
 * only that the identity signed; it never shows that the identity is a guardian. The guardians of [childId] that
 * this phone knows are therefore worked out from what it holds itself:
 *
 * 1. this phone;
 * 2. everybody whose addition this phone approved (the `GUARDIAN_ADD` request names the id and the digest of the
 *    key, and this phone signed it);
 * 3. everybody whose addition was approved, with a signature that this phone can check, by somebody it already
 *    knows as a guardian;
 * 4. a contact of this phone (the user paired with it, [GuardianSignerKey.pairedInPerson]) that signed, in a way
 *    this phone can check, the addition of this phone or of somebody the additions lead from to a guardian it
 *    knows. That person acted as the child's guardian with a key that the child had no hand in.
 *
 * A name in `guardianIds`, a contact that never signed an addition, and a key that only the child's phone passed on
 * are not enough. A guardian who was there before this phone joined is therefore known only once the two paired
 * with each other; until then its decisions stay [DecisionProof.UNVERIFIED].
 *
 * An identity and the one it was replaced by ([currentId], from the phone's own record of verified key changes) are
 * one person with one standing. That holds for the child too: what it asked under its former id still counts.
 *
 * Audit 10 (8): the child is never a guardian of itself, under whatever id. A child's phone that changed its key
 * holds two keys of one person, and a request under the former id that names the new one as a guardian is well
 * formed letter by letter. So an addition that the child signed, or that names the child as the new guardian, adds
 * nobody; a request that names the child among its own guardians is decided by nobody; and the child is in no
 * case among [knownGuardians].
 *
 * What is left open on purpose: a contact of this phone that signs an addition without being a guardian is taken
 * for one. That takes somebody the user paired with who runs a changed app and works together with the child, or a
 * user who was talked into pairing with an identity the child holds.
 */
@Suppress("TooManyFunctions")
class CoGuardianTrust(
    val selfId: String,
    val childId: String,
    held: List<HeldConsent>,
    private val keys: GuardianSignerKeys,
    /** Did the key of this phone make this signature? */
    private val signedByThisPhone: SignatureVerifier,
    /** The identity a person uses now: an id that was replaced leads to its successor, any other id to itself. */
    private val currentId: (identityId: String) -> String = { it },
) {
    /** The child under the id it has now: requests it made before it changed its key are still its requests. */
    private val child = currentId(childId)

    private val rows: Map<String, HeldConsent> =
        held.filter { currentId(it.request.childId) == child }.associateBy { it.request.requestId }

    /** The identities (as they are known now) that this phone takes for guardians of the child, itself included. */
    val knownGuardians: Set<String> = closure(held)

    fun knows(identityId: String): Boolean = currentId(identityId) in knownGuardians

    /** The request with this id as this phone holds it. */
    fun heldRequest(requestId: String): GuardianConsentRequest? = rows[requestId]?.request

    /**
     * Whether [signerId] signed [bytes]: `true` or `false` when this phone has a key of that identity, `null` when
     * it has none and so cannot tell.
     */
    fun signed(signerId: String, bytes: ByteArray, signatureHex: String): Boolean? =
        if (signerId == selfId) {
            signedByThisPhone(bytes, signatureHex)
        } else {
            keys(signerId)?.takeIf { it.speaksFor(signatureHex) }?.verify?.invoke(bytes, signatureHex)
        }

    /** The child itself, under the id it has now or one it had before. */
    private fun isChild(identityId: String): Boolean = currentId(identityId) == child

    /**
     * [decides], with the rule that a child is never among its own guardians taken by who the ids are now, not only
     * letter by letter ([GuardianConsentRequest.wellFormed]).
     */
    private fun decidesAsGuardian(request: GuardianConsentRequest, decision: GuardianDecision): Boolean {
        val requester = currentId(request.childId)
        return decides(request, decision) && !isChild(decision.guardianId) && request.guardianIds.none { currentId(it) == requester }
    }

    /** How this phone knows [decision] about [request]. */
    fun proofOf(request: GuardianConsentRequest, decision: GuardianDecision): DecisionProof {
        val checked = decidesAsGuardian(request, decision) && knows(decision.guardianId) &&
            signed(decision.guardianId, ConsentCanonical.decision(decision), decision.signatureHex) == true
        return when {
            !checked -> DecisionProof.UNVERIFIED
            currentId(decision.guardianId) == selfId -> DecisionProof.OWN
            else -> DecisionProof.VERIFIED
        }
    }

    /**
     * Does [revocation] end [request]? It has to name the request, or an older version of the same permission
     * (review B-04: a guardian who revokes what it approved also ends the version that replaced it meanwhile).
     *
     * "Meanwhile" is taken at its word. The child's phone keeps every revocation it ever got, and a revocation is
     * bound to the version it names, so an old one could be shown again against whatever was approved later for the
     * same sharing. A newer version is therefore ended only when the approval this phone holds for it was not signed
     * more than [REVOCATION_REACH_MS] after the revocation: the time a revocation may be under way, and the clocks
     * of two phones apart. Beyond that the report is worth what the child's word is worth.
     */
    fun covers(revocation: GuardianRevocation, request: GuardianConsentRequest): Boolean = when {
        revocation.childId != request.childId || request.subject == ConsentSubject.GUARDIAN_ADD -> false
        revocation.requestId == request.requestId -> revocation.permissionId == request.permissionId
        else -> namesOlderVersion(revocation, request) && reaches(revocation, request)
    }

    /** [revocation] names an older version of the permission that [request] asks for, held on this phone or not. */
    private fun namesOlderVersion(revocation: GuardianRevocation, request: GuardianConsentRequest): Boolean {
        val named = rows[revocation.requestId]?.request
        if (named != null) {
            return named.subject == request.subject && named.subjectId == request.subjectId &&
                named.permissionVersion < request.permissionVersion && revocation.permissionId == named.permissionId
        }
        val version = revocation.permissionId.substringAfterLast('#', "").toLongOrNull()
        return version != null && revocation.permissionId.substringBeforeLast('#') == request.subjectId && version < request.permissionVersion
    }

    /** The approval this phone holds for [request], if any, is not dated too long after [revocation]. */
    private fun reaches(revocation: GuardianRevocation, request: GuardianConsentRequest): Boolean {
        val approvedAtMs = rows[request.requestId]?.decision?.takeIf { it.verdict == ConsentVerdict.APPROVED }?.decidedAtMs
        return approvedAtMs == null || approvedAtMs - revocation.revokedAtMs <= REVOCATION_REACH_MS
    }

    /** An approved addition of a guardian whose signature this phone checked. */
    private class Addition(val signer: String, val subject: String, val signerPairedInPerson: Boolean)

    private fun additionIn(row: HeldConsent): Addition? {
        val d = row.decision
        val inForce = d != null && currentId(row.request.childId) == child && row.request.subject == ConsentSubject.GUARDIAN_ADD &&
            row.status == ConsentStatus.APPROVED && d.verdict == ConsentVerdict.APPROVED && decidesAsGuardian(row.request, d)
        // Audit 10 (8): the child adds nobody and is added by nobody, whichever of its keys signed or is named.
        val counts = d != null && inForce && !isChild(row.request.subjectId) &&
            signed(d.guardianId, ConsentCanonical.decision(d), d.signatureHex) == true
        if (d == null || !counts) return null
        val paired = d.guardianId != selfId && keys(d.guardianId)?.pairedInPerson == true
        return Addition(currentId(d.guardianId), currentId(row.request.subjectId), paired)
    }

    private fun closure(held: List<HeldConsent>): Set<String> {
        val additions = held.mapNotNull { additionIn(it) }
        val known = hashSetOf(selfId)
        var changed = true
        while (changed) {
            // Forward: whoever a known guardian added.
            val forward = additions.filter { it.signer in known }.count { known.add(it.subject) }
            // Backward: whose additions lead to a known guardian; of those, the ones that are contacts of this phone.
            val leading = leadingTo(known, additions)
            val backward = additions.filter { it.signerPairedInPerson && it.signer in leading }.count { known.add(it.signer) }
            changed = forward + backward > 0
        }
        // Audit 10 (8): whatever the rows say, the child is no guardian of itself.
        known.remove(child)
        return known
    }

    /** [known] and everybody from whom the [additions] lead to somebody in it. */
    private fun leadingTo(known: Set<String>, additions: List<Addition>): Set<String> {
        val leading = HashSet(known)
        var grew = true
        while (grew) grew = additions.filter { it.subject in leading }.count { leading.add(it.signer) } > 0
        return leading
    }

    companion object {
        /** How long after a revocation was signed an approval of a newer version may be dated and still be ended by it. */
        const val REVOCATION_REACH_MS = 24L * 3600 * 1000

        /** Is [decision] a decision about exactly this [request], by somebody the request was addressed to? */
        fun decides(request: GuardianConsentRequest, decision: GuardianDecision): Boolean =
            request.wellFormed && decision.schema == GuardianConsentPolicy.SCHEMA && decision.requestId == request.requestId &&
                decision.childId == request.childId && decision.guardianId in request.guardianIds &&
                decision.requestDigest == ConsentCanonical.requestDigestHex(request)
    }
}
