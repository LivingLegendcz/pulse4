package app.pulse4.sharing

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * A minor's circle approval names the circle and its admins. A later change of the circle is split: what narrows
 * applies at once, what widens waits for the guardian, and every check (receive path, screen state, sending) asks the
 * same question.
 */
class CircleApprovalBindingTest {
    private val now = Fx.NOW
    private val link = Fx.link()

    /** The circle as the guardian approved it: "Family circle", admin-1 is the only admin. */
    private val base = Group(
        id = "circle-1", name = "Family circle", ownerId = "admin-1", adminId = "admin-1",
        members = setOf("admin-1", "admin-2", Fx.CHILD, "member-m"), version = 5, admins = setOf("admin-1"),
    )
    private val request = Fx.membership()
    private val approval = Fx.approved(request)

    private fun allowed(group: Group?, legacy: LegacyCircleApproval? = null) =
        GuardianConsentPolicy.isMembershipAllowed(
            Fx.CHILD, "circle-1", AgeState.MINOR, listOf(link), listOf(approval), now, group, legacy,
        )

    @Test
    fun `after an admin handover the copy the child keeps drops the departed admin and a member removed later`() {
        val offered = CircleAdminPolicy.initiateHandover(base, "admin-1", "admin-2", now)!!
        assertTrue(allowed(offered), "the offer itself changes no admin and is stored as it is")
        val accepted = CircleAdminPolicy.acceptHandover(offered, "admin-2", now + 1)!!
        assertFalse(allowed(accepted), "the new admin needs the guardian's approval")
        val afterAccept = CircleConsentPolicy.narrowed(offered, accepted)
        assertFalse("admin-1" in afterAccept.members, "the departed admin is dropped at once")
        assertTrue(afterAccept.effectiveAdmins.isEmpty(), "and has no power left")
        assertNull(afterAccept.pendingAdminHandover)
        assertEquals(offered.version, afterAccept.version)
        assertTrue(allowed(afterAccept), "the kept copy holds nobody the guardian did not see")

        val removal = CircleAdminPolicy.withoutMember(accepted, "member-m")
        val afterRemoval = CircleConsentPolicy.narrowed(afterAccept, removal)
        val grant = Fx.grant(id = "gc", recipients = setOf("admin-1", "admin-2", "member-m")).copy(groupId = "circle-1")
        assertEquals(setOf("admin-2"), MembershipPolicy.effectiveRecipients(grant, afterRemoval))
    }

    @Test
    fun `a promoted co-admin makes the circle need approval for every check, not only on receipt`() {
        val promoted = CircleAdminPolicy.promoteAdmin(base, "admin-1", "admin-2")!!
        assertTrue(allowed(null), "an approval for the circle exists")
        assertFalse(allowed(promoted), "but it does not cover the new admin")
        val kept = CircleConsentPolicy.narrowed(base, promoted)
        assertEquals(base, kept, "a pure widening changes nothing in the kept copy")
        // demoting that co-admin again brings the circle back inside the approval
        assertTrue(allowed(CircleAdminPolicy.demoteAdmin(promoted, "admin-1", "admin-2")!!))
    }

    @Test
    fun `the narrowing part of a mixed change applies and the widening part waits`() {
        val mixed = base.copy(
            name = "Other name", members = base.members - "member-m" + "new-member",
            admins = setOf("admin-1", "admin-2"), version = 6,
        )
        val kept = CircleConsentPolicy.narrowed(base, mixed)
        assertEquals(setOf("admin-1", "admin-2", Fx.CHILD), kept.members, "removed member gone, new member waits")
        assertEquals("Family circle", kept.name)
        assertEquals(setOf("admin-1"), kept.effectiveAdmins)
        assertEquals(5L, kept.version)
        val dissolved = CircleConsentPolicy.narrowed(base, CircleAdminPolicy.dissolveCircle(base, "admin-1")!!)
        assertTrue(dissolved.dissolved)
    }

    @Test
    fun `members the newer copy marks as invited are marked in the kept copy`() {
        val head = base.copy(admins = setOf("admin-1", "admin-2"), invited = setOf("member-m"), version = 6)
        assertEquals(setOf("member-m"), CircleConsentPolicy.narrowed(base, head).invited)
    }

    // ------------------------------------------------------------------ eighth audit, findings 1, 2 and 33

