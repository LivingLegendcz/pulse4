package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

/** Regression tests for the December 2026 security audit (Cloudflare security-audit skill, unit review). */
class SecurityAudit202612Test {
    private val now = Fx.NOW
    private val link = Fx.link()

    private fun circle(
        admins: Set<String> = setOf("admin-1"),
        members: Set<String> = setOf("admin-1", Fx.CHILD),
        name: String = "Family circle",
        adminId: String = "admin-1",
        version: Long = 3L,
    ) = Group("circle-1", name, adminId, adminId, members, version, admins = admins)

    private fun allowedWith(group: Group, req: GuardianConsentRequest = Fx.membership()) =
        GuardianConsentPolicy.isMembershipAllowed(
            Fx.CHILD, group.id, AgeState.MINOR, listOf(link), listOf(Fx.approved(req)), now, group,
        )

    // ---- circle approval bound to name and admins (findings X-354fa60270, X-da6b3e3a29) ----

    @Test
    fun `circle approval covers only the approved name and admins`() {
        assertTrue(allowedWith(circle()))
        // a later update that swaps the admin, adds an unseen co-admin or renames the circle needs a new approval
        assertFalse(allowedWith(circle(admins = setOf("attacker"), adminId = "attacker", members = setOf("attacker", Fx.CHILD))))
        assertFalse(allowedWith(circle(admins = setOf("admin-1", "attacker"), members = setOf("admin-1", "attacker", Fx.CHILD))))
        assertFalse(allowedWith(circle(name = "Something else")))
        // without a group the id-only check is unchanged (local enforcement paths)
        assertTrue(
            GuardianConsentPolicy.isMembershipAllowed(Fx.CHILD, "circle-1", AgeState.MINOR, listOf(link), listOf(Fx.approved(Fx.membership())), now),
        )
    }

    @Test
    fun `co-admins shown to the guardian are covered and signed`() {
        val req = GuardianConsentPolicy.newMembershipRequest(
            "m1", "11112222333344445555666677778888", setOf(Fx.GUARDIAN), Fx.CHILD, "circle-1", "Family circle",
            "admin-1", MembershipAction.JOIN, 1L, now - 1_000, coAdminIds = setOf("admin-1", "co-1"), inviterId = "admin-1",
        )
        assertEquals(setOf("co-1"), req.circleCoAdminIds)
        assertTrue(req.wellFormed)
        assertTrue(allowedWith(circle(admins = setOf("admin-1", "co-1"), members = setOf("admin-1", "co-1", Fx.CHILD)), req))
        // the co-admin list and the inviter are part of the signed digest
        assertNotEquals(ConsentCanonical.requestDigestHex(req), ConsentCanonical.requestDigestHex(req.copy(circleCoAdminIds = emptySet())))
        assertNotEquals(ConsentCanonical.requestDigestHex(req), ConsentCanonical.requestDigestHex(req.copy(inviterId = "co-1")))
        // a request signed before the fields existed keeps its digest
        val legacy = Fx.membership()
        assertFalse(String(ConsentCanonical.request(legacy), Charsets.UTF_8).contains("circleCoAdminIds"))
        assertFalse(String(ConsentCanonical.request(legacy), Charsets.UTF_8).contains("inviterId"))
    }

    @Test
    fun `membership request may not list the child as co-admin or inviter`() {
        val base = Fx.membership()
        assertFalse(base.copy(circleCoAdminIds = setOf(Fx.CHILD)).wellFormed)
        assertFalse(base.copy(inviterId = Fx.CHILD).wellFormed)
        assertFalse(Fx.request().copy(circleCoAdminIds = setOf("x")).wellFormed)
        assertFalse(Fx.guardianAdd().copy(inviterId = "x").wellFormed)
    }

    // ---- revocation and rejection only narrow: decided among all stored records (X-2d2df1e021, X-e8e377d172) ----

    @Test
    fun `revocation of an approval whose signer key is gone is still accepted`() {
        val g1 = Fx.GUARDIAN
        val g2 = Fx.GUARDIAN2
        val both = listOf(Fx.founderLink, Fx.secondLink)
        val req = Fx.request(guardians = setOf(g1, g2))
        val approvedByG2 = Fx.approved(req, Fx.decide(req, signer = g2))
        // the verified view dropped the approval (signer contact deleted); raw rows still have it
        val verified = listOf(Fx.addApproved)
        val raw = listOf(Fx.addApproved, approvedByG2)
        assertEquals(
            ConsentCheck.UNKNOWN_REQUEST,
            GuardianConsentPolicy.verifyRevocation(Fx.CHILD, g1, Fx.revocation(req, signer = g1), verified, both, Fx.keys.resolver),
        )
        assertEquals(
            ConsentCheck.OK,
            GuardianConsentPolicy.verifyRevocation(
                Fx.CHILD, g1, Fx.revocation(req, signer = g1), verified, both, Fx.keys.resolver, narrowingRecords = raw,
            ),
        )
    }

