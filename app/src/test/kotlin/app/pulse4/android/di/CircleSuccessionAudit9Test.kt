package app.pulse4.android.di

import app.pulse4.sharing.AdminClaim
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.CircleSuccession
import app.pulse4.sharing.Group
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Ninth audit, findings 1 and 4 to 8: an admin that is there does not lose its circle through a claim that was
 * relayed, replayed or kept by the wrong member. Real Room devices; "a changed app" sends hand-made messages.
 */
class CircleSuccessionAudit9Test : ConsentWorld() {
    private val day = 24L * 60 * 60 * 1000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun circleOf(admin: Party, vararg others: Party): Group {
        val all = listOf(admin, *others)
        all.forEach { p -> p.knows(*all.filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", admin.id, admin.id, all.mapTo(LinkedHashSet()) { it.id }, 1L, admins = setOf(admin.id))
        admin.share.saveAndBroadcastGroup(g)
        settle(now, *all.toTypedArray())
        return g
    }

    /** A membership update as a changed app sends it: any circle, any change, any takeover note. */
    private fun raw(from: Party, to: Party, g: Group, payload: String, at: Long): Outcome = to.receiver.receive(
        from.id, Wire.encode(MessageBuilder(from.id).build(to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)), at,
    )

    private fun change(from: Party, to: Party, base: Group, updated: Group, at: Long) =
        raw(from, to, updated, CircleWire.encode(updated, CircleMerge.between(base, updated)), at)

    /** Alice is there: carol hears her all the time. */
    private fun aliceTalksToCarol(alice: Party, carol: Party, at: Long) {
        alice.share.saveAndBroadcastGroup(alice.group("c1")!!.let { it.copy(name = it.name + "!", version = it.version + 1) })
        deliver(alice, carol, at)
    }

    @Test
    fun `a claim sent to the admin's phone alone is shown there and reaches no member as the admin's word`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        aliceTalksToCarol(alice, carol, later - day)
        // bob's phone never got that; its changed app claims and tells alice's phone only
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        deliver(bob, alice, later)
        val shown = alice.share.succession.view(alice.group("c1")!!, alice.id, later)
        assertTrue(shown is SuccessionView.Claimed && shown.canKeep, "alice is shown the claim: $shown")
        // alice's phone does not repeat the circle because of it ...
        assertEquals(emptyList(), deliver(alice, carol, later + 1), "nothing goes to carol")
        assertNull(carol.group("c1")!!.adminClaim)
        // ... and her next change does not carry the claim either: not in what her phone sends ...
        alice.share.saveAndBroadcastGroup(alice.group("c1")!!.let { it.copy(name = it.name + "!", version = it.version + 1) })
        val sent = alice.outbox.due(later + 2).filter { it.recipient == carol.id && it.kind == Kinds.MEMBERSHIP_UPDATE }
            .map { checkNotNull(Wire.decode(it.wire)).payload }
        assertTrue(sent.isNotEmpty(), "precondition: the change is queued for carol")
        sent.forEach { payload ->
            assertNull(Wire.json.decodeFromString(Group.serializer(), payload).adminClaim, "an open claim of a member is not sent as the admin's word")
            assertNull((CircleWire.readOp(payload) as? CircleWire.OpRead.Present)?.op?.claim, "nor as a change of the claim")
        }
        // ... and not in what carol's phone keeps
        deliver(alice, carol, later + 2)
        assertEquals(alice.group("c1")!!.name, carol.group("c1")!!.name, "precondition: carol took alice's change")
        assertNull(carol.group("c1")!!.adminClaim, "the claim alice's phone shows is not carol's")
        assertEquals(bob.id, alice.group("c1")!!.adminClaim?.claimantId, "alice still sees it and can keep the role")
        // bob's phone takes over when its own time is up; carol, who hears alice, does not follow, then or later
        val due = later + 16 * day
        aliceTalksToCarol(alice, carol, due - day)
        bob.share.planAndEnqueue(due)
        deliver(bob, carol, due)
        bob.share.planAndEnqueue(due + 8 * day)
        deliver(bob, carol, due + 8 * day)
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins, "alice keeps her circle on carol's phone")
        assertNull(carol.group("c1")!!.adminClaim)
    }

