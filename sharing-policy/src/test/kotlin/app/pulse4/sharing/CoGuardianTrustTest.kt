package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Audit 9 (24): whom a guardian's phone takes for another guardian of the child, and what a record of a consent
 * sync is worth by that. The fake keys of [Fx] stand for keys that an id derives from: having one shows who signed,
 * never who is a guardian.
 */
class CoGuardianTrustTest {
    private val founder = Fx.GUARDIAN
    private val second = Fx.GUARDIAN2
    private val third = Fx.STRANGER
    private val links = listOf(Fx.founderLink, Fx.secondLink, Fx.link(id = "fl-3", parent = third, verifiedAtMs = 9L))

    /** The founder approved the addition of the second guardian. */
    private val secondAdded = Fx.addApproved

    /** The second guardian approved the addition of the third. */
    private val thirdAdded: ConsentRecord = Fx.guardianAdd(newGuardian = third, existing = setOf(founder, second), requestId = "a2", nonce = Fx.nonce(7))
        .let { Fx.approved(it, Fx.decide(it, signer = second)) }

    private fun verify(receiver: String, record: ConsentRecord, trust: CoGuardianTrust) =
        GuardianConsentPolicy.verifyConsentSyncRecord(receiver, Fx.CHILD, record, links, trust)

    @Test
    fun `a guardian knows itself and whoever it added itself`() {
        val trust = Fx.trust(founder, holds = listOf(secondAdded))
        assertEquals(setOf(founder, second), trust.knownGuardians)
        assertFalse(trust.knows(third))
        // The second guardian is no contact of the founder. Its key came through the child's phone, and that is
        // enough: the founder signed that this very identity becomes a guardian.
        val req = Fx.request(guardians = setOf(founder, second))
        assertEquals(ConsentCheck.OK, verify(founder, Fx.approved(req, Fx.decide(req, signer = second)), trust))
        // Without the key the founder cannot check anything yet.
        val noKey = Fx.trust(founder, holds = listOf(secondAdded), hasKeyOf = { false })
        assertEquals(ConsentCheck.NO_GUARDIAN_KEY, verify(founder, Fx.approved(req, Fx.decide(req, signer = second)), noKey))
        assertTrue(ConsentCheck.NO_GUARDIAN_KEY.unproven)
    }

