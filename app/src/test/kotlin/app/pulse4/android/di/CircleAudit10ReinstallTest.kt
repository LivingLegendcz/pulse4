package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleMerge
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
 * Tenth audit, finding 35: a former admin sent its own copy of a circle, with the signed history from before it lost
 * the role, to a member that had been removed. The phone checked only the history that came with the message and took
 * the copy without asking. Real Room devices, real signatures.
 */
class CircleAudit10ReinstallTest : ConsentWorld() {
    private fun adult(name: String, seed: Int) = Party(name, seed).also { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    @Test
    fun `a former admin does not get its copy onto the phone of a removed member`() {
        val founder = adult("founder", 3); val bob = adult("bob", 4); val carol = adult("carol", 5)
        listOf(founder, bob, carol).let { all -> all.forEach { p -> p.knows(*all.filter { it !== p }.toTypedArray()) } }
        val circle = founder.share.newCircle("Fotbal", setOf(bob.id, carol.id))
        founder.share.saveAndBroadcastGroup(circle)
        settle(now, founder, bob, carol)
        founder.share.promoteCircleAdmin(circle.id, bob.id).getOrThrow()
        settle(now + 10, founder, bob, carol)
        // what bob's phone holds while bob is an admin: the copy and the history that proves him
        val asAdmin = assertNotNull(bob.group(circle.id))
        val oldHistory = assertNotNull(bob.share.charters.charter(circle.id))
        assertTrue(bob.id in asAdmin.effectiveAdmins, "precondition")

        founder.share.demoteCircleAdmin(circle.id, bob.id).getOrThrow()
        settle(now + 20, founder, bob, carol)
        founder.share.removeMemberFromGroup(founder.group(circle.id)!!, carol.id).getOrThrow()
        settle(now + 30, founder, bob, carol)
        val kept = assertNotNull(carol.group(circle.id))
        assertFalse(carol.id in kept.members, "precondition: carol's phone knows it was removed")
        assertEquals(setOf(founder.id), kept.effectiveAdmins, "and that bob lost the role")

        // bob's changed app: the circle with bob as its admin and carol back in it, and the history from before
        val bobs = asAdmin.copy(adminId = bob.id, admins = setOf(bob.id), members = setOf(bob.id, carol.id), version = kept.version + 5)
        val payload = CircleWire.encode(bobs, CircleMerge.unchanged(bobs), charter = oldHistory)
        val out = carol.receiver.receive(
            bob.id, Wire.encode(MessageBuilder(bob.id).build(carol.id, Kinds.MEMBERSHIP_UPDATE, "group", bobs.id, bobs.version, payload, now + 40)), now + 40,
        )
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(out).reason)
        assertEquals(kept, carol.group(circle.id), "carol's phone keeps its copy")
        assertEquals(emptyList(), carol.share.circleInvitations(), "and does not ask her to switch to bob's")

        // the real admin adds carol back as before
        founder.share.addMemberToGroup(circle.id, carol.id).getOrThrow()
        settle(now + 50, founder, carol)
        assertTrue(carol.id in carol.group(circle.id)!!.members)
        assertEquals(setOf(founder.id), carol.group(circle.id)!!.effectiveAdmins)
    }
}
