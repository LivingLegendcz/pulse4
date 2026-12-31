package app.pulse4.android.di

import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import app.pulse4.ui.SharingChoice
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a circle asks its members to share, and their answers, between phones over real databases and outbox. */
class CircleSharingServiceTest {
    private val phones = SharePhones()
    private val now = System.currentTimeMillis()
    private val wanted = setOf(Category.SLEEP, Category.ACTIVITY)

    @AfterTest
    fun tearDown() = phones.close()

    private inner class Side(val phone: SharePhone) {
        val sharing = CircleSharingService({ phone.db }, phone.settings, phone.outbox, { phone.self }, { phone.share })
        private val receiver = Receiver(
            phone.self, RoomReceiverStore(phone.db), sharing.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) },
        )

        fun put(group: Group) = phone.db.grants().upsertGroup(GroupRow(group.id, group.version, Wire.json.encodeToString(Group.serializer(), group)))
        fun view() = sharing.view(phone.self, phone.share.groups().getValue(CIRCLE), now)
        fun asks(to: String, at: Long = now) = phone.outbox.due(at, recipient = to).filter { it.kind == Kinds.CIRCLE_SHARING }
        fun sendAskTo(other: Side, at: Long = now): List<Outcome> = asks(other.phone.self, at).map { item ->
            phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, at)
            other.receiver.receive(phone.self, item.wire, at).also { o -> o.ack?.let { receiver.receive(other.phone.self, Wire.encode(it), at) } }
        }

        fun choose(choice: SharingChoice): Result<Unit> = view().let { sharing.save(it, choice, sharing.plan(phone.self, it, choice, now), now) }
        fun active() = phone.share.grants().filter { it.active }
    }

    private fun circle(vararg members: String, version: Long = 1) =
        Group(CIRCLE, "Rodina", ownerId = "alice", adminId = "alice", members = members.toSet(), version = version, admins = setOf("alice"))

    private fun side(id: String, group: Group, vararg contacts: String) = Side(phones.phone(id, *contacts)).also { it.put(group) }

    private fun pair(): Pair<Side, Side> = circle("alice", "bob").let { side("alice", it, "bob") to side("bob", it, "alice") }

    @Test
    fun `request reaches the member and sends nothing by itself`() {
        val (alice, bob) = pair()
        assertTrue(alice.sharing.ask(CIRCLE, wanted, now).isSuccess)
        assertIs<Outcome.Applied>(alice.sendAskTo(bob).single())

        val view = bob.view()
        assertEquals(wanted, view.asked)
        assertEquals(wanted, view.undecided)
        assertEquals("alice", view.askedBy)
        assertEquals(listOf(CIRCLE), bob.sharing.waiting("bob").map { it.group.id })
        assertTrue(view.suggested.extras.isEmpty(), "a request never suggests the route")
        assertTrue(bob.active().isEmpty())
        assertTrue(bob.phone.openTo("alice").isEmpty())
    }

    @Test
    fun `what the member leaves out is not asked again, a wider request is`() {
        val (alice, bob) = pair()
        alice.sharing.ask(CIRCLE, wanted, now)
        alice.sendAskTo(bob)
        assertTrue(bob.choose(SharingChoice(setOf(Category.SLEEP))).isSuccess)
        assertEquals(setOf(Category.SLEEP), bob.view().sent.categories)
        assertTrue(bob.sharing.waiting("bob").isEmpty())

        alice.sharing.ask(CIRCLE, wanted + Category.HRV, now + 1)
        alice.sendAskTo(bob, now + 1)
        assertEquals(setOf(Category.HRV), bob.view().undecided)
    }

    @Test
    fun `all on sends every category with the route in one step, all off stops it`() {
        val (_, bob) = pair()
        assertTrue(bob.choose(SharingChoice.ALL).isSuccess)
        assertEquals(SharingChoice.ALL, bob.view().sent)
        assertTrue(bob.active().any { Field.ACT_ROUTE in it.fields })
        assertTrue(bob.active().all { it.recipients == setOf("alice") && it.groupId == CIRCLE })
        assertTrue(bob.choose(SharingChoice()).isSuccess)
        assertTrue(bob.active().isEmpty())
    }

    @Test
    fun `choice made alone waits for a member and for a confirmation`() {
        val alice = side("alice", circle("alice"))
        assertTrue(alice.choose(SharingChoice(wanted)).isSuccess)
        assertTrue(alice.active().isEmpty())
        assertFalse(alice.view().waits)

        alice.phone.pairWith("bob")
        alice.put(circle("alice", "bob", version = 2))
        assertTrue(alice.view().waits)
        assertEquals(wanted, alice.view().suggested.categories)
        assertTrue(alice.active().isEmpty(), "a new member alone starts nothing")
        assertTrue(alice.choose(alice.view().suggested).isSuccess)
        assertEquals(wanted, alice.view().sent.categories)
        assertFalse(alice.view().waits)
    }

    @Test
    fun `later member gets the request and none of the data before a confirmation`() {
        val (alice, bob) = pair()
        alice.sharing.ask(CIRCLE, wanted, now)
        bob.choose(SharingChoice(setOf(Category.SLEEP)))
        val bigger = circle("alice", "bob", "carl", version = 2)
        listOf(alice, bob).forEach { it.phone.pairWith("carl"); it.put(bigger) }
        alice.sharing.maintain(now + 1)
        assertEquals(1, alice.asks("carl", now + 1).size)
        assertEquals(setOf("carl"), bob.view().newMembers)
        assertTrue(bob.active().none { "carl" in it.recipients })
        assertTrue(bob.choose(bob.view().suggested).isSuccess)
        assertEquals(emptySet(), bob.view().newMembers)
        assertTrue(bob.active().any { "carl" in it.recipients })
    }

    @Test
    fun `only an admin may ask and only an admin is believed`() {
        val (alice, bob) = pair()
        assertFalse(bob.view().canAsk)
        assertTrue(bob.sharing.ask(CIRCLE, wanted, now).isFailure)
        bob.put(circle("alice", "bob").copy(adminId = "bob", admins = setOf("bob")))
        assertTrue(bob.sharing.ask(CIRCLE, wanted, now).isSuccess)
        assertIs<Outcome.Rejected>(bob.sendAskTo(alice).single())
        assertTrue(alice.view().asked.isEmpty())
    }

    @Test
    fun `refused request is repeated soon, before the member knows the circle`() {
        val (alice, _) = pair()
        alice.sharing.ask(CIRCLE, wanted, now)
        alice.phone.ackAllTo("bob", now, Ack.Status.REJECTED, "NOT_PERMITTED")
        alice.sharing.maintain(now + 60_000)
        assertTrue(alice.asks("bob", now + 60_000).isEmpty())
        val later = now + 20 * 60_000L
        alice.sharing.maintain(later)
        assertEquals(1, alice.asks("bob", later).size)
    }

    @Test
    fun `child without a parent's consent sends nothing`() {
        val (alice, bob) = pair()
        bob.phone.share.declareAge(AgeState.MINOR, now)
        alice.sharing.ask(CIRCLE, wanted, now)
        alice.sendAskTo(bob)
        assertTrue(bob.choose(SharingChoice(wanted)).isFailure)
        assertTrue(bob.phone.share.effectiveGrants().isEmpty())
        assertTrue(bob.phone.openTo("alice").isEmpty())
    }

    private companion object {
        const val CIRCLE = "circle-1"
    }
}
