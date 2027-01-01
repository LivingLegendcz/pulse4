package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.SentRow
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Group
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.ActivityPraise
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** One-tap praise between phones, over real databases, outbox and receiver. */
class PraiseServiceTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()
    private val day = 24 * 3_600_000L

    @AfterTest
    fun tearDown() = phones.close()

    private inner class Side(val phone: SharePhone) {
        val id = phone.self
        val praises = PraiseService({ phone.db }, phone.settings, phone.outbox, { phone.share.consent })
        private val receiver = Receiver(id, RoomReceiverStore(phone.db), praises.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) })

        fun put(group: Group) = phone.db.grants().upsertGroup(GroupRow(group.id, group.version, Wire.json.encodeToString(Group.serializer(), group)))
        fun waiting(at: Long = now) = phone.outbox.due(at).filter { it.kind == Kinds.ACTIVITY_PRAISE }.map { it.recipient }.sorted()
        fun praise(owner: Side, on: Boolean = true, at: Long = now, activity: String = RUN) = praises.set(id, owner.id, activity, on, at)
        fun praisedBy() = phone.db.inbox().objectsNow(ActivityPraise.OBJECT_TYPE).map { it.author to it.objectId }.toSet()
        fun news(at: Long = now) = praises.news(at).map { it.author }

        /** What sharing an activity leaves on both phones. */
        fun sharedWith(vararg others: Side) {
            phone.putActivity(RUN, now)
            others.forEach {
                phone.db.inbox().putSent(SentRow(it.id, "activity/$RUN", 1, "h".repeat(64)))
                it.phone.db.inbox().putObject(ReceivedRow(id, "activity", RUN, 1, "{}"))
            }
        }

        fun sendTo(other: Side, at: Long = now): List<Outcome> = phone.outbox.due(at, recipient = other.id).map { item ->
            phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, at)
            other.receiver.receive(id, item.wire, at).also { o -> o.ack?.let { receiver.receive(other.id, Wire.encode(it), at) } }
        }
    }

    private fun side(id: String, vararg contacts: String) = Side(phones.phone(id, *contacts))
    private fun circle(vararg members: String, version: Long = 1) =
        Group("c1", "Rodina", ownerId = members[0], adminId = members[0], members = members.toSet(), version = version, admins = setOf(members[0]))

    private fun pair(): Pair<Side, Side> = (side("alice", "bob") to side("bob", "alice")).also { (alice, bob) -> alice.sharedWith(bob) }

    @Test
    fun `praise reaches the owner once, can be taken back and given again without a second alert`() {
        val (alice, bob) = pair()
        bob.praise(alice).getOrThrow()
        bob.praise(alice, at = now + 1).getOrThrow()
        assertEquals(listOf("alice"), bob.waiting(now + 1), "a second tap on the same state sends nothing")
        assertIs<Outcome.Applied>(bob.sendTo(alice).single())
        assertEquals(setOf("bob" to RUN), alice.praisedBy())
        assertEquals(listOf("bob"), alice.news())
        bob.praises.maintain("bob", now + 40 * day)
        assertTrue(bob.waiting(now + 40 * day).isEmpty(), "a confirmed praise is not sent again")
        assertEquals(listOf(GivenPraise("alice", RUN, waitsForUpdate = false)), bob.praises.given())

        bob.praise(alice, on = false, at = now + 2).getOrThrow()
        bob.sendTo(alice, now + 2)
        assertTrue(alice.praisedBy().isEmpty() && alice.news().isEmpty() && bob.praises.given().isEmpty())

        bob.praise(alice, at = now + 3).getOrThrow()
        bob.sendTo(alice, now + 3)
        assertEquals(setOf("bob" to RUN), alice.praisedBy())
        assertTrue(alice.news().isEmpty(), "giving it again and again must not ring the other phone")
    }

    @Test
    fun `praise taken back before it left is as if it never was`() {
        val (alice, bob) = pair()
        bob.praise(alice).getOrThrow()
        bob.praise(alice, on = false, at = now + 1).getOrThrow()
        assertTrue(bob.waiting(now + 1).isEmpty())
        bob.praise(alice, at = now + 2).getOrThrow()
        bob.sendTo(alice, now + 2)
        assertEquals(listOf("bob"), alice.news(), "the owner hears of it for the first time")

        // Taken back, given and taken back again offline: the owner has the first one, so the end must still arrive.
        bob.praise(alice, on = false, at = now + 3).getOrThrow()
        bob.praise(alice, at = now + 4).getOrThrow()
        bob.praise(alice, on = false, at = now + 5).getOrThrow()
        bob.sendTo(alice, now + 5)
        assertTrue(alice.praisedBy().isEmpty())
    }

    @Test
    fun `only somebody who was sent the activity may praise it, and only as it is`() {
        val (alice, bob) = pair()
        val carl = side("carl", "alice")
        alice.phone.pairWith("carl")
        assertTrue(carl.praise(alice).isFailure, "an activity this phone never got")
        // A changed app that praises what it only guesses.
        carl.phone.db.inbox().putObject(ReceivedRow("alice", "activity", RUN, 1, "{}"))
        carl.praise(alice).getOrThrow()
        assertIs<Outcome.Rejected>(carl.sendTo(alice).single())
        bob.phone.db.inbox().putObject(ReceivedRow("alice", "activity", "garmin-9", 1, "{}"))
        bob.praise(alice, activity = "garmin-9").getOrThrow()
        assertIs<Outcome.Rejected>(bob.sendTo(alice).single())
        assertTrue(alice.praisedBy().isEmpty())
        assertFalse(ActivityPraise(RUN, now + 30 * day, true).isPlausible(now))
        assertNull(ActivityPraise.parse("""{"activityId":"${"x".repeat(200)}","rev":1,"given":true}"""))
    }

    @Test
    fun `an older message arriving late changes nothing`() {
        val (alice, bob) = pair()
        bob.praise(alice).getOrThrow()
        val old = bob.phone.outbox.due(now, recipient = "alice").single()
        bob.phone.outbox.onTransportResult(old.eventId, TransportResult.Handed, now)
        bob.praise(alice, on = false, at = now + 1).getOrThrow()
        bob.sendTo(alice, now + 1)
        val alicesReceiver = Receiver("alice", RoomReceiverStore(alice.phone.db), alice.praises.handlers(), AckSink { _, _ -> })
        assertIs<Outcome.Stale>(alicesReceiver.receive("bob", old.wire, now + 2))
        assertTrue(alice.praisedBy().isEmpty())
    }

    @Test
    fun `an older app gets the praise after its update and a lost one is repeated`() {
        val (alice, bob) = pair()
        bob.praise(alice).getOrThrow()
        bob.phone.ackAllTo("alice", now, Ack.Status.REJECTED, "UNKNOWN_SCHEMA")
        assertTrue(bob.praises.given().single().waitsForUpdate)
        bob.praises.maintain("bob", now + 2 * day)
        assertTrue(bob.waiting(now + 2 * day).isEmpty(), "it waits for the update instead of being refused again")
        bob.phone.outbox.requeueRejectedByPeer("alice", setOf(Kinds.ACTIVITY_PRAISE), now + 3 * day)
        bob.phone.ackAllTo("alice", now + 3 * day, Ack.Status.REJECTED, "NOT_PERMITTED")
        bob.praises.maintain("bob", now + 4 * day)
        bob.sendTo(alice, now + 4 * day)
        assertEquals(setOf("bob" to RUN), alice.praisedBy())
        assertFalse(bob.praises.given().single().waitsForUpdate)
    }

    @Test
    fun `members who know each other only through the circle can praise while both are in it`() {
        val alice = side("alice"); val bob = side("bob")
        val both = circle("alice", "bob")
        listOf(alice to "bob", bob to "alice").forEach { (me, other) ->
            me.put(both)
            me.phone.settings.put(CircleMemberKeys.KEY, CircleMemberKeys.encode(listOf(CircleMemberKey(other, "pub-$other", name = other, circleId = "c1"))))
        }
        alice.sharedWith(bob)
        assertTrue(bob.praises.mayPraise("bob", "alice"))
        bob.praise(alice).getOrThrow()
        assertIs<Outcome.Applied>(bob.sendTo(alice).single())
        bob.put(circle("alice", "carl", version = 2))
        assertFalse(bob.praises.mayPraise("bob", "alice"))
    }

    @Test
    fun `a child praises only in an approved circle or its guardian, and is praised like anybody`() {
        val kid = side("kid", "mum", "friend"); val friend = side("friend", "kid"); val mum = side("mum", "kid")
        kid.phone.share.declareAge(AgeState.MINOR, now)
        kid.put(circle("friend", "kid"))
        listOf(friend, mum).forEach { it.sharedWith(kid) }
        assertFalse(kid.praises.mayPraise("kid", "friend"), "the guardian has not approved the circle")
        assertTrue(kid.praise(friend).isFailure)
        assertFalse(kid.praises.mayPraise("kid", "mum"), "a contact alone is not enough")
        val link = FamilyLink("l", parentId = "mum", childId = "kid", status = FamilyLinkStatus.VERIFIED, createdAtMs = 1, verifiedAtMs = 1)
        kid.phone.db.familyLinks().upsert(FamilyLinkRow("l", "mum", "kid", "VERIFIED", 1, Wire.json.encodeToString(FamilyLink.serializer(), link)))
        assertTrue(kid.praises.mayPraise("kid", "mum"))
        kid.praise(mum).getOrThrow()
        assertEquals(listOf("mum"), kid.waiting())

        kid.sharedWith(friend)
        friend.praise(kid).getOrThrow()
        assertIs<Outcome.Applied>(friend.sendTo(kid).single())
        assertEquals(setOf("friend" to RUN), kid.praisedBy())
    }

    @Test
    fun `praise follows a new number of the activity and a new identity`() {
        val (alice, bob) = pair()
        bob.praise(alice).getOrThrow()
        bob.sendTo(alice)
        PraiseService.follow(alice.phone.db, RUN, "garmin-7")
        assertEquals(setOf("bob" to "garmin-7"), alice.praisedBy())
        val raw = bob.phone.settings.getRaw(PraiseService.KEY)
        assertEquals("alice2", PraiseService.decode(PraiseService.remap(raw, "alice", "alice2")).single().to)
        assertNull(PraiseService.remap(raw, "nobody", "other"))
    }

    private companion object {
        const val RUN = "fit-1"
    }
}
