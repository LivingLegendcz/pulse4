package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** A guardian's action taken from a view that is one step behind still has the effect the guardian meant. */
class ConsentReconciliationTest {
    private val now = Fx.NOW
    private val link = Fx.link()
    private val both = setOf(Fx.GUARDIAN, Fx.GUARDIAN2)
    private val links = listOf(Fx.founderLink, Fx.secondLink)

    private val v1 = Fx.request(guardians = both, requestId = "r1", version = 1)
    private val wider = Fx.grant(fields = setOf(Field.SLEEP_DURATION, Field.SLEEP_SCORE, Field.SLEEP_STAGES))
    private val v2 = Fx.request(grant = wider, guardians = both, requestId = "r2", nonce = Fx.nonce(2), version = 2, baseline = v1.t)

    @Test
    fun `a guardian who revokes the version it knows revokes the newer approved version of the same sharing`() {
        // child side after guardian2 approved v2: v1 superseded, v2 approved
        val records = listOf(
            Fx.approved(v1).copy(status = ConsentStatus.SUPERSEDED),
            Fx.approved(v2, Fx.decide(v2, signer = Fx.GUARDIAN2)),
        ) + Fx.addApproved
        assertTrue(GuardianConsentPolicy.isEffective(wider, AgeState.MINOR, links, records, emptySet(), now))
        val revocation = Fx.revocation(v1)
        assertEquals(
            ConsentCheck.OK,
            GuardianConsentPolicy.verifyRevocation(Fx.CHILD, Fx.GUARDIAN, revocation, records, links, Fx.keys.resolver),
        )
        assertEquals("r2", GuardianConsentPolicy.revocationTarget(revocation, records)?.request?.requestId)
    }

    @Test
    fun `a revocation of a replaced version reaches the newest waiting version when nothing newer is approved`() {
        val v3 = Fx.request(grant = wider, guardians = both, requestId = "r3", nonce = Fx.nonce(3), version = 3)
        val records = listOf(Fx.pending(v1).copy(status = ConsentStatus.SUPERSEDED), Fx.pending(v2), Fx.pending(v3))
        assertEquals("r3", GuardianConsentPolicy.revocationTarget(Fx.revocation(v1), records)?.request?.requestId)
    }

    @Test
    fun `a revocation has nothing to end when the request was only withdrawn or a newer version is already revoked`() {
        val withdrawn = listOf(Fx.pending(v1).copy(status = ConsentStatus.SUPERSEDED)) + Fx.addApproved
        assertNull(GuardianConsentPolicy.revocationTarget(Fx.revocation(v1), withdrawn))
        assertEquals(
            ConsentCheck.NOT_APPROVED,
            GuardianConsentPolicy.verifyRevocation(Fx.CHILD, Fx.GUARDIAN, Fx.revocation(v1), withdrawn, links, Fx.keys.resolver),
        )
        val alreadyRevoked = listOf(
            Fx.approved(v1).copy(status = ConsentStatus.SUPERSEDED),
            Fx.approved(v2, Fx.decide(v2, signer = Fx.GUARDIAN2)).copy(status = ConsentStatus.REVOKED),
        )
        assertNull(GuardianConsentPolicy.revocationTarget(Fx.revocation(v1), alreadyRevoked))
        // a rejected or expired request stays out of reach as before
        assertNull(GuardianConsentPolicy.revocationTarget(Fx.revocation(v1), listOf(Fx.pending(v1).copy(status = ConsentStatus.EXPIRED))))
    }

    @Test
    fun `a child whose phone clock runs 8 days ahead still gets its request through`() {
        val day = 24L * 3600 * 1000
        val skewed = Fx.request(issuedAtMs = now + 8 * day)
        val atGuardian = listOf(now + 3_600_000L, now + 3 * day, now + 7 * day - 60_000L).map { realNow ->
            GuardianConsentPolicy.verifyIncomingRequest(Fx.GUARDIAN, Fx.CHILD, skewed, listOf(link), emptyList(), realNow)
        }
        assertEquals(listOf(ConsentCheck.OK, ConsentCheck.OK, ConsentCheck.OK), atGuardian)
        // the guardian does not keep such a request open longer than the validity the child asked for
        val received = now + 3_600_000L
        assertEquals(received + GuardianConsentPolicy.DEFAULT_REQUEST_TTL_MS, GuardianConsentPolicy.effectiveExpiry(skewed, received))
        // a request with an honest clock keeps its own expiry
        val honest = Fx.request()
        assertEquals(honest.expiresAtMs, GuardianConsentPolicy.effectiveExpiry(honest, now))
    }

    @Test
    fun `a request with a validity longer than allowed or already expired is still refused`() {
        val tooLong = Fx.request().let { it.copy(expiresAtMs = it.issuedAtMs + GuardianConsentPolicy.MAX_REQUEST_TTL_MS + 1) }
        assertEquals(
            ConsentCheck.INVALID_VALIDITY,
            GuardianConsentPolicy.verifyIncomingRequest(Fx.GUARDIAN, Fx.CHILD, tooLong, listOf(link), emptyList(), now),
        )
        val old = Fx.request()
        assertEquals(
            ConsentCheck.EXPIRED,
            GuardianConsentPolicy.verifyIncomingRequest(Fx.GUARDIAN, Fx.CHILD, old, listOf(link), emptyList(), old.expiresAtMs + 1),
        )
    }

    @Test
    fun `the child may tell a guardian that a request was withdrawn or expired but never that it is pending`() {
        val req = Fx.request()
        fun check(status: ConsentStatus) = GuardianConsentPolicy.verifyConsentSyncRecord(
            Fx.GUARDIAN, Fx.CHILD, ConsentRecord(req, status), listOf(link), Fx.trust(Fx.GUARDIAN),
        )
        assertEquals(ConsentCheck.OK, check(ConsentStatus.SUPERSEDED))
        assertEquals(ConsentCheck.OK, check(ConsentStatus.EXPIRED))
        // Audit 9 (24): this used to be OK. "Revoked" is a guardian's act; without the revocation it is the child's
        // word and worth as much as "withdrawn" ([ConsentCheck.unproven]).
        assertEquals(ConsentCheck.UNPROVEN_REVOCATION, check(ConsentStatus.REVOKED))
        assertTrue(ConsentCheck.UNPROVEN_REVOCATION.unproven)
        assertEquals(ConsentCheck.MALFORMED, check(ConsentStatus.PENDING))
    }

    @Test
    fun `adults end a family link from either side and a child still cannot drop a verified guardian`() {
        val adultLink = Fx.link(id = "fa", parent = "partner-a", child = "partner-b", profile = AgeProfile.ADULT)
        assertTrue(FamilyLinkPolicy.canRemove(adultLink, "partner-b"))
        assertTrue(FamilyLinkPolicy.canRemove(adultLink, "partner-a"))
        assertTrue(FamilyLinkPolicy.isValidRemoteRevoke(adultLink, "partner-b", "partner-a"))
        assertEquals(FamilyLinkStatus.REVOKED, FamilyLinkPolicy.removeLink(adultLink, "partner-b").status)
        val guardianLink = Fx.link()
        assertTrue(FamilyLinkPolicy.canRemove(guardianLink, Fx.GUARDIAN))
        assertEquals(false, FamilyLinkPolicy.canRemove(guardianLink, Fx.CHILD))
        assertEquals(false, FamilyLinkPolicy.isValidRemoteRevoke(guardianLink, Fx.CHILD, Fx.GUARDIAN))
        assertEquals(false, FamilyLinkPolicy.canRemove(adultLink, Fx.STRANGER))
    }
}
