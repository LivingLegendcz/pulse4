package app.pulse4.android.di

import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleDoubt
import app.pulse4.sharing.CircleIds
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.Kinds
import app.pulse4.sync.MemberKey
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sixth audit, finding 2 (circle squatting), on the real phones of [CircleBridgeWorld]: whoever knew the id of a
 * circle could send its own version of it to somebody the real admin was about to add. The phone stored the first
 * copy, the sender was its admin from then on, and the real admin's circle was refused for good without a word.
 *
 * Mallory is a member of the circle: she knows its id, its members and its whole signed history, and she paired
 * with the newcomer. Her messages are written by hand and go through her phone's real outbox and transport.
 */
class CircleSquattingTwoPhoneTest : CircleBridgeWorld() {
    private fun adults(vararg devices: Device) = devices.forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }

    /** Mallory's own version [g] of a circle, with every history she holds and the [keys] she "vouches" for. */
    private fun Device.sendOwnVersion(to: Device, g: Group, at: Long, keys: Map<String, MemberKey> = emptyMap()) {
        val payload = CircleWire.encode(g, CircleMerge.unchanged(g), keys, share.charters.charter(g.id))
        share.consent.emit(id, to.id, Kinds.MEMBERSHIP_UPDATE, "group", g.id, g.version, payload, at)
        sendTo(at, to)
    }

    private fun Device.circle(id: String): Group? = share.groups()[id]

    @Test
    fun `a member who knows the id of a new circle cannot pass its own version off to a newcomer`() {
        val admin = Device("spravce", 1); val mallory = Device("mallory", 61); val newcomer = Device("novacek", 121)
        val stranger = Device("cizi", 181)
        adults(admin, mallory, newcomer)
        admin.pairedWith(mallory, newcomer); mallory.pairedWith(newcomer)
        val founded = admin.share.newCircle("Běžci", setOf(mallory.id))
        val circleId = founded.id
        assertTrue(CircleIds.isFounderBound(circleId))
        admin.share.saveAndBroadcastGroup(founded)
        admin.sendTo(now, mallory)
        assertNotNull(mallory.circle(circleId), "precondition: Mallory is a member and has the circle with its history")

        // Mallory gets in first, before the admin adds the newcomer.
        val squat = Group(circleId, "Běžci", mallory.id, mallory.id, setOf(mallory.id, newcomer.id), 70L, admins = setOf(mallory.id))
        mallory.sendOwnVersion(newcomer, squat, now + 1)
        assertNull(newcomer.circle(circleId), "Mallory's version is not the newcomer's circle")
        val asked = newcomer.share.circleInvitations().single()
        assertEquals(mallory.id, asked.inviterId)
        assertEquals(CircleDoubt.UNPROVEN, asked.doubt, "the user is told that nothing proves Mallory an admin")

        // The admin adds the newcomer: its copy is taken without a question, and Mallory's invitation is gone.
        admin.share.addMemberToGroup(circleId, newcomer.id).getOrThrow()
        admin.sendTo(now + 2, newcomer, mallory)
        assertEquals(setOf(admin.id), newcomer.circle(circleId)?.effectiveAdmins, "admin's outbox: ${admin.outboxSummary(newcomer.id)}")
        assertEquals(setOf(admin.id, mallory.id, newcomer.id), newcomer.circle(circleId)?.members)
        assertTrue(newcomer.share.circleInvitations().isEmpty())

        // Mallory tries again, now with a phone of her own as a member whose key she passes on.
        val withStranger = squat.copy(members = squat.members + stranger.id, version = 90L)
        mallory.sendOwnVersion(newcomer, withStranger, now + 3, mapOf(stranger.id to MemberKey(stranger.info.publicKeyB64, "Karel")))
        assertEquals(setOf(admin.id), newcomer.circle(circleId)?.effectiveAdmins)
        assertFalse(stranger.id in newcomer.circle(circleId)!!.members)
        assertFalse(stranger.id in newcomer.passedOnKeys(), "a key from somebody who is not an admin is not taken")
        assertTrue(newcomer.share.circleInvitations().isEmpty(), "the user is not asked about a circle the phone has proven")
        assertTrue("NOT_PERMITTED" in mallory.outboxSummary(newcomer.id), mallory.outboxSummary(newcomer.id))

        // What the newcomer shares with the circle goes to the circle of the admin.
        val day = shareSleepToCircle(newcomer, circleId, now + 4)
        newcomer.sendTo(now + 4, admin, mallory)
        assertEquals(listOf(day), admin.receivedDailyFrom(newcomer), "newcomer's outbox: ${newcomer.outboxSummary(admin.id)}")
        assertTrue(newcomer.db.outbox().all().none { it.recipient == stranger.id })
    }

    @Test
    fun `an old circle is joined only by the user's word and the real admin is not shut out`() {
        val admin = Device("spravce", 1); val mallory = Device("mallory", 61); val newcomer = Device("novacek", 121)
        val carl = Device("karel", 181)
        adults(admin, mallory, newcomer, carl)
        admin.pairedWith(mallory, newcomer, carl); mallory.pairedWith(newcomer)
        // Carl and the newcomer never met; they only sit on the same Wi-Fi.
        carl.onSameWifiAs(newcomer); newcomer.onSameWifiAs(carl)
        // A circle from a release before the signed history: a plain id, the same copy on every member's phone.
        val circleId = "kruh-2024"
        val old = Group(circleId, "Běžci", admin.id, admin.id, setOf(admin.id, mallory.id, carl.id), 4L, admins = setOf(admin.id))
        listOf(admin, mallory, carl).forEach { it.db.grants().upsertGroup(groupRowWithAuthor(old, admin.id)) }

        val squat = Group(circleId, "Běžci", mallory.id, mallory.id, setOf(mallory.id, newcomer.id), 70L, admins = setOf(mallory.id))
        mallory.sendOwnVersion(newcomer, squat, now + 1)
        assertNull(newcomer.circle(circleId), "nothing is stored before the user decides")

        // The real admin adds the newcomer. Its circle used to be refused here; now it is a second invitation.
        admin.share.addMemberToGroup(circleId, newcomer.id).getOrThrow()
        admin.sendTo(now + 2, newcomer, mallory, carl)
        val invitations = newcomer.share.circleInvitations()
        assertEquals(setOf(mallory.id, admin.id), invitations.mapTo(HashSet()) { it.inviterId })
        assertTrue(invitations.all { it.doubt == CircleDoubt.LEGACY && !it.replaces })
        assertEquals(setOf(newcomer.id), admin.circle(circleId)!!.invited, "the admin sees that the newcomer has not joined yet")

        // The user knows who runs the club and joins the admin's circle.
        newcomer.share.acceptCircleInvitation(invitations.single { it.inviterId == admin.id }.id, now + 3).getOrThrow()
        settle(now + 3, newcomer, admin, mallory, carl)
        assertTrue(admin.circle(circleId)!!.invited.isEmpty(), "the admin learns that the newcomer joined")
        assertEquals(admin.circle(circleId), newcomer.circle(circleId), "admin's outbox: ${admin.outboxSummary(newcomer.id)}")
        // Carl paired only with the admin; the admin's circle brought his key (review H2-V01).
        assertEquals(emptyList(), newcomer.share.unpairedRecipients(circleId))
        assertEquals(admin.id, newcomer.passedOnKeys().getValue(carl.id).vouchedBy)

        // Mallory's invitation is still there as an offer to switch; the user declines it and it stays declined.
        val other = newcomer.share.circleInvitations().single()
        assertEquals(mallory.id, other.inviterId)
        assertTrue(other.replaces)
        assertTrue(newcomer.share.declineCircleInvitation(other.id, now + 20))
        mallory.sendOwnVersion(newcomer, squat.copy(version = 71L), now + 21)
        assertTrue(newcomer.share.circleInvitations().isEmpty())
        assertEquals(setOf(admin.id), newcomer.circle(circleId)?.effectiveAdmins)

        // The newcomer's data reaches the members of the admin's circle, Carl included.
        val day = shareSleepToCircle(newcomer, circleId, now + 30)
        settle(now + 30, newcomer, admin, carl, mallory)
        assertEquals(listOf(day), admin.receivedDailyFrom(newcomer))
        assertEquals(listOf(day), carl.receivedDailyFrom(newcomer), "newcomer's outbox for Carl: ${newcomer.outboxSummary(carl.id)}")
    }

    @Test
    fun `the keys an admin passed on with an invitation are taken when the user joins`() {
        // The admin's first update brings the members' keys. When its later update is lost or late, the newcomer
        // must not end up in a circle whose members it cannot reach.
        val admin = Device("spravce", 1); val newcomer = Device("novacek", 121); val carl = Device("karel", 181)
        adults(admin, newcomer, carl)
        admin.pairedWith(newcomer, carl)
        val circleId = "kruh-2024"
        val old = Group(circleId, "Běžci", admin.id, admin.id, setOf(admin.id, carl.id), 4L, admins = setOf(admin.id))
        listOf(admin, carl).forEach { it.db.grants().upsertGroup(groupRowWithAuthor(old, admin.id)) }

        admin.share.addMemberToGroup(circleId, newcomer.id).getOrThrow()
        admin.pump(now + 1)
        newcomer.processIncoming()
        assertTrue(newcomer.passedOnKeys().isEmpty(), "no key is taken from a circle the user has not joined")
        // The newcomer joins before anything else arrives from the admin.
        newcomer.share.acceptCircleInvitation(newcomer.share.circleInvitations().single().id, now + 2).getOrThrow()
        assertEquals(admin.id, newcomer.passedOnKeys().getValue(carl.id).vouchedBy)
        assertEquals(emptyList(), newcomer.share.unpairedRecipients(circleId))
    }
}