    @Test
    fun `an invitation that waits keeps every change except an admin role for the invited child`() {
        val invited = base.copy(admins = setOf("admin-1", "admin-2"), invited = setOf(Fx.CHILD))
        assertEquals(invited, CircleConsentPolicy.asInvitation(invited, Fx.CHILD), "a copy that gives the child no role is kept as it is")

        // One update removes a member and promotes the child, who has not joined yet.
        val promoted = CircleAdminPolicy.withoutMember(invited, "member-m").let { it.copy(admins = it.admins + Fx.CHILD, invited = emptySet()) }
        val kept = CircleConsentPolicy.asInvitation(promoted, Fx.CHILD)!!
        assertEquals(setOf("admin-1", "admin-2"), kept.effectiveAdmins, "the role is not taken")
        assertEquals(promoted.members, kept.members, "the removal is")
        assertFalse("member-m" in kept.members)
        assertEquals(promoted.version, kept.version)
        assertEquals(promoted.removals, kept.removals)
        assertEquals(promoted.copy(admins = setOf("admin-1", "admin-2")), kept, "nothing else differs")

        // The legacy admin id never points at the invited child either.
        val legacy = invited.copy(adminId = Fx.CHILD, admins = setOf("admin-2", Fx.CHILD))
        val keptLegacy = CircleConsentPolicy.asInvitation(legacy, Fx.CHILD)!!
        assertEquals("admin-2", keptLegacy.adminId)
        assertEquals(setOf("admin-2"), keptLegacy.effectiveAdmins)
    }

    @Test
    fun `an invitation is over when nobody but the invited child would administer the circle`() {
        // The only admin handed the circle to the child that has not joined, and left.
        val handedOver = CircleAdminPolicy.leaveWithSuccessor(base, "admin-1", Fx.CHILD)!!
        assertEquals(setOf(Fx.CHILD), handedOver.effectiveAdmins)
        assertNull(CircleConsentPolicy.asInvitation(handedOver, Fx.CHILD))
        // The same written down the legacy way (only adminId).
        assertNull(CircleConsentPolicy.asInvitation(base.copy(adminId = Fx.CHILD, admins = emptySet()), Fx.CHILD))
        // An admin that is listed but no longer a member invites nobody.
        val gone = base.copy(members = base.members - "admin-1")
        assertNull(CircleConsentPolicy.asInvitation(gone, Fx.CHILD))
        assertNull(CircleConsentPolicy.asInvitation(gone.copy(admins = setOf("admin-1", Fx.CHILD)), Fx.CHILD))
        // A circle that is gone or no longer lists the child is no invitation.
        assertNull(CircleConsentPolicy.asInvitation(CircleAdminPolicy.dissolveCircle(base, "admin-1")!!, Fx.CHILD))
        assertNull(CircleConsentPolicy.asInvitation(CircleAdminPolicy.withoutMember(base, Fx.CHILD), Fx.CHILD))
    }

    @Test
    fun `the answer to a first request stores the asked copy without whoever was removed meanwhile`() {
        // Asked at version 5; meanwhile member-m was removed and admin-2 promoted (the guardian has not seen that).
        val head = CircleAdminPolicy.promoteAdmin(CircleAdminPolicy.withoutMember(base, "member-m"), "admin-1", "admin-2")!!
        val joined = CircleConsentPolicy.approvedPart(base, null, head)
        assertEquals(CircleConsentPolicy.narrowed(base, head), joined, "without a stored copy: the asked copy, narrowed")
        assertEquals(setOf("admin-1", "admin-2", Fx.CHILD), joined.members)
        assertEquals(setOf("admin-1"), joined.effectiveAdmins, "the new admin waits")
        assertEquals(1, joined.removals["member-m"], "and the removal is remembered")
    }

    @Test
    fun `the answer to an older request keeps who joined meanwhile and brings nobody back`() {
        // The request was made from this copy: admin-2 had just been promoted.
        val asked = CircleAdminPolicy.promoteAdmin(base, "admin-1", "admin-2")!!
        // Then admin-2 lost the role again, member-m was removed and new-member added: all inside the old approval,
        // so the device stores it. Last, another member was promoted, which waits.
        val demoted = CircleAdminPolicy.demoteAdmin(asked, "admin-1", "admin-2")!!
        val stored = CircleAdminPolicy.addMember(CircleAdminPolicy.withoutMember(demoted, "member-m"), "admin-1", "new-member")!!
        val head = CircleAdminPolicy.promoteAdmin(stored, "admin-1", "new-member")!!

        val before = CircleConsentPolicy.narrowed(asked, head)
        assertFalse("new-member" in before.members, "the asked copy alone does not know who joined later")

        val kept = CircleConsentPolicy.approvedPart(asked, stored, head)
        assertEquals(setOf("admin-1", "admin-2", Fx.CHILD, "new-member"), kept.members)
        assertFalse("member-m" in kept.members, "the removed member does not come back")
        assertEquals(setOf("admin-1"), kept.effectiveAdmins, "admin-2 lost the role meanwhile, new-member is not approved")
        assertEquals("Family circle", kept.name)
        assertEquals(stored.version, kept.version, "the version does not go back")
        assertEquals(1, kept.removals["member-m"])
        assertEquals(1, kept.demotions["admin-2"])
        // The request named admin-1 and admin-2: the kept copy is inside that approval.
        val newRequest = request.copy(circleCoAdminIds = setOf("admin-2"))
        assertTrue(GuardianConsentPolicy.matchesApprovedCircle(newRequest, kept))
        assertFalse(GuardianConsentPolicy.matchesApprovedCircle(newRequest, head))
    }

