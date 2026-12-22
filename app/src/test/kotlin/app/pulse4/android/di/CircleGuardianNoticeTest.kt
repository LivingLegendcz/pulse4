package app.pulse4.android.di

import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.BuiltInHandlers
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Review B-08: the guardian approves a circle with the members it then has; an admin may add members later without
 * a new approval. The child's phone tells its guardians who joined, and the guardian sees it next to the approval.
 */
class CircleGuardianNoticeTest : ConsentWorld() {

    private fun notices(guardian: Party, child: Party) = guardian.share.guardianNotices.notices(child.id)

    @Test
    fun `a guardian learns who joined a circle it approved and sees each member once`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3)
        val m = Party("m", 4); val n = Party("n", 5); val p = Party("p", 6); val q = Party("q", 7)
        link(child, guardian); child.knows(admin, m, n)
        val v1 = joinApproved(child, guardian, admin, setOf(m.id))
        assertTrue(child.outbox.due(now + 3).none { it.kind == Kinds.CIRCLE_MEMBERS_NOTICE }, "the guardian saw the members when approving")

        val v2 = v1.copy(members = v1.members + n.id, version = 2)
        assertIs<Outcome.Applied>(membership(admin, child, v2, now + 10))
        assertEquals(v2, child.group("c1"), "adding a member needs no new approval")
        deliver(child, guardian, now + 11)
        val first = notices(guardian, child).single()
        assertEquals("Fotbal", first.notice.circleName)
        assertEquals(listOf(n.id), first.notice.added.map { it.id })
        assertEquals("n", first.notice.added.single().name, "the child's name for the member goes along")
        assertEquals(4, first.notice.memberCount)

        // Another member before the guardian looked: one notice lists both. The same copy again changes nothing.
        val v3 = v2.copy(members = v2.members + p.id, version = 3)
        assertIs<Outcome.Applied>(membership(admin, child, v3, now + 12))
        membership(admin, child, v3, now + 13)
        deliver(child, guardian, now + 14)
        assertEquals(setOf(n.id, p.id), notices(guardian, child).single().notice.added.mapTo(HashSet()) { it.id })

        // Once seen, only who joins later is listed.
        guardian.share.guardianNotices.dismiss(first.id)
        assertEquals(emptyList(), notices(guardian, child))
        val v4 = v3.copy(members = v3.members + q.id, version = 4)
        assertIs<Outcome.Applied>(membership(admin, child, v4, now + 15))
        deliver(child, guardian, now + 16)
        assertEquals(listOf(q.id), notices(guardian, child).single().notice.added.map { it.id })
        // A removal is no news for the guardian.
        val v5 = v4.copy(members = v4.members - p.id, version = 5)
        assertIs<Outcome.Applied>(membership(admin, child, v5, now + 17))
        assertTrue(child.outbox.due(now + 18).none { it.kind == Kinds.CIRCLE_MEMBERS_NOTICE })
    }

    @Test
    fun `only a guardian of the child takes the notice and an older guardian app refuses it for good`() {
        val child = Party("child", 1); val guardian = Party("guardian", 2); val admin = Party("admin", 3); val n = Party("n", 5)
        link(child, guardian); child.knows(admin, n)
        val v1 = joinApproved(child, guardian, admin, emptySet())
        guardian.knows(admin)
        val payload = """{"circleId":"c1","circleName":"Fotbal","added":[{"id":"${n.id}"}],"memberCount":3,"sentAtMs":$now}"""
        fun from(author: Party, body: String) =
            guardian.receiver.receive(author.id, Wire.encode(MessageBuilder(author.id).build(guardian.id, Kinds.CIRCLE_MEMBERS_NOTICE, "circle_members", "c1", 2, body, now)), now)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<Outcome.Rejected>(from(admin, payload)).reason, "the admin is not the child's guardian")
        assertEquals(RejectReason.INVALID_PAYLOAD, assertIs<Outcome.Rejected>(from(child, """{"circleId":"c1"}""")).reason)
        assertEquals(emptyList(), notices(guardian, child))

        // A guardian on 0.2.15 has no handler for the kind: the child's item ends refused, it is not sent again.
        val older = Receiver(
            selfId = guardian.id, store = RoomReceiverStore(guardian.db),
            handlers = BuiltInHandlers.all() + buildGuardianConsentHandlers(guardian.share) - Kinds.CIRCLE_MEMBERS_NOTICE,
            ackSink = AckSink { _, _ -> }, builder = MessageBuilder(guardian.id),
        )
        assertIs<Outcome.Applied>(membership(admin, child, v1.copy(members = v1.members + n.id, version = 2), now + 10))
        val item = child.outbox.due(now + 11).single { it.kind == Kinds.CIRCLE_MEMBERS_NOTICE }
        val out = older.receive(child.id, item.wire, now + 11)
        child.outbox.onAck(guardian.id, Wire.json.decodeFromString(Ack.serializer(), out.ack!!.payload))
        assertEquals(DeliveryState.REJECTED_BY_PEER.name, child.db.outbox().find(item.eventId)!!.state)
        assertTrue(child.outbox.due(now + 12).none { it.kind == Kinds.CIRCLE_MEMBERS_NOTICE })
    }
}
