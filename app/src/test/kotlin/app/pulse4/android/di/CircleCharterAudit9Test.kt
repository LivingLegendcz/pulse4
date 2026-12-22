package app.pulse4.android.di

import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CharterRecord
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.CircleCharter
import app.pulse4.sharing.CircleCharters
import app.pulse4.sharing.CircleMerge
import app.pulse4.sharing.Group
import app.pulse4.sync.CircleWire
import app.pulse4.sync.E2eeCrypto
import app.pulse4.sync.Kinds
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Ninth audit, finding 29, on the real phones of [CircleBridgeWorld]: an admin (also one that was demoted meanwhile,
 * on a phone that has not heard of it yet) attached a signed record "the other admin lost the role" to a message
 * every member takes. The member's phone kept the record for good: the real admin was no longer proven there, and a
 * stranger's copy of the circle was offered to the user instead of being refused.
 */
class CircleCharterAudit9Test : CircleBridgeWorld() {
    private fun adults(vararg devices: Device) = devices.forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }
    private fun Device.circle(id: String): Group? = share.groups()[id]

    /** The seed [CircleBridgeWorld.Device] makes its identity from. */
    private fun signAs(seedBase: Int, circleId: String, draft: CharterRecord): CharterRecord {
        val seed = ByteArray(32) { (it + seedBase).toByte() }
        return draft.copy(sig = Base64.getEncoder().encodeToString(E2eeCrypto.signDetached(seed, draft.canonical(circleId))))
    }

    @Test
    fun `a record that says more than the copy of the circle is not kept, and the real admin stays proven`() {
        val admin = Device("spravce", 1); val x = Device("druhy", 61); val p = Device("clen", 121); val mallory = Device("mallory", 181)
        adults(admin, x, p, mallory)
        admin.pairedWith(x, p); x.pairedWith(p); mallory.pairedWith(p)
        val circleId = admin.share.newCircle("Běžci", setOf(x.id, p.id)).also { admin.share.saveAndBroadcastGroup(it) }.id
        settle(now, admin, x, p)
        admin.share.promoteCircleAdmin(circleId, x.id).getOrThrow()
        settle(now + 1, admin, x, p)
        val before = assertNotNull(p.circle(circleId))
        assertEquals(setOf(admin.id, x.id), before.effectiveAdmins)
        assertTrue(p.share.charters.verified(before), "precondition: the member's phone has the circle proven")

        // X leaves, and attaches a record it signed with its admin role: "the founder is no admin any more".
        val mine = assertNotNull(x.circle(circleId))
        val forged = signAs(61, circleId, CharterRecord(CircleCharters.ROLE, admin.id, 2, x.id, 1, atMs = now + 2))
        val end = signAs(61, circleId, CharterRecord(CircleCharters.ROLE, x.id, 2, x.id, 1, atMs = now + 2))
        val own = assertNotNull(x.share.charters.charter(circleId))
        val left = assertNotNull(CircleAdminPolicy.leaveCircle(mine, x.id))
        val payload = CircleWire.encode(left, CircleMerge.between(mine, left), emptyMap(), CircleCharter(own.keys + (x.id to x.info.publicKeyB64), own.records + end + forged))
        x.share.consent.emit(x.id, p.id, Kinds.MEMBERSHIP_UPDATE, "group", circleId, left.version, payload, now + 2)
        x.sendTo(now + 2, p)

        val after = assertNotNull(p.circle(circleId))
        assertFalse(x.id in after.members, "the leaving itself is taken: ${x.outboxSummary(p.id)}")
        assertEquals(setOf(admin.id), after.effectiveAdmins)
        assertEquals(setOf(admin.id), p.share.charters.view(after).admins, "the history says what the copy says")
        assertTrue(p.share.charters.verified(after), "the real admin is still proven on the member's phone")

        // So a stranger's copy of the circle is still refused without a question.
        val squat = Group(circleId, "Běžci", mallory.id, mallory.id, setOf(mallory.id, p.id), 70L, admins = setOf(mallory.id))
        val theirs = CircleWire.encode(squat, CircleMerge.unchanged(squat), emptyMap(), null)
        mallory.share.consent.emit(mallory.id, p.id, Kinds.MEMBERSHIP_UPDATE, "group", circleId, squat.version, theirs, now + 3)
        mallory.sendTo(now + 3, p)
        assertTrue(p.share.circleInvitations().isEmpty(), "the user is not asked about a circle the phone has proven")
        assertEquals(setOf(admin.id), p.circle(circleId)?.effectiveAdmins)

        // What the copy does say is kept as before: the admin promotes the member and takes the role back.
        admin.sendTo(now + 4, p)
        admin.share.promoteCircleAdmin(circleId, p.id).getOrThrow()
        settle(now + 5, admin, p)
        admin.share.demoteCircleAdmin(circleId, p.id).getOrThrow()
        settle(now + 6, admin, p)
        val last = assertNotNull(p.circle(circleId))
        assertEquals(2, p.share.charters.view(last).step(p.id))
        assertEquals(2, p.share.charters.view(last).step(x.id), "X's own end of the role was kept too")
        assertTrue(p.share.charters.verified(last))
    }
}
