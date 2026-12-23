package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleHistory
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Tenth audit, findings 5 and 32, with real Room devices: an admin whose changed app wrote the cap of the history
 * counts next to its own name is removed like anybody else, and the handover messages bring no counts of their
 * sender's making.
 */
class CircleAudit10CountsFlowTest : ConsentWorld() {
    private val oldCap = 1_000_000

    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    private fun circleOf(admin: Party, vararg others: Party): Group {
        val all = listOf(admin, *others)
        all.forEach { p -> p.knows(*all.filter { it !== p }.toTypedArray()) }
        val g = Group("c1", "Fotbal", admin.id, admin.id, all.mapTo(LinkedHashSet()) { it.id }, 1L, admins = setOf(admin.id))
        admin.share.saveAndBroadcastGroup(g)
        settle(now, *all.toTypedArray())
        return g
    }

    /** A membership update as a changed app sends it: any circle with any history, and the change that led to it. */
    private fun change(from: Party, to: Party, base: Group, updated: Group, at: Long): Outcome = to.receiver.receive(
        from.id,
        Wire.encode(
            MessageBuilder(from.id).build(
                to.id, Kinds.MEMBERSHIP_UPDATE, "group", updated.id, updated.version, CircleWire.encode(updated, CircleMerge.between(base, updated)), at,
            ),
        ),
        at,
    )

    @Test
    fun `a co-admin that wrote the cap next to its own name is removed on every phone`() {
        val alice = adult("alice", 3); val mallory = adult("mallory", 4); val carol = adult("carol", 5)
        circleOf(alice, mallory, carol)
        alice.share.promoteCircleAdmin("c1", mallory.id).getOrThrow()
        settle(now + 10, alice, mallory, carol)
        val base = carol.group("c1")!!
        assertEquals(setOf(alice.id, mallory.id), base.effectiveAdmins, "precondition: mallory is a co-admin")

        // mallory's changed app writes the cap next to its own name and tells everybody
        val inflated = base.copy(removals = mapOf(mallory.id to oldCap), demotions = mapOf(mallory.id to oldCap), version = base.version + 1)
        for (p in listOf(alice, carol)) assertIs<Outcome.Applied>(change(mallory, p, base, inflated, now + 20), p.name)
        assertEquals(oldCap, alice.group("c1")!!.removals[mallory.id], "precondition: alice's copy holds the count")

        // alice removes mallory with the ordinary button. Carol's phone used to refuse that update as malformed, and
        // every later one from alice with it
        alice.share.removeMemberFromGroup(alice.group("c1")!!, mallory.id).getOrThrow()
        settle(now + 30, alice, carol)
        for (p in listOf(alice, carol)) {
            val g = p.group("c1")!!
            assertFalse(mallory.id in g.members, "${p.name}: mallory is out")
            assertEquals(setOf(alice.id), g.effectiveAdmins, p.name)
            assertTrue(CircleHistory.wellFormed(g), "${p.name}: ${g.removals}")
        }
        alice.share.saveAndBroadcastGroup(alice.group("c1")!!.let { it.copy(name = "Fotbal B", version = it.version + 1) })
        settle(now + 40, alice, carol)
        assertEquals("Fotbal B", carol.group("c1")!!.name, "alice's copy is not frozen")
    }

    @Test
    fun `the handover messages pass the history check and add nothing to the history of a known circle`() {
        val alice = adult("alice", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        circleOf(alice, bob, carol)
        val known = carol.group("c1")!!

        // the offer, as alice's changed app sends it: with counts of its own making, or with a history that is malformed
        val offered = assertNotNull(CircleAdminPolicy.initiateHandover(known, alice.id, bob.id, now + 10))
        val malformedOffer = offered.copy(removals = mapOf(carol.id to CircleHistory.MAX_COUNT))
        val refused = send(alice, carol, Kinds.ADMIN_HANDOVER_REQUEST, malformedOffer, now + 10)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(refused).reason, "a member with the last count: no such copy is taken")
        val forgedOffer = offered.copy(removals = mapOf(carol.id to oldCap, "0".repeat(32) to CircleHistory.MAX_COUNT), demotions = mapOf(bob.id to 7))
        assertIs<Outcome.Applied>(send(alice, carol, Kinds.ADMIN_HANDOVER_REQUEST, forgedOffer, now + 11))
        val withOffer = carol.group("c1")!!
        assertEquals(bob.id, withOffer.pendingAdminHandover?.targetMemberId, "the offer itself is taken")
        assertEquals(emptyMap(), withOffer.removals, "the counts that came with it are not")
        assertEquals(emptyMap(), withOffer.demotions)

        // the result, as bob's changed app sends it: bob is no admin of carol's copy yet
        val accepted = assertNotNull(CircleAdminPolicy.acceptHandover(withOffer, bob.id, now + 20, removeInitiator = true))
        val malformedResult = accepted.copy(demotions = accepted.demotions + (bob.id to CircleHistory.MAX_COUNT))
        val refusedResult = send(bob, carol, Kinds.ADMIN_HANDOVER_ACCEPT, malformedResult, now + 20)
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(refusedResult).reason, "an admin with the last count")
        val forgedResult = accepted.copy(
            removals = accepted.removals + mapOf(carol.id to oldCap), demotions = accepted.demotions + mapOf(carol.id to CircleHistory.MAX_COUNT),
        )
        assertIs<Outcome.Applied>(send(bob, carol, Kinds.ADMIN_HANDOVER_ACCEPT, forgedResult, now + 21))
        val after = carol.group("c1")!!
        assertEquals(setOf(bob.id), after.effectiveAdmins, "the handover itself is taken")
        assertFalse(alice.id in after.members)
        assertEquals(accepted.removals, after.removals, "with the history carol's phone counts itself")
        assertEquals(accepted.demotions, after.demotions)
    }
}
