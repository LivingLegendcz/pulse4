package app.pulse4.android.di

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.NetworkRestriction
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.reticulum.HeardMailbox
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json

/** Two phones telling each other their mailboxes, over real databases, outbox and receiver. */
class ContactMailboxServiceTest {
    private val phones = SharePhones()
    private val first = "a1".repeat(16)
    private val second = "b2".repeat(16)
    private val day = 24 * 3_600_000L

    @AfterTest
    fun tearDown() = phones.close()

    private inner class Side(val phone: SharePhone) {
        val registered = HashMap<String, List<String>>()
        var queuedSignals = 0
        fun service() = ContactMailboxService(
            { phone.db }, phone.settings, phone.outbox, { phone.self },
            { contact, boxes -> registered[contact] = boxes }, { queuedSignals++ },
        )
        var mailboxes = service()
        val receiver get() = Receiver(phone.self, RoomReceiverStore(phone.db), mailboxes.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) })

        fun waiting() = phone.db.outbox().openRows().filter { it.kind == Kinds.CONTACT_MAILBOX }

        fun deliverTo(other: Side, nowMs: Long): List<Outcome> = phone.outbox.due(nowMs, recipient = other.phone.self).map { item ->
            phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, nowMs)
            other.receiver.receive(phone.self, item.wire, nowMs).also { outcome ->
                outcome.ack?.let { receiver.receive(other.phone.self, Wire.encode(it), nowMs) }
                other.mailboxes.afterReceive(nowMs)
            }
        }
    }

    private fun pair() = Side(phones.phone("alice", "bob")) to Side(phones.phone("bob", "alice"))

    @Test
    fun `found mailboxes are only offered and an announced one is remembered until one is chosen`() {
        val settings = pair().first.phone.settings
        val third = "c3".repeat(16)
        var heard = listOf(HeardMailbox(second, 3, "Brno, sever"))
        var answering = setOf(first)
        var applied = 0
        var online = true
        fun finder() = MailboxFinder(settings, { listOf("Bob" to listOf(first, third)) }, { online }, { asked, _ -> asked.filter { it in answering } }, { heard }, { setOf("home.example:4242") }, { applied++ })
        assertEquals(listOf(FoundMailbox(first, "Bob"), FoundMailbox(second, null, "Brno, sever", 3)), finder().search(0).boxes, "a contact's mailbox that does not answer is left out")
        assertTrue(settings.mailboxes.isEmpty() && applied == 0, "nothing is set by itself")

        heard = emptyList()
        assertEquals(FoundMailbox(second, null, "Brno, sever", 3), finder().known().last(), "known also after a restart")
        assertEquals(listOf(first), finder().search(0).boxes.map { it.hash }, "but a stranger's one that is silent now is not offered")

        val near = "d4".repeat(16)
        settings.put(MailboxFinder.KEY, "$second $near") // saved by 0.2.23
        heard = listOf(HeardMailbox(near, 1))
        answering = emptySet()
        assertEquals(listOf(near), finder().search(0).boxes.map { it.hash }, "only the one that answered")
        heard = listOf(HeardMailbox(second, 5), HeardMailbox(near, 1))
        assertEquals(listOf(near, second), finder().search(0).boxes.map { it.hash }, "then the nearest")

        answering = setOf(first)
        val local = HeardMailbox(third, 0, server = "home.example:4242")
        heard = listOf(local, HeardMailbox(near, 1))
        assertEquals(listOf(third, first, near), finder().search(0).boxes.map { it.hash }.take(3), "a mailbox on an added server beats a contact's and a near one")
        heard = emptyList()
        answering = emptySet()
        assertEquals(listOf(third to false), finder().search(0).boxes.map { it.hash to it.answered }, "once recognized on an added server it is offered even when silent")
        online = false
        assertEquals(false to listOf(third), finder().search(0).let { it.connected to it.boxes.map(FoundMailbox::hash) }, "and without a connection, which is told apart from finding nothing")
        online = true
        heard = listOf(local.copy(hash = second, server = "gone.example:4242"))
        assertEquals(null, finder().search(0).boxes.first { it.hash == second }.server, "a server that was removed is not the user's any more")

        heard = emptyList()
        finder().use(FoundMailbox(second, null, "Brno, sever", 3))
        assertEquals(listOf(second) to 1, settings.mailboxes.map { it.hash } to applied)
        assertEquals(listOf(third), finder().onServers().map { it.hash }, "the mailbox stays noted with its server")
        assertTrue(finder().known().none { it.contactName == null && it.server == null })
    }

    @Test
    fun `a mailbox chosen together with its server is used only after it passed the check`() {
        val settings = pair().first.phone.settings
        var heard = listOf(HeardMailbox(first, 0, server = "backup.example:4242"), HeardMailbox(second, 1))
        var tried = 0
        fun adopt(works: Boolean = true) = MailboxFinder(settings, { emptyList() }, { true }, { _, _ -> emptyList() }, { heard }, { settings.relayServers.mapTo(HashSet()) { it.key } }, {}).adopt { tried++; works }?.hash
        settings.addRelayServer("backup.example", 4242)
        settings.addRelayServer("home.example", 4242)
        val mine = HeardMailbox("d4".repeat(16), 0, server = "home.example:4242")

        heard = heard + mine
        assertEquals(null to 0, adopt() to tried, "a server chosen before the app said so brings nothing by itself")
        val finder = MailboxFinder(settings, { emptyList() }, { true }, { _, _ -> emptyList() }, { heard }, { emptySet() }, {})
        finder.followServer()
        assertEquals(null, adopt(works = false), "contacts must not be sent to a mailbox that returns nothing")
        assertTrue(settings.mailboxes.isEmpty())
        settings.networkMode = NetworkMode.LOCAL_ONLY
        assertEquals(null, adopt())
        settings.networkMode = NetworkMode.AUTO
        assertEquals(mine.hash, adopt(), "neither a stranger's nor a backup server's one")
        assertEquals(listOf(mine.hash), settings.mailboxes.map { it.hash })
        assertEquals(null to 2, adopt() to tried, "who has a mailbox keeps it")

        settings.updateMailboxes { emptyList() }
        finder.followServer(false)
        assertEquals(null, adopt(), "a mailbox the user removed does not come back")
    }

    @Test
    fun `contact learns the list and every later change but nothing is repeated`() {
        val (alice, bob) = pair()
        val t = System.currentTimeMillis()
        alice.mailboxes.maintain(t)
        assertTrue(alice.waiting().isEmpty(), "a user without a mailbox has nothing to announce")

        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t + 1)
        assertIs<Outcome.Applied>(alice.deliverTo(bob, t + 1).single())
        assertEquals(listOf(first), bob.registered["alice"])

        repeat(3) { alice.mailboxes.maintain(t + 30 * day * (it + 1)) }
        assertTrue(alice.waiting().isEmpty(), "an acknowledged list is not sent again")

        alice.phone.settings.addMailbox(second)
        val later = t + 100 * day
        alice.mailboxes.maintain(later)
        alice.deliverTo(bob, later)
        assertEquals(listOf(second, first), bob.registered["alice"])

        alice.phone.settings.updateMailboxes { emptyList() }
        alice.mailboxes.maintain(later + 1)
        alice.deliverTo(bob, later + 1)
        assertEquals(emptyList(), bob.registered["alice"])
        assertEquals(emptyList(), bob.phone.settings.mailboxes, "a contact's mailbox never becomes the user's own")
    }

    @Test
    fun `what was learned survives a restart`() {
        val (alice, bob) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        alice.deliverTo(bob, t)

        bob.registered.clear()
        bob.mailboxes = bob.service()
        bob.mailboxes.maintain(t + 1)
        assertEquals(listOf(first), bob.registered["alice"])
    }

    @Test
    fun `older message arriving late does not replace the newer one`() {
        val (alice, bob) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        val old = alice.phone.outbox.due(t, recipient = "bob").single().wire
        alice.phone.settings.updateMailboxes { listOf(Mailbox(second)) }
        alice.mailboxes.maintain(t + 1)
        val new = alice.phone.outbox.due(t + 1, recipient = "bob").map { it.wire }.first { !it.contentEquals(old) }

        bob.receiver.receive("alice", new, t + 2)
        bob.receiver.receive("alice", old, t + 3)
        assertEquals(listOf(second), bob.mailboxes.mailboxesOf("alice"))
    }

    @Test
    fun `list refused by an older app waits for its update instead of being sent again`() {
        val (alice, _) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        val sent = alice.waiting().single()
        alice.phone.outbox.onTransportResult(sent.eventId, TransportResult.Handed, t)
        alice.phone.outbox.onAck("bob", Ack(sent.eventId, Ack.Status.REJECTED, "UNKNOWN_SCHEMA"), t)

        alice.mailboxes.maintain(t + day)
        assertTrue(alice.waiting().isEmpty(), "waiting: ${alice.waiting().map { it.state }}")
        alice.mailboxes.maintain(t + 8 * day)
        assertTrue(alice.waiting().isEmpty())
        alice.phone.outbox.requeueRejectedByPeer("bob", setOf(Kinds.CONTACT_MAILBOX), t + 9 * day)
        assertEquals(1, alice.waiting().size, "the updated app gets it")
    }

    @Test
    fun `contact who paired again is told the mailbox again`() {
        val (alice, bob) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        alice.deliverTo(bob, t)
        assertTrue(alice.waiting().isEmpty())

        // Bob removed Alice and added her again: his phone knows nothing about her any more.
        alice.mailboxes.onPaired("bob", null)
        alice.mailboxes.maintain(t + 1)
        assertEquals(1, alice.waiting().size)
    }

    @Test
    fun `only the latest unsent list stays in the queue`() {
        val (alice, _) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        alice.phone.settings.addMailbox(second)
        alice.mailboxes.maintain(t + 1)
        assertEquals(1, alice.waiting().size)
    }

    @Test
    fun `mailboxes follow a signed change of key and are forgotten for another phone`() {
        val (alice, bob) = pair()
        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(first)
        alice.mailboxes.maintain(t)
        alice.deliverTo(bob, t)
        bob.phone.settings.addMailbox(second)
        bob.mailboxes.maintain(t)
        val raw = bob.phone.settings.getRaw(ContactMailboxService.KEY)

        fun after(sameApp: Boolean, own: Boolean = false) =
            Json.decodeFromString<ContactMailboxService.State>(ContactMailboxService.remap(raw, "alice", "alice2", sameApp, own)!!)
        assertEquals(listOf(first), after(sameApp = true).received["alice2"]?.mailboxes)
        assertTrue(after(sameApp = false).received.isEmpty())
        assertTrue(after(sameApp = true).sent.isEmpty(), "the new identity gets our list")
        assertEquals(null, ContactMailboxService.remap(raw, "nobody", "other", sameApp = true, own = false))
    }

    @Test
    fun `mailbox from the pairing code is used at once and a later message replaces it`() {
        val (alice, bob) = pair()
        bob.mailboxes.onPaired("alice", first)
        assertEquals(listOf(first), bob.registered["alice"])

        val t = System.currentTimeMillis()
        alice.phone.settings.addMailbox(second)
        alice.mailboxes.maintain(t)
        alice.deliverTo(bob, t)
        assertEquals(listOf(second), bob.registered["alice"])
    }

    @Test
    fun `mailboxes limited to one network are announced last and disabled ones not at all`() {
        val list = listOf(
            Mailbox(first, network = NetworkRestriction.WIFI_ONLY), Mailbox("c3".repeat(16), enabled = false), Mailbox(second),
        )
        assertEquals(listOf(second, first), ContactMailboxService.advertised(list))
    }
}