    @Test
    fun `an admin the device keeps under the approval before is not an admin under the new one unless it was asked for`() {
        // Old approval: admin-1 and admin-2. The request was made when admin-2 had lost the role and member-m got it.
        val two = base.copy(admins = setOf("admin-1", "admin-2"))
        val asked = CircleAdminPolicy.promoteAdmin(CircleAdminPolicy.demoteAdmin(two, "admin-1", "admin-2")!!, "admin-1", "member-m")!!
        // Then member-m was demoted and admin-2 promoted again (inside the old approval: stored), and another name set.
        val stored = CircleAdminPolicy.promoteAdmin(CircleAdminPolicy.demoteAdmin(asked, "admin-1", "member-m")!!, "admin-1", "admin-2")!!
        val head = stored.copy(name = "Other name", version = stored.version + 1)

        val kept = CircleConsentPolicy.approvedPart(asked, stored, head)
        assertEquals(setOf("admin-1"), kept.effectiveAdmins, "only who the new approval names and who still has the role")
        assertEquals(stored.members, kept.members)
        assertEquals("Family circle", kept.name)
    }

    @Test
    fun `a stored copy of another circle or a dissolved one adds nothing to the approved copy`() {
        val head = CircleAdminPolicy.promoteAdmin(base, "admin-1", "admin-2")!!
        val other = base.copy(id = "circle-2", members = base.members + "stranger")
        assertEquals(CircleConsentPolicy.narrowed(base, head), CircleConsentPolicy.approvedPart(base, other, head))
        val dissolved = CircleAdminPolicy.dissolveCircle(base.copy(members = base.members + "stranger"), "admin-1")!!
        assertEquals(CircleConsentPolicy.narrowed(base, head), CircleConsentPolicy.approvedPart(base, dissolved, head))
        // A dissolved newest copy leaves nothing.
        assertTrue(CircleConsentPolicy.approvedPart(base, base, CircleAdminPolicy.dissolveCircle(head, "admin-1")!!).dissolved)
    }

    @Test
    fun `an approval signed before admins were bound keeps covering the circle as it was held at the upgrade`() {
        // 0.2.15 and older signed the circle id, its name and one admin only
        assertTrue(request.circleCoAdminIds.isEmpty())
        val withCoAdmin = base.copy(admins = setOf("admin-1", "admin-2"), version = 9)
        val handedOver = base.copy(adminId = "admin-2", admins = setOf("admin-2"), members = base.members - "admin-1", version = 9)
        assertFalse(allowed(withCoAdmin))
        assertFalse(allowed(handedOver))

        fun bound(g: Group) = LegacyCircleApproval(g.id, request.requestId, g.name, g.effectiveAdmins)
        assertTrue(allowed(withCoAdmin, bound(withCoAdmin)))
        assertTrue(allowed(handedOver, bound(handedOver)))
        // an update that only removes a member still fits
        assertTrue(allowed(CircleAdminPolicy.withoutMember(withCoAdmin, "member-m"), bound(withCoAdmin)))
        // an admin that came after the upgrade needs a real approval
        val later = CircleAdminPolicy.promoteAdmin(withCoAdmin, "admin-1", "member-m")!!
        assertFalse(allowed(later, bound(withCoAdmin)))
        // the widening belongs to that one approval and that one circle only
        assertFalse(allowed(withCoAdmin, bound(withCoAdmin).copy(requestId = "another-request")))
        assertFalse(allowed(withCoAdmin, bound(withCoAdmin).copy(circleId = "another-circle")))
    }

    @Test
    fun `a copy without any admin passes only as the kept copy, never as an approved invitation`() {
        val noAdmin = base.copy(adminId = "", admins = emptySet())
        assertTrue(GuardianConsentPolicy.coversCircle(request, noAdmin))
        assertFalse(GuardianConsentPolicy.matchesApprovedCircle(request, noAdmin))
        assertTrue(GuardianConsentPolicy.matchesApprovedCircle(request, base))
        assertFalse(GuardianConsentPolicy.coversCircle(request, base.copy(name = "Renamed")))
    }

    @Test
    fun `the member list of a request is information for the guardian and does not change what is signed`() {
        val plain = Fx.membership()
        val listed = plain.copy(circleMemberIds = setOf("admin-1", Fx.CHILD, "member-m"))
        assertTrue(listed.wellFormed)
        assertEquals(ConsentCanonical.requestDigestHex(plain), ConsentCanonical.requestDigestHex(listed))
        val tooMany = plain.copy(circleMemberIds = (0..GuardianConsentRequest.MAX_LISTED_MEMBERS).map { "m$it" }.toSet())
        assertFalse(tooMany.wellFormed)
    }
}