    @Test
    fun `an update that only names a takeover, sent to the admin alone, starts nothing on the members`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        val g = circleOf(alice, bob, carol)
        val later = now + 31 * day
        aliceTalksToCarol(alice, carol, later - day)
        val base = alice.group("c1")!!
        val claim = AdminClaim(bob.id, later - 20 * day, later - 20 * day + CircleSuccession.WAIT_MS)
        val taken = CircleSuccession.takeOver(base.copy(adminClaim = claim), bob.id, later)!!
        assertIs<Outcome.Applied>(raw(bob, alice, taken, CircleWire.encode(taken, CircleMerge.unchanged(taken), takeover = claim), later))
        assertEquals(setOf(alice.id), alice.group("c1")!!.effectiveAdmins)
        assertEquals(claim, alice.group("c1")!!.adminClaim, "alice's phone shows the claim it learned of")
        assertEquals(emptyList(), deliver(alice, carol, later + 1))
        aliceTalksToCarol(alice, carol, later + 2)
        assertNull(carol.group("c1")!!.adminClaim)
        assertTrue(g.id == "c1")
    }

    @Test
    fun `a member that lost the admin role long ago cannot get the circle by keeping after somebody else's takeover`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        // carol was an admin for a while; alice took the role back
        alice.share.promoteCircleAdmin("c1", carol.id).getOrThrow()
        settle(now + 1, alice, bob, carol)
        alice.share.demoteCircleAdmin("c1", carol.id).getOrThrow()
        settle(now + 2, alice, bob, carol)
        assertEquals(setOf(alice.id), bob.group("c1")!!.effectiveAdmins)
        // alice's phone is lost; bob claims and takes over, carol follows
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, bob, carol)
        val claimed = carol.group("c1")!!
        val claim = claimed.adminClaim!!
        val due = later + 16 * day
        bob.share.planAndEnqueue(due)
        settle(due, bob, carol)
        assertEquals(setOf(bob.id), carol.group("c1")!!.effectiveAdmins, "precondition: carol follows bob")
        val key = BuiltInHandlers.claimKey("c1", claim)
        assertEquals(due, bob.db.inbox().tombstoneVersion(alice.id, BuiltInHandlers.TAKEOVER_REPLACED_TYPE, key), "bob's phone noted whom it replaced")
        assertNull(bob.db.inbox().tombstoneVersion(carol.id, BuiltInHandlers.TAKEOVER_REPLACED_TYPE, key))

        // carol's changed app says she kept the role against bob's claim
        val fake = claimed.copy(adminClaim = claim.copy(keptBy = carol.id), version = claimed.version + 1)
        assertIs<Outcome.Rejected>(change(carol, bob, claimed, fake, due + day))
        bob.share.planAndEnqueue(due + 2 * day)
        settle(due + 2 * day, bob, carol)
        for (p in listOf(bob, carol)) assertEquals(setOf(bob.id), p.group("c1")!!.effectiveAdmins, "${p.name}: bob stays the admin")

        // alice's phone turns up after all and she keeps the role: she is the one bob replaced, so she gets it back
        settle(due + 3 * day, alice, bob, carol)
        alice.share.succession.keep("c1", alice.id, due + 4 * day).getOrThrow()
        deliver(alice, bob, due + 4 * day)
        bob.share.planAndEnqueue(due + 5 * day)
        settle(due + 5 * day, alice, bob, carol)
        for (p in listOf(alice, bob, carol)) assertEquals(setOf(alice.id), p.group("c1")!!.effectiveAdmins, p.name)
    }

    @Test
    fun `a claim the admin kept does not come back with the wait it served the first time`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val later = now + 31 * day
        bob.share.succession.claim("c1", bob.id, later).getOrThrow()
        settle(later, alice, bob, carol)
        val withX = alice.group("c1")!!
        val x = withX.adminClaim!!
        alice.share.succession.keep("c1", alice.id, later + day).getOrThrow()
        settle(later + day, alice, bob, carol)
        assertEquals(alice.id, carol.group("c1")!!.adminClaim?.keptBy, "precondition: carol knows the claim was kept")

        // three weeks later bob's changed app sends a new claim z to alice's phone, then x again, then a takeover on x
        val at = later + 21 * day
        val kept = alice.group("c1")!!
        val z = kept.copy(adminClaim = AdminClaim(bob.id, at, at + CircleSuccession.WAIT_MS), version = kept.version + 1)
        assertIs<Outcome.Applied>(change(bob, alice, kept, z, at))
        val again = z.copy(adminClaim = x, version = z.version + 1)
        change(bob, alice, z, again, at + 1)
        val taken = CircleSuccession.takeOver(again, bob.id, at + 2)!!
        change(bob, alice, again, taken, at + 2)
        assertEquals(setOf(alice.id), alice.group("c1")!!.effectiveAdmins, "alice is still the admin on her own phone")
        // nothing of it reaches carol through alice's phone, and bob's takeover is refused there too
        settle(at + 3, alice, carol)
        aliceTalksToCarol(alice, carol, at + 4)
        assertEquals(alice.id, carol.group("c1")!!.adminClaim?.keptBy, "on carol's phone the claim stays kept")
        assertIs<Outcome.Rejected>(change(bob, carol, again, taken, at + 5))
        assertEquals(setOf(alice.id), carol.group("c1")!!.effectiveAdmins)
    }
}
