package app.pulse4.android.di

import app.pulse4.sharing.AdminHandover
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleDoubt
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipAction
import app.pulse4.sync.CircleWire
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sixth audit, findings 2, 28 and 30: the first copy of a circle a phone does not know passes one admission check,
 * whatever message brings it. Real Room devices with real Ed25519 identities and the production handlers.
 */
class CircleAdmissionFlowTest : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun everyoneKnows(vararg parties: Party) = parties.forEach { p -> p.knows(*parties.filter { it !== p }.toTypedArray()) }

    /** A circle founded the way the circles screen does it: its id is bound to [founder]. */
    private fun found(founder: Party, vararg members: Party): Group {
        val g = founder.share.newCircle("Fotbal", members.mapTo(HashSet()) { it.id })
        founder.share.saveAndBroadcastGroup(g)
        return g
    }

    /** A membership update with [charter], sent by somebody who writes its own messages. */
    private fun forged(from: Party, to: Party, g: Group, at: Long, withHistoryOf: Party? = null): Outcome {
        val payload = CircleWire.encode(g, CircleMerge.unchanged(g), charter = withHistoryOf?.share?.charters?.charter(g.id))
        return to.receiver.receive(
            from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
        )
    }

    private fun assertRefused(o: Outcome) = assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(o).reason)

    /** Deliveries only: nobody answers an invitation on the way (unlike [settle]). */
    private fun exchange(at: Long, vararg parties: Party) {
        repeat(4) { round -> for (a in parties) for (b in parties) if (a !== b) deliver(a, b, at + round) }
    }

    @Test
    fun `a new circle is taken from its founder without a question and from nobody else`() {
        val founder = adult("founder", 3); val mallory = adult("mallory", 4); val newcomer = adult("newcomer", 5)
        everyoneKnows(founder, mallory, newcomer)
        val circle = found(founder, mallory)
        settle(now, founder, mallory)
        assertTrue(CircleIds.isFounderBound(circle.id))
        assertEquals(circle.id, mallory.group(circle.id)?.id, "a member takes the founder's circle as it comes")
        assertTrue(mallory.share.circleInvitations().isEmpty())

        // Mallory, a member, knows the id and the history. Her own version of the circle is not stored on the
        // newcomer's phone, whatever she sends with it: the user is asked, and told that nothing proves her.
        val squat = Group(circle.id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, newcomer.id), 70)
        assertIs<Outcome.Applied>(forged(mallory, newcomer, squat, now + 1, withHistoryOf = mallory))
        assertNull(newcomer.group(circle.id))
        val asked = newcomer.share.circleInvitations().single()
        assertEquals(mallory.id, asked.inviterId)
        assertEquals(CircleDoubt.UNPROVEN, asked.doubt)
        assertFalse(asked.replaces)

        // The founder adds the newcomer: the phone takes the circle from the founder and the question is gone.
        founder.share.addMemberToGroup(circle.id, newcomer.id).getOrThrow()
        deliver(founder, newcomer, now + 2)
        assertEquals(setOf(founder.id), newcomer.group(circle.id)?.effectiveAdmins)
        assertTrue(newcomer.share.circleInvitations().isEmpty(), "a proven circle ends the invitation nothing proved")
        // Whatever Mallory sends afterwards is refused: the phone keeps a circle its history proves.
        assertRefused(forged(mallory, newcomer, squat.copy(version = 90), now + 3, withHistoryOf = mallory))
        assertEquals(setOf(founder.id), newcomer.group(circle.id)?.effectiveAdmins)
        assertTrue(newcomer.share.circleInvitations().isEmpty())
    }

    @Test
    fun `a circle from an older release waits for the user and the real admin is shown next to a squatter`() {
        val admin = adult("admin", 3); val mallory = adult("mallory", 4); val newcomer = adult("newcomer", 5)
        everyoneKnows(admin, mallory, newcomer)
        // Mallory knows the id of the old circle and gets in first.
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, newcomer.id), 70)
        assertIs<Outcome.Applied>(forged(mallory, newcomer, squat, now))
        assertNull(newcomer.group("c1"), "nothing is stored before the user decides")
        // The real admin's circle is not refused any more: it is a second invitation.
        admin.share.saveAndBroadcastGroup(Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, newcomer.id), 1L, admins = setOf(admin.id)))
        deliver(admin, newcomer, now + 1)
        val invitations = newcomer.share.circleInvitations()
        assertEquals(listOf(mallory.id, admin.id), invitations.map { it.inviterId })
        assertTrue(invitations.all { it.doubt == CircleDoubt.LEGACY && !it.replaces })
        // The admin learns that the member has not joined yet, as with a minor that waits for a guardian.
        deliver(newcomer, admin, now + 2)
        assertEquals(setOf(newcomer.id), admin.group("c1")!!.invited)

        // The user joins the admin's circle.
        val joined = newcomer.share.acceptCircleInvitation(invitations.single { it.inviterId == admin.id }.id, now + 3).getOrThrow()
        assertEquals(admin.id, joined.adminId)
        deliver(newcomer, admin, now + 4)
        assertTrue(admin.group("c1")!!.invited.isEmpty(), "the admin learns that the member joined")
        deliver(admin, newcomer, now + 5)
        assertEquals(admin.group("c1"), newcomer.group("c1"))
        // Mallory's invitation stays as an offer to switch, and says so; declining it ends it for good.
        val other = newcomer.share.circleInvitations().single()
        assertEquals(mallory.id, other.inviterId)
        assertTrue(other.replaces)
        assertTrue(newcomer.share.declineCircleInvitation(other.id, now + 6))
        assertRefused(forged(mallory, newcomer, squat.copy(version = 71), now + 7))
        assertTrue(newcomer.share.circleInvitations().isEmpty())
        assertEquals(admin.id, newcomer.group("c1")!!.adminId)
    }

    @Test
    fun `a user who joined the wrong version of an old circle can still switch to the real one`() {
        val admin = adult("admin", 3); val mallory = adult("mallory", 4); val newcomer = adult("newcomer", 5)
        everyoneKnows(admin, mallory, newcomer)
        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, newcomer.id), 70)
        assertIs<Outcome.Applied>(forged(mallory, newcomer, squat, now))
        newcomer.joinInvited(now + 1)
        assertEquals(mallory.id, newcomer.group("c1")!!.adminId)

        // The real admin used to be refused for good at this point, and nobody learned about it.
        admin.share.saveAndBroadcastGroup(Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, newcomer.id), 1L, admins = setOf(admin.id)))
        deliver(admin, newcomer, now + 2)
        assertEquals(mallory.id, newcomer.group("c1")!!.adminId, "the stored circle is not replaced without the user")
        val offer = newcomer.share.circleInvitations().single()
        assertEquals(admin.id, offer.inviterId)
        assertTrue(offer.replaces)
        newcomer.share.acceptCircleInvitation(offer.id, now + 3).getOrThrow()
        assertEquals(admin.id, newcomer.group("c1")!!.adminId)
        // The version the user left learns it: a DECLINED answer is queued for Mallory.
        assertTrue(newcomer.db.outbox().all().any { it.recipient == mallory.id && it.kind == Kinds.MEMBERSHIP_RESPONSE })
    }

    @Test
    fun `handover messages never bring a circle the phone does not know`() {
        // Sixth audit (30): both handover messages used to create the circle with the sender as its admin.
        val mallory = adult("mallory", 4); val victim = adult("victim", 5)
        everyoneKnows(mallory, victim)
        for (id in listOf("c1", CircleIds.derive(mallory.id, "000102030405060708090a0b0c0d0e0f"))) {
            val offer = Group(
                id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, victim.id), 3L, admins = setOf(mallory.id),
                pendingAdminHandover = AdminHandover(victim.id, mallory.id, now, now + day),
            )
            assertRefused(send(mallory, victim, Kinds.ADMIN_HANDOVER_REQUEST, offer, now))
            val done = Group(id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, victim.id), 4L, admins = setOf(mallory.id))
            assertRefused(send(mallory, victim, Kinds.ADMIN_HANDOVER_ACCEPT, done, now + 1))
            assertNull(victim.group(id))
        }
        assertTrue(victim.share.circleInvitations().isEmpty())
        assertTrue(victim.db.pendingRequests().allNow().isEmpty(), "no handover request is shown either")
    }

    @Test
    fun `handover messages bring no circle to a minor's phone either`() {
        // Eighth audit (8, 9): on a minor's phone both handover messages used to park the sender's own version of a
        // circle the phone did not know, for the guardian to approve; the request left a handover offer as well.
        val admin = adult("admin", 3); val mallory = adult("mallory", 4)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, mallory, child)
        val handoverOffers = { child.db.pendingRequests().allNow().filter { it.kind == "ADMIN_HANDOVER_REQUEST" } }
        for (id in listOf("c1", CircleIds.derive(mallory.id, "000102030405060708090a0b0c0d0e0f"))) {
            val offer = Group(
                id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, child.id), 3L, admins = setOf(mallory.id),
                pendingAdminHandover = AdminHandover(child.id, mallory.id, now, now + day),
            )
            assertRefused(send(mallory, child, Kinds.ADMIN_HANDOVER_REQUEST, offer, now))
            val done = Group(id, "Fotbal", mallory.id, mallory.id, setOf(mallory.id, child.id), 4L, admins = setOf(mallory.id))
            assertRefused(send(mallory, child, Kinds.ADMIN_HANDOVER_ACCEPT, done, now + 1))
            assertNull(child.group(id))
        }
        assertTrue(child.share.circleInvites().isEmpty(), "nothing waits for the guardian")
        assertTrue(handoverOffers().isEmpty(), "no handover offer is shown")

        // The same while the real admin's invitation waits for the guardian: the handover messages of a member that
        // calls itself admin change nothing on it.
        val real = Group("c2", "Fotbal", admin.id, admin.id, setOf(admin.id, mallory.id, child.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, child, real, now + 2))
        val squat = real.copy(
            adminId = mallory.id, admins = setOf(mallory.id), version = 2L,
            pendingAdminHandover = AdminHandover(child.id, mallory.id, now, now + day),
        )
        assertRefused(send(mallory, child, Kinds.ADMIN_HANDOVER_REQUEST, squat, now + 3))
        assertRefused(send(mallory, child, Kinds.ADMIN_HANDOVER_ACCEPT, squat.copy(pendingAdminHandover = null), now + 4))
        val parked = child.share.circleInvites().single()
        assertEquals(admin.id, parked.fromId)
        assertEquals(real, parked.group)
        assertTrue(handoverOffers().isEmpty())
        assertNull(child.group("c2"))
    }

    @Test
    fun `an invitation parked on a minor's phone is not replaced by another self-declared admin`() {
        // Sixth audit (28): the parked copy was keyed by the circle id alone; any contact that called itself admin
        // in a copy with a higher version took its place, and the guardian then approved the wrong circle.
        val admin = adult("admin", 3); val mallory = adult("mallory", 4)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(admin, mallory, child)
        val real = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, child.id), 1L, admins = setOf(admin.id))
        assertIs<Outcome.Applied>(membership(admin, child, real, now))
        assertEquals(admin.id, child.share.circleInvites().single().fromId)

        val squat = Group("c1", "Fotbal", mallory.id, mallory.id, setOf(mallory.id, child.id), 70L, admins = setOf(mallory.id))
        assertRefused(membership(mallory, child, squat, now + 1))
        assertRefused(send(mallory, child, Kinds.ADMIN_HANDOVER_ACCEPT, squat, now + 2))
        val parked = child.share.circleInvites().single()
        assertEquals(admin.id, parked.fromId)
        assertEquals(real, parked.group)
        // The same after the guardian approved the admin's circle.
        child.share.requestCircleMembership(parked.group, MembershipAction.JOIN, now + 3, inviterId = admin.id).getOrThrow()
        approveAll(child, guardian, now + 4)
        assertEquals(admin.id, child.group("c1")!!.adminId)
        assertRefused(membership(mallory, child, squat.copy(version = 99), now + 10))
        assertEquals(admin.id, child.group("c1")!!.adminId)
        assertTrue(child.share.circleInvites().isEmpty())
    }

    @Test
    fun `the history still verifies after the founder made a co-admin and left`() {
        val founder = adult("founder", 3); val bob = adult("bob", 4); val carol = adult("carol", 5); val newcomer = adult("newcomer", 6)
        everyoneKnows(founder, bob, carol); newcomer.knows(bob); bob.knows(newcomer)
        val circle = found(founder, bob, carol)
        settle(now, founder, bob, carol)
        founder.share.promoteCircleAdmin(circle.id, bob.id).getOrThrow()
        settle(now + 1, founder, bob, carol)
        founder.share.leaveCircle(circle.id).getOrThrow()
        settle(now + 2, founder, bob, carol)
        assertEquals(setOf(bob.id), bob.group(circle.id)!!.effectiveAdmins)

        // The newcomer never met the founder; bob's signed history is enough.
        bob.share.addMemberToGroup(circle.id, newcomer.id).getOrThrow()
        deliver(bob, newcomer, now + 3)
        assertEquals(setOf(bob.id), newcomer.group(circle.id)?.effectiveAdmins)
        assertTrue(newcomer.share.circleInvitations().isEmpty())
        // The founder, who left, is proven a former admin only: a copy of its own is no longer taken as it is.
        assertTrue(bob.share.charters.verified(bob.group(circle.id)!!))
        assertFalse(founder.id in bob.share.charters.view(bob.group(circle.id)!!).admins)
    }

    @Test
    fun `the history still verifies after the last admin handed the circle over while erasing its data`() {
        val founder = adult("founder", 3); val bob = adult("bob", 4); val newcomer = adult("newcomer", 6)
        everyoneKnows(founder, bob); newcomer.knows(bob); bob.knows(newcomer)
        val circle = found(founder, bob)
        settle(now, founder, bob)
        // review B-13: the only admin erases everything; the circle goes to the member it heard from last
        founder.share.leaveCircle(circle.id, handOver = true).getOrThrow()
        settle(now + 1, founder, bob)
        assertEquals(setOf(bob.id), bob.group(circle.id)!!.effectiveAdmins)

        bob.share.addMemberToGroup(circle.id, newcomer.id).getOrThrow()
        deliver(bob, newcomer, now + 2)
        assertEquals(setOf(bob.id), newcomer.group(circle.id)?.effectiveAdmins, "the successor is proven by the founder's last record")
        assertTrue(newcomer.share.circleInvitations().isEmpty())
    }

    @Test
    fun `after a takeover a newcomer is asked and told why`() {
        val founder = adult("founder", 3); val bob = adult("bob", 4); val carol = adult("carol", 5); val newcomer = adult("newcomer", 6)
        everyoneKnows(founder, bob, carol); newcomer.knows(bob, founder); bob.knows(newcomer); founder.knows(newcomer)
        val circle = found(founder, bob, carol)
        settle(now, founder, bob, carol)
        // review B-13: the founder's phone is gone; bob claims the circle and takes it over after the wait
        val later = now + 31 * day
        bob.share.succession.claim(circle.id, bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        assertEquals(setOf(bob.id), carol.group(circle.id)!!.effectiveAdmins, "precondition: carol saw the takeover happen")

        // A phone that was not there cannot judge the takeover: the user decides, and is told what bob says.
        bob.share.addMemberToGroup(circle.id, newcomer.id).getOrThrow()
        deliver(bob, newcomer, due + 1)
        assertNull(newcomer.group(circle.id))
        val asked = newcomer.share.circleInvitations().single()
        assertEquals(bob.id, asked.inviterId)
        assertEquals(CircleDoubt.TAKEOVER, asked.doubt)
        newcomer.share.acceptCircleInvitation(asked.id, due + 2).getOrThrow()
        settle(due + 3, bob, carol, newcomer)
        assertEquals(setOf(bob.id), newcomer.group(circle.id)!!.effectiveAdmins)
        assertTrue(newcomer.id in bob.group(circle.id)!!.activeMembers)
        // bob keeps running the circle for the newcomer
        bob.share.removeMemberFromGroup(bob.group(circle.id)!!, carol.id).getOrThrow()
        settle(due + 4, bob, carol, newcomer)
        assertFalse(carol.id in newcomer.group(circle.id)!!.members)

        // The founder, whose history needs no takeover, is still taken as it comes by a phone that knows nothing.
        val stranger = adult("stranger", 7)
        stranger.knows(founder); founder.knows(stranger)
        founder.share.addMemberToGroup(circle.id, stranger.id).getOrThrow()
        deliver(founder, stranger, due + 5)
        assertEquals(setOf(founder.id), stranger.group(circle.id)?.effectiveAdmins)
    }

    @Test
    fun `an admin on an older release is not locked out of a new circle and the founder's history heals it`() {
        val founder = adult("founder", 3); val old = adult("old", 4); val newcomer = adult("newcomer", 6)
        everyoneKnows(founder, old, newcomer)
        val circle = found(founder, old)
        settle(now, founder, old)
        founder.share.promoteCircleAdmin(circle.id, old.id).getOrThrow()
        settle(now + 1, founder, old)
        // The co-admin runs a release that sends the plain circle, without any history.
        val added = old.group(circle.id)!!.let { it.copy(members = it.members + newcomer.id, version = it.version + 1) }
        assertIs<Outcome.Applied>(membership(old, newcomer, added, now + 2))
        assertNull(newcomer.group(circle.id))
        val asked = newcomer.share.circleInvitations().single()
        assertEquals(CircleDoubt.UNPROVEN, asked.doubt)
        newcomer.share.acceptCircleInvitation(asked.id, now + 3).getOrThrow()
        assertFalse(newcomer.share.charters.verified(newcomer.group(circle.id)!!))

        // The founder's phone takes the co-admin's change and sends its own copy on, history included.
        assertIs<Outcome.Applied>(membership(old, founder, added, now + 4))
        founder.share.promoteCircleAdmin(circle.id, newcomer.id).getOrThrow()
        deliver(founder, newcomer, now + 5)
        assertTrue(newcomer.share.charters.verified(newcomer.group(circle.id)!!), "the circle is proven from now on")
    }

    @Test
    fun `an admin signs the role of a co-admin that an older release promoted`() {
        val founder = adult("founder", 3); val old = adult("old", 4); val carol = adult("carol", 5)
        everyoneKnows(founder, old, carol)
        val circle = found(founder, old, carol)
        settle(now, founder, old, carol)
        founder.share.promoteCircleAdmin(circle.id, old.id).getOrThrow()
        settle(now + 1, founder, old, carol)
        // The co-admin on an older release promotes carol: nothing is signed.
        val promoted = founder.group(circle.id)!!.let { it.copy(admins = it.effectiveAdmins + carol.id, version = it.version + 1) }
        assertIs<Outcome.Applied>(membership(old, founder, promoted, now + 2))
        assertFalse(carol.id in founder.share.charters.view(founder.group(circle.id)!!).admins)

        // The founder's next share run signs it and sends the circle to everybody.
        val queued = founder.db.outbox().all().size
        founder.share.planAndEnqueue(now + 3)
        assertTrue(carol.id in founder.share.charters.view(founder.group(circle.id)!!).admins)
        assertTrue(founder.db.outbox().all().size > queued, "the signed history is sent on")
        // The run after that has nothing to sign.
        val after = founder.db.outbox().all().size
        founder.share.planAndEnqueue(now + 4)
        assertEquals(after, founder.db.outbox().all().size)
        assertNotNull(founder.share.charters.charter(circle.id))
    }

    @Test
    fun `a former admin cannot rewrite the history a member keeps`() {
        val founder = adult("founder", 3); val former = adult("former", 4); val member = adult("member", 5)
        val friend = Party("friend", 9)
        everyoneKnows(founder, former, member)
        val circle = found(founder, former, member)
        settle(now, founder, former, member)
        founder.share.promoteCircleAdmin(circle.id, former.id).getOrThrow()
        settle(now + 1, founder, former, member)
        founder.share.demoteCircleAdmin(circle.id, former.id).getOrThrow()
        settle(now + 2, founder, former, member)
        assertEquals(setOf(founder.id), member.share.charters.view(member.group(circle.id)!!).admins, "precondition")

        // With the role it once had the former admin signs that the founder lost the role and a friend got it.
        fun signed(r: CharterRecord) =
            r.copy(sig = Base64.getEncoder().encodeToString(E2eeCrypto.signDetached(former.priv, r.canonical(circle.id))))
        val kept = former.share.charters.charter(circle.id)!!
        val forged = CircleCharter(
            kept.keys + (former.id to former.pubB64),
            kept.records + signed(CharterRecord(CircleCharters.ROLE, founder.id, 2, former.id, 1, atMs = now)) +
                signed(CharterRecord(CircleCharters.ROLE, friend.id, 1, former.id, 1, atMs = now)),
        )
        // No signature can tell such records from ones made in time: a phone that knows nothing believes them.
        assertEquals(setOf(friend.id), CircleCharters.evaluate(circle.id, forged, member.share.charters.crypto).admins, "precondition")
        // It sends them with the one change every member takes from a plain member: its own leaving.
        val mine = former.group(circle.id)!!
        val left = CircleAdminPolicy.leaveCircle(mine, former.id)!!
        val payload = CircleWire.encode(left, CircleMerge.between(mine, left), charter = forged)
        val wire = Wire.encode(MessageBuilder(former.id).build(member.id, Kinds.MEMBERSHIP_UPDATE, "group", circle.id, left.version, payload, now + 3))
        assertIs<Outcome.Applied>(member.receiver.receive(former.id, wire, now + 3))
        assertFalse(former.id in member.group(circle.id)!!.members, "the leaving itself is taken")

        // The member's phone keeps the history of the admin of its own copy.
        assertEquals(setOf(founder.id), member.share.charters.view(member.group(circle.id)!!).admins)
        assertTrue(member.share.charters.verified(member.group(circle.id)!!))
    }

    @Test
    fun `switching to another version of a circle does not make an admin of both drop the member`() {
        val admin = adult("admin", 3); val second = adult("second", 4); val newcomer = adult("newcomer", 5)
        everyoneKnows(admin, second, newcomer)
        // The co-admin's phone sent an old state of the circle first; the newcomer joined that.
        val stale = Group("c1", "Fotbal", second.id, second.id, setOf(second.id, newcomer.id), 3L, admins = setOf(second.id))
        assertIs<Outcome.Applied>(forged(second, newcomer, stale, now))
        assertEquals(1, newcomer.joinInvited(now + 1))
        deliver(newcomer, second, now + 1)
        // The circle as both admins keep it.
        val real = Group("c1", "Fotbal", admin.id, admin.id, setOf(admin.id, second.id, newcomer.id), 9L, admins = setOf(admin.id, second.id))
        admin.share.saveGroup(real)
        second.share.saveGroup(real)
        second.db.outbox().all().forEach { second.db.outbox().update(it.copy(state = "ACKED")) }
        admin.share.saveAndBroadcastGroup(real.copy(name = "Fotbal A", version = 10L))
        deliver(admin, second, now + 2)
        deliver(admin, newcomer, now + 2)
        val offer = newcomer.share.circleInvitations().single()
        assertEquals(admin.id, offer.inviterId)
        assertTrue(offer.replaces)
        // "Has not joined yet" goes to the inviting admin only: the co-admin already has this member.
        assertTrue(newcomer.db.outbox().all().none { it.recipient == second.id && it.kind == Kinds.MEMBERSHIP_RESPONSE && it.state == "QUEUED" })

        newcomer.share.acceptCircleInvitation(offer.id, now + 3).getOrThrow()
        exchange(now + 4, admin, second, newcomer)
        // "Declined" for the version the newcomer left used to reach the co-admin, who then dropped the member
        // from the circle it had just joined.
        assertTrue(newcomer.id in admin.group("c1")!!.activeMembers)
        assertTrue(newcomer.id in second.group("c1")!!.activeMembers)
        assertEquals(admin.group("c1"), newcomer.group("c1"))
    }

    @Test
    fun `a minor that was removed from an old circle can be invited again by an admin its copy does not know`() {
        val oldAdmin = adult("old-admin", 3); val newAdmin = adult("new-admin", 4)
        val child = Party("child", 1); val guardian = Party("guardian", 2)
        link(child, guardian); everyoneKnows(oldAdmin, newAdmin, child)
        val v1 = joinApproved(child, guardian, oldAdmin, setOf(newAdmin.id))
        // The old admin removes the child and later hands the circle over; the child's phone does not follow it.
        assertIs<Outcome.Applied>(membership(oldAdmin, child, v1.copy(members = v1.members - child.id, version = 2L), now + 10))
        assertFalse(child.id in child.group("c1")!!.members)

        val reAdded = Group("c1", "Fotbal", oldAdmin.id, newAdmin.id, setOf(newAdmin.id, child.id), 6L, admins = setOf(newAdmin.id))
        // This used to be refused for good: the sender has no say in the copy the child's phone keeps.
        assertIs<Outcome.Applied>(membership(newAdmin, child, reAdded, now + 11))
        val invite = child.share.circleInvites().single()
        assertEquals(newAdmin.id, invite.fromId, "the guardian is asked about the admin that invites now")
        assertFalse(child.id in child.group("c1")!!.members, "nothing is joined before the guardian approves")
    }
}