    @Test
    fun `co-guardian keeps standing to narrow when the signer of their guardian add is gone`() {
        val g2 = Fx.GUARDIAN2
        val both = listOf(Fx.founderLink, Fx.secondLink)
        val req = Fx.request(guardians = setOf(Fx.GUARDIAN, g2))
        val approved = Fx.approved(req, Fx.decide(req, signer = Fx.GUARDIAN))
        // verified records lost guardian2's GUARDIAN_ADD (its signer's key is missing)
        val verified = listOf(approved)
        val raw = listOf(Fx.addApproved, approved)
        assertEquals(
            ConsentCheck.NOT_A_GUARDIAN,
            GuardianConsentPolicy.verifyRevocation(Fx.CHILD, g2, Fx.revocation(req, signer = g2), verified, both, Fx.keys.resolver),
        )
        assertEquals(
            ConsentCheck.OK,
            GuardianConsentPolicy.verifyRevocation(
                Fx.CHILD, g2, Fx.revocation(req, signer = g2), verified, both, Fx.keys.resolver, narrowingRecords = raw,
            ),
        )
        // a REJECTED decision narrows too
        val pending = Fx.pending(req)
        val reject = Fx.decide(req, verdict = ConsentVerdict.REJECTED, signer = g2)
        assertEquals(
            ConsentCheck.OK,
            GuardianConsentPolicy.verifyDecision(
                Fx.CHILD, g2, reject, null, listOf(pending), both, now, Fx.keys.resolver, narrowingRecords = listOf(Fx.addApproved, pending),
            ),
        )
        // but an APPROVED decision still needs the verified standing
        val approve = Fx.decide(req, verdict = ConsentVerdict.APPROVED, signer = g2)
        assertEquals(
            ConsentCheck.NOT_A_GUARDIAN,
            GuardianConsentPolicy.verifyDecision(
                Fx.CHILD, g2, approve, Fx.grant(), listOf(pending), both, now, Fx.keys.resolver, narrowingRecords = listOf(Fx.addApproved, pending),
            ),
        )
    }

    // ---- circle admin removal (X-1fdd1a9b8a, X-6dcee58ecb) ----

    @Test
    fun `withoutMember strips admin power and handovers of the removed identity`() {
        val g = Group(
            "c", "Kruh", "a", "a", setOf("a", "b", "c"), 5,
            admins = setOf("a", "b"),
            pendingAdminHandover = AdminHandover("b", "c", 1L, 10L),
        )
        val out = CircleAdminPolicy.withoutMember(g, "b")
        assertEquals(setOf("a", "c"), out.members)
        assertEquals(setOf("a"), out.admins)
        assertEquals(null, out.pendingAdminHandover)
        assertEquals(6, out.version)
        val outAdmin = CircleAdminPolicy.withoutMember(g, "a")
        assertEquals("b", outAdmin.adminId)
        assertFalse(CircleAdminPolicy.hasAuthority(g.copy(members = setOf("a", "c")), "b"))
        assertTrue(CircleAdminPolicy.hasAuthority(g, "b"))
    }

    // ---- second audit: an owner who is no longer a member shares nothing through the circle (X-5d66f20b01) ----

    @Test
    fun `circle grant reaches nobody once its owner left or was removed`() {
        val g = Group("c", "Kruh", "a", "a", setOf("a", "b", "c"), 4, admins = setOf("a"))
        val grant = ShareGrant("g", "b", setOf("a", "c"), setOf(Field.SLEEP_DURATION), scope = TimeScope.continuousFrom(java.time.LocalDate.of(2026, 1, 1)), groupId = "c", createdAtMs = 0)
        assertEquals(setOf("a", "c"), MembershipPolicy.effectiveRecipients(grant, g))
        assertTrue(MembershipPolicy.effectiveRecipients(grant, CircleAdminPolicy.withoutMember(g, "b")).isEmpty())
    }

    @Test
    fun `removal by a current admin supersedes only a copy written by the removed identity`() {
        val stored = Group("c", "Kruh", "a", "a", setOf("a", "b", "c"), 50_000, admins = setOf("a", "b"))
        val removal = stored.copy(members = setOf("a", "c"), admins = setOf("a"), version = 6)
        assertTrue(CircleAdminPolicy.removalSupersedes(stored, "b", removal, "a"))
        assertFalse(CircleAdminPolicy.removalSupersedes(stored, null, removal, "a"))
        assertFalse(CircleAdminPolicy.removalSupersedes(stored, "a", removal, "a"))
        assertFalse(CircleAdminPolicy.removalSupersedes(stored, "b", stored.copy(name = "x", version = 6), "a"))
        assertFalse(CircleAdminPolicy.removalSupersedes(stored, "b", removal, "c"))
    }

    @Test
    fun `newer guardian add rejection overrides older approval in both verifiedGuardians and canVerifyGuardianLink`() {
        val links = listOf(Fx.founderLink, Fx.secondLink)
        val newerReq = Fx.addApproved.request.copy(requestId = "add-req-2", nonce = "n-add-2", permissionVersion = Fx.addApproved.request.permissionVersion + 1)
        val newerRejected = ConsentRecord(
            request = newerReq,
            status = ConsentStatus.REJECTED,
            decision = Fx.decide(newerReq, verdict = ConsentVerdict.REJECTED),
        )
        val records = listOf(Fx.addApproved, newerRejected)
        assertEquals(setOf(Fx.GUARDIAN), GuardianConsentPolicy.verifiedGuardians(Fx.CHILD, links, records))
        assertEquals(
            ConsentCheck.GUARDIAN_ADD_MISSING,
            GuardianConsentPolicy.canVerifyGuardianLink(Fx.secondLink, Fx.CHILD, links, records),
        )
    }
}
