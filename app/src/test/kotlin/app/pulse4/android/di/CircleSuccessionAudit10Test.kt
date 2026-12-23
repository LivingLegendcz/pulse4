package app.pulse4.android.di

import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth audit, findings 6 and 7: an admin that is there keeps its circle, whichever claim its phone was shown.
 * Real Room devices; "a changed app" sends hand-made messages.
 */
class CircleSuccessionAudit10Test : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun circleOf(admin: Party, vararg others: Party) {
        val all = listOf(admin, *others)
        all.forEach { p -> p.knows(*all.filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", admin.id, admin.id, all.mapTo(LinkedHashSet()) { it.id }, 1L, admins = setOf(admin.id))
        admin.share.saveAndBroadcastGroup(g)
        settle(now, *all.toTypedArray())
    }

    private fun raw(from: Party, to: Party, g: Group, payload: String, at: Long): Outcome = to.receiver.receive(
        from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
    )

    private fun change(from: Party, to: Party, base: Group, updated: Group, at: Long) =
        raw(from, to, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

    private fun claimOf(base: Group, who: Party, at: Long) =
        base.copy(adminClaim = AdminClaim(who.id, at, at + CircleSuccession.WAIT_MS), version = base.version + 1)

    /** The takeover [who]'s changed app sends on [claimed], whatever its own phone would do. */
    private fun forcedTakeover(who: Party, to: Party, claimed: Group, at: Long): Outcome {
        val taken = assertNotNull(CircleSuccession.takeOver(claimed, who.id, at))
        return raw(who, to, taken, CircleWire.encode(taken, CircleMerge.between(claimed, taken), takeover = claimed.adminClaim), at)
    }

    @Test
    fun `finding 6 - the admin keeps the role against the claim she was sent, and the claim the members got is over too`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        val base = carol.group("c1")!!
        // bob's changed app: one claim for the members, another one, a second older, for alice
        val forMembers = claimOf(base, bob, later)
        val forAlice = claimOf(base, bob, later - 1000)
        assertIs<Outcome.Applied>(change(bob, carol, base, forMembers, later))
        assertIs<Outcome.Applied>(change(bob, alice, base, forAlice, later))
        assertEquals(forMembers.adminClaim, carol.group("c1")!!.adminClaim, "precondition: carol holds the members' claim")
        assertEquals(forAlice.adminClaim, alice.group("c1")!!.adminClaim?.copy(keptBy = null), "precondition: alice is shown the other one")
        // alice taps "keep"
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        deliver(alice, carol, later + day)
        assertNull(CircleSuccession.openClaim(carol.group("c1")!!), "no claim is open on carol's phone any more")
        assertTrue(carol.share.succession.view(carol.group("c1")!!, carol.id, later + day) !is SuccessionView.Claimed)
        // bob takes over on the claim alice never saw
        val due = later + 16 * day
        assertIs<Outcome.Rejected>(forcedTakeover(bob, carol, forMembers, due))
        assertIs<Outcome.Rejected>(forcedTakeover(bob, carol, forMembers, due + 20 * day))
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins, "alice keeps her circle on carol's phone")
    }

    @Test
    fun `finding 7 - a claim in another member's name on the admin's phone does not shield the real claim`() {
        val alice = adult("alice", 3); val carol = adult("carol", 5)
        val x = adult("x", 6); val y = adult("y", 7)
        // the claim that is on a phone first stays unless the other claimant's id is smaller: the framed member's is
        val (framed, mallory) = listOf(x, y).sortedBy { it.id }
        circleOf(alice, carol, x, y)
        val later = now + 31 * day
        val base = carol.group("c1")!!
        // mallory's changed app passes on a claim that the framed member never made, to alice's phone only ...
        assertIs<Outcome.Applied>(change(mallory, alice, base, claimOf(base, framed, later - 1000), later))
        // ... and sends its own claim to the members; carol's phone passes it on to alice, where the first one stays
        val real = claimOf(base, mallory, later)
        assertIs<Outcome.Applied>(change(mallory, carol, base, real, later + 1))
        deliver(carol, alice, later + 2)
        assertEquals(framed.id, alice.group("c1")!!.adminClaim?.claimantId, "alice is shown the claim in the framed member's name")
        assertEquals(mallory.id, CircleSuccession.openClaim(carol.group("c1")!!)?.claimantId)
        // alice keeps the role against what she is shown
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        deliver(alice, carol, later + day)
        assertNull(CircleSuccession.openClaim(carol.group("c1")!!), "mallory's claim is over on carol's phone")
        val due = later + 16 * day
        assertIs<Outcome.Rejected>(forcedTakeover(mallory, carol, real, due))
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins)
        forcedTakeover(mallory, alice, real, due)
        assertEquals(setOf(alice.id), alice.group("c1")!!.effectiveAdmins, "and alice's own phone does not follow either")
    }

    @Test
    fun `an admin whose phone answers is there - the claimant's own phone does not take over`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        deliver(bob, carol, later)
        assertTrue(bob.share.succession.view(bob.group("c1")!!, bob.id, later) is SuccessionView.Claimed)
        // alice's phone comes back three days later, takes bob's claim and acknowledges it; alice never taps "keep"
        val back = later + 3 * day
        val acks = bob.outbox.due(back).filter { it.recipient == alice.id }.mapNotNull { alice.receiver.receive(bob.id, it.wire, back).ack }
        assertTrue(acks.isNotEmpty(), "precondition: alice's phone acknowledges")
        acks.forEach { bob.receiver.receive(alice.id, Wire.encode(it), back) }
        assertTrue(bob.share.succession.view(bob.group("c1")!!, bob.id, back) !is SuccessionView.Claimed, "bob is not told a takeover is coming")
        // the wait is over: bob's phone leaves the circle with alice
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        assertEquals(setOf(alice.id), bob.group("c1")!!.effectiveAdmins, "bob's phone did not take over")
        assertEquals(alice.id, bob.group("c1")!!.adminClaim?.keptBy, "its claim ended by alice being there")
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins)
    }

    @Test
    fun `an honest takeover after a real silence still works`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        for (p in listOf(bob, carol)) assertEquals(setOf(bob.id), p.group("c1")!!.effectiveAdmins, "${p.name}: bob runs the circle")
    }
}
