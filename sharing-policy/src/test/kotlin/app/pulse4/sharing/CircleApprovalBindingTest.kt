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