    @Test
    fun `a name the child wrote into a request and a contact are no guardians`() {
        // The child names a contact of the guardian (a coach, say) among the guardians and lets it "decide".
        val req = Fx.request(guardians = setOf(founder, third))
        val byContact = Fx.approved(req, Fx.decide(req, signer = third))
        val trust = Fx.trust(founder, holds = listOf(secondAdded), pairedWith = setOf(third))
        assertFalse(trust.knows(third))
        assertEquals(ConsentCheck.UNKNOWN_GUARDIAN, verify(founder, byContact, trust))
        assertTrue(ConsentCheck.UNKNOWN_GUARDIAN.unproven)
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(req, requireNotNull(byContact.decision)))
    }

    @Test
    fun `an addition that only the child's phone vouches for adds nobody`() {
        // The second guardian's phone holds its own addition, signed "by the founder" with a key the child chose.
        val forged = Fx.guardianAdd().let { Fx.approved(it, Fx.decide(it, signer = third, guardianId = founder)) }
        assertEquals(setOf(second), Fx.trust(second, holds = listOf(forged), pairedWith = setOf(founder)).knownGuardians)
        // A real signature of somebody the user never paired with is the child's word too: the key came from the child.
        assertEquals(setOf(second), Fx.trust(second, holds = listOf(secondAdded)).knownGuardians)
    }

    @Test
    fun `the guardian who was there before is known once the two paired`() {
        val paired = Fx.trust(second, holds = listOf(secondAdded), pairedWith = setOf(founder))
        assertEquals(setOf(second, founder), paired.knownGuardians)
        val req = Fx.request(guardians = setOf(founder, second))
        val byFounder = Fx.decide(req, signer = founder)
        assertEquals(DecisionProof.VERIFIED, paired.proofOf(req, byFounder))
        assertEquals(DecisionProof.UNVERIFIED, Fx.trust(second, holds = listOf(secondAdded)).proofOf(req, byFounder))
        // Pairing alone is not enough: the contact has to have signed an addition that leads to this phone.
        assertEquals(setOf(second), Fx.trust(second, pairedWith = setOf(founder)).knownGuardians)
        val elsewhere = Fx.guardianAdd(newGuardian = "somebody", requestId = "a9").let { Fx.approved(it, Fx.decide(it, signer = founder)) }
        assertEquals(setOf(second), Fx.trust(second, holds = listOf(elsewhere), pairedWith = setOf(founder)).knownGuardians)
    }

    @Test
    fun `additions are followed in both directions from what the phone knows`() {
        // The third guardian paired with the founder, not with the second one who approved its addition.
        val viaFounder = Fx.trust(third, holds = listOf(secondAdded, thirdAdded), pairedWith = setOf(founder))
        assertEquals(setOf(third, founder, second), viaFounder.knownGuardians)
        assertEquals(setOf(third), Fx.trust(third, holds = listOf(secondAdded, thirdAdded)).knownGuardians)
        // The founder added the second one, who added the third.
        assertEquals(setOf(founder, second, third), Fx.trust(founder, holds = listOf(secondAdded, thirdAdded)).knownGuardians)
        // Without the second guardian's key its signature on the third one's addition cannot be checked.
        assertEquals(setOf(founder, second), Fx.trust(founder, holds = listOf(secondAdded, thirdAdded), hasKeyOf = { it != second }).knownGuardians)
    }

    @Test
    fun `only an addition that is in force counts`() {
        val rejected = Fx.guardianAdd().let { ConsentRecord(it, ConsentStatus.REJECTED, Fx.decide(it, verdict = ConsentVerdict.REJECTED)) }
        assertEquals(setOf(founder), Fx.trust(founder, holds = listOf(rejected)).knownGuardians)
        assertEquals(setOf(founder), Fx.trust(founder, holds = listOf(secondAdded.copy(status = ConsentStatus.SUPERSEDED))).knownGuardians)
        assertEquals(setOf(founder), Fx.trust(founder, holds = listOf(secondAdded.copy(status = ConsentStatus.REVOKED))).knownGuardians)
        val otherRequest = secondAdded.copy(decision = Fx.decide(Fx.guardianAdd(requestId = "other")))
        assertEquals(setOf(founder), Fx.trust(founder, holds = listOf(otherRequest)).knownGuardians)
    }

    @Test
    fun `a guardian that changed its key stays the same guardian`() {
        val keys = FakeKeys(mapOf(founder to "guardian-secret", "second-before" to "old-secret", second to "guardian2-secret"))
        val addedBefore = Fx.guardianAdd(newGuardian = "second-before")
            .let { Fx.approved(it, Fx.decide(it, signer = founder)) }
        val current: (String) -> String = { if (it == "second-before") second else it }
        val trust = Fx.trust(founder, holds = listOf(addedBefore), currentId = current, keys = keys)
        assertTrue(trust.knows("second-before") && trust.knows(second))
        val unaware = Fx.trust(founder, holds = listOf(addedBefore), keys = keys)
        assertTrue(unaware.knows("second-before") && !unaware.knows(second))
    }

    /** A decision about [req] in the name of [signer], signed with the key that [keys] holds for it. */
    private fun decideWith(keys: FakeKeys, req: GuardianConsentRequest, signer: String): GuardianDecision {
        val unsigned = Fx.decide(req, guardianId = signer).copy(signatureHex = "")
        return unsigned.copy(signatureHex = keys.sign(signer, ConsentCanonical.decision(unsigned)))
    }

    @Test
    fun `a replaced key vouches only for what the phone held and its standing follows no in-person replacement`() {
        // Audit 10 (24): guardian2 was added by this phone's approval and approved a sharing.
        val add = Fx.guardianAdd()
        val share = Fx.request(guardians = setOf(Fx.GUARDIAN, Fx.GUARDIAN2))
        val held = Fx.decide(share, signer = Fx.GUARDIAN2)
        val late = Fx.decide(share, signer = Fx.GUARDIAN2, decidedAtMs = Fx.NOW + 5)
        val rows = listOf(Fx.approved(add), ConsentRecord(share, ConsentStatus.APPROVED, held))
        // Its key was replaced since: the old key speaks for the signature the phone already held, for no other.
        val trust = CoGuardianTrust(
            selfId = Fx.GUARDIAN, childId = Fx.CHILD, held = rows.map { HeldConsent(it.request, it.status, it.decision) },
            keys = { id -> Fx.keys.resolver(id)?.let { v -> GuardianSignerKey(v, pairedInPerson = false, speaksFor = { it == held.signatureHex }) } },
            signedByThisPhone = { bytes, sig -> Fx.keys.sign(Fx.GUARDIAN, bytes) == sig },
        )
        assertEquals(DecisionProof.VERIFIED, trust.proofOf(share, held))
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(share, late))
        assertEquals(null, trust.signed(Fx.GUARDIAN2, ConsentCanonical.decision(late), late.signatureHex), "cannot tell is not a bad signature")

        val aliases = IdentityAliases(
            listOf(
                IdentityAlias("signed-old", "signed-new", "k1", IdentityChangeKind.SIGNED_ROTATION, 1L),
                IdentityAlias("lost-old", "lost-new", "k2", IdentityChangeKind.IN_PERSON, 2L),
                IdentityAlias("signed-new", "signed-newer", "k3", IdentityChangeKind.OWN_ROTATION, 3L),
                IdentityAlias("replaced-guardian", "successor", "k4", IdentityChangeKind.GUARDIAN_SUCCESSION, 4L),
            ),
        )
        assertEquals("signed-newer", aliases.standing("signed-old"))
        assertEquals("k1", aliases.standingKey("signed-old"))
        assertEquals("lost-old", aliases.standing("lost-old"), "an identity replaced in person does not share the new one's standing")
        assertEquals(null, aliases.standingKey("lost-old"), "and its key verifies nothing")
        assertEquals("lost-new", aliases.current("lost-old"), "the contact itself did move")
        assertEquals("successor" to "k4", aliases.standing("replaced-guardian") to aliases.standingKey("replaced-guardian"))
    }

    @Test
    fun `a child that changed its key is never a guardian of itself`() {
        // Audit 10 (8): the child's phone holds its former key and its new one, and the guardian paired with the
        // child. Under the former id the changed app "asks" the new id to add this guardian and signs the approval.
        val former = "child-before"
        val current: (String) -> String = { if (it == former) Fx.CHILD else it }
        val bySelf = Fx.guardianAdd(newGuardian = founder, existing = setOf("x"), requestId = "c1")
            .copy(childId = former, guardianIds = setOf(Fx.CHILD))
            .let { Fx.approved(it, Fx.decide(it, signer = Fx.CHILD)) }
        assertTrue(bySelf.request.wellFormed, "letter by letter the request names no guardian that is the child")
        // With the same hand it adds an accomplice.
        val accomplice = Fx.guardianAdd(newGuardian = third, existing = setOf("x"), requestId = "c2", nonce = Fx.nonce(8))
            .copy(childId = former, guardianIds = setOf(Fx.CHILD))
            .let { Fx.approved(it, Fx.decide(it, signer = Fx.CHILD)) }
        val trust = Fx.trust(founder, holds = listOf(bySelf, accomplice), pairedWith = setOf(Fx.CHILD), currentId = current)
        assertEquals(setOf(founder), trust.knownGuardians)
        assertFalse(trust.knows(Fx.CHILD) || trust.knows(former) || trust.knows(third))
        // What the child then "approves" for itself is the child's word, never a guardian's decision.
        val share = Fx.request(guardians = setOf(founder), requestId = "r7").copy(childId = former, guardianIds = setOf(founder, Fx.CHILD))
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(share, Fx.decide(share, signer = Fx.CHILD)))
    }

    @Test
    fun `the child's former id and key do not make it a guardian either`() {
        // The other way round: the request is under the id the child has now and names the former one as a guardian.
        val former = "child-before"
        val current: (String) -> String = { if (it == former) Fx.CHILD else it }
        val keys = FakeKeys(mapOf(founder to "guardian-secret", Fx.CHILD to "child-secret", former to "former-secret", third to "stranger-secret"))
        val byFormer = Fx.guardianAdd(newGuardian = founder, existing = setOf(former), requestId = "c3")
            .let { Fx.approved(it, decideWith(keys, it, former)) }
        val accomplice = Fx.guardianAdd(newGuardian = third, existing = setOf(former), requestId = "c4", nonce = Fx.nonce(9))
            .let { Fx.approved(it, decideWith(keys, it, former)) }
        val trust = Fx.trust(founder, holds = listOf(byFormer, accomplice), pairedWith = setOf(Fx.CHILD), currentId = current, keys = keys)
        assertEquals(setOf(founder), trust.knownGuardians)
        val share = Fx.request(guardians = setOf(founder, former), requestId = "r8")
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(share, decideWith(keys, share, former)))
    }

    @Test
    fun `an addition that names the child adds nobody, whoever approved it`() {
        // The child proposes "another parent" that is its own former identity, and this guardian approves it.
        val former = "child-before"
        val current: (String) -> String = { if (it == former) Fx.CHILD else it }
        val keys = FakeKeys(mapOf(founder to "guardian-secret", Fx.CHILD to "child-secret", former to "former-secret"))
        val childAdded = Fx.guardianAdd(newGuardian = former, requestId = "c5").let { Fx.approved(it, Fx.decide(it, signer = founder)) }
        val trust = Fx.trust(founder, holds = listOf(childAdded), currentId = current, keys = keys)
        assertEquals(setOf(founder), trust.knownGuardians)
        assertFalse(trust.knows(former) || trust.knows(Fx.CHILD))
        val share = Fx.request(guardians = setOf(founder, former), requestId = "r9")
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(share, decideWith(keys, share, former)))
        // A request that names the child among its own guardians is decided by nobody, not even by this phone.
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(share, Fx.decide(share, signer = founder)))
    }

    @Test
    fun `how a stored decision is known`() {
        val trust = Fx.trust(founder, holds = listOf(secondAdded))
        val req = Fx.request(guardians = setOf(founder, second))
        assertEquals(DecisionProof.OWN, trust.proofOf(req, Fx.decide(req, signer = founder)))
        assertEquals(DecisionProof.VERIFIED, trust.proofOf(req, Fx.decide(req, signer = second)))
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(req, Fx.decide(req, signer = third, guardianId = second)), "signed by another key")
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(req, Fx.decide(req, signer = third, guardianId = founder)), "this phone did not sign it")
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(req, Fx.decide(req, signer = second, digest = "ff".repeat(32))), "about another request")
        val notAsked = Fx.request(guardians = setOf(founder), requestId = "r9")
        assertEquals(DecisionProof.UNVERIFIED, trust.proofOf(notAsked, Fx.decide(notAsked, signer = second)), "the request does not name the signer")
    }

    @Test
    fun `a decision in this phone's own name has to carry this phone's signature`() {
        val trust = Fx.trust(founder)
        val req = Fx.request()
        assertEquals(ConsentCheck.OK, verify(founder, Fx.approved(req), trust))
        val forged = Fx.approved(req, Fx.decide(req, signer = third, guardianId = founder))
        assertEquals(ConsentCheck.BAD_SIGNATURE, verify(founder, forged, trust))
    }

    @Test
    fun `revoked is taken only with the revocation of a guardian the phone knows`() {
        val trust = Fx.trust(founder, holds = listOf(secondAdded))
        val req = Fx.request(guardians = setOf(founder, second))
        fun revoked(revocation: GuardianRevocation?, about: GuardianConsentRequest = req) =
            verify(founder, ConsentRecord(about, ConsentStatus.REVOKED, revocation = revocation), trust)
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, revoked(null))
        assertEquals(ConsentCheck.OK, revoked(Fx.revocation(req, signer = second)))
        assertEquals(ConsentCheck.OK, revoked(Fx.revocation(req, signer = founder)), "this phone's own revocation")
        // Somebody the phone does not know as a guardian, even with a valid signature:
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, revoked(Fx.revocation(req, signer = third)))
        // A forged signature under a guardian's name is refused outright:
        assertEquals(ConsentCheck.BAD_SIGNATURE, revoked(Fx.revocation(req, signer = third, guardianId = second)))
        // A revocation of something else proves nothing about this request:
        val other = Fx.request(grant = Fx.grant(id = "g2"), guardians = setOf(founder, second), requestId = "r2", nonce = Fx.nonce(2))
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, revoked(Fx.revocation(other, signer = second)))
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, revoked(Fx.revocation(req, signer = second).copy(childId = "another-child")))
        // The addition of a guardian cannot be revoked at all:
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, revoked(Fx.revocation(secondAdded.request, signer = founder), about = secondAdded.request))
    }

    @Test
    fun `the revocation of an older version ends the newest one`() {
        val v1 = Fx.request(guardians = setOf(founder, second), requestId = "r1", version = 1)
        val v2 = Fx.request(guardians = setOf(founder, second), requestId = "r2", nonce = Fx.nonce(2), version = 2, baseline = v1.t)
        val revokesV1 = Fx.revocation(v1, signer = second)
        // Review B-04, with the older request on this phone and without it:
        val holdsV1 = Fx.trust(founder, holds = listOf(secondAdded, Fx.approved(v1)))
        assertEquals(ConsentCheck.OK, verify(founder, ConsentRecord(v2, ConsentStatus.REVOKED, revocation = revokesV1), holdsV1))
        val holdsNeither = Fx.trust(founder, holds = listOf(secondAdded))
        assertEquals(ConsentCheck.OK, verify(founder, ConsentRecord(v2, ConsentStatus.REVOKED, revocation = revokesV1), holdsNeither))
        // Never the other way round: revoking the newer version says nothing about an older one.
        val revokesV2 = Fx.revocation(v2, signer = second)
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, verify(founder, ConsentRecord(v1, ConsentStatus.REVOKED, revocation = revokesV2), holdsV1))
        // And not across permissions that only share the version number.
        val otherGrant = Fx.request(grant = Fx.grant(id = "g2"), guardians = setOf(founder, second), requestId = "r3", nonce = Fx.nonce(3), version = 2)
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, verify(founder, ConsentRecord(otherGrant, ConsentStatus.REVOKED, revocation = revokesV1), holdsNeither))
    }

    @Test
    fun `an old revocation shown again does not end what this phone approved long after it`() {
        val day = 24L * 3600 * 1000
        val v1 = Fx.request(guardians = setOf(founder, second), requestId = "r1", version = 1)
        val v2 = Fx.request(guardians = setOf(founder, second), requestId = "r2", nonce = Fx.nonce(2), version = 2, baseline = v1.t)
        val revokesV1 = Fx.revocation(v1, signer = second, revokedAtMs = Fx.NOW)
        fun reportedRevoked(v2ApprovedAtMs: Long, revocation: GuardianRevocation = revokesV1): ConsentCheck {
            val trust = Fx.trust(founder, holds = listOf(secondAdded, Fx.approved(v2, Fx.decide(v2, decidedAtMs = v2ApprovedAtMs))))
            return verify(founder, ConsentRecord(v2, ConsentStatus.REVOKED, revocation = revocation), trust)
        }
        // The second guardian revoked version 1. Weeks later the child asked again and the founder approved version 2.
        // The child's phone still has the old revocation; shown against version 2 it proves nothing.
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, reportedRevoked(v2ApprovedAtMs = Fx.NOW + 20 * day))
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, reportedRevoked(v2ApprovedAtMs = Fx.NOW + CoGuardianTrust.REVOCATION_REACH_MS + 1))
        // Review B-04 stays: version 2 was approved while the revocation was under way, or before it was signed.
        assertEquals(ConsentCheck.OK, reportedRevoked(v2ApprovedAtMs = Fx.NOW + CoGuardianTrust.REVOCATION_REACH_MS))
        assertEquals(ConsentCheck.OK, reportedRevoked(v2ApprovedAtMs = Fx.NOW - 60_000))
        // A revocation of version 2 itself ends it whenever it was signed.
        assertEquals(ConsentCheck.OK, reportedRevoked(Fx.NOW + 20 * day, Fx.revocation(v2, signer = second, revokedAtMs = Fx.NOW)))
    }
}
