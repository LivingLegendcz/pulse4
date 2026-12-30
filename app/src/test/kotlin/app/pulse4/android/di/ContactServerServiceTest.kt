package app.pulse4.android.di

import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.di.ContactServerService.Status
import app.pulse4.android.reticulum.SideServer
import app.pulse4.sync.AckSink
import app.pulse4.sync.Kinds
import app.pulse4.sync.Receiver
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Phones agreeing on a relay server for one contact, over real databases, outbox and receiver. */
class ContactServerServiceTest {
    private val phones = SharePhones()
    private val old = "old.example.org:4242"
    private val new = "new.example.org:4965"
    private val t = System.currentTimeMillis()

    @AfterTest
    fun tearDown() = phones.close()

    private fun address(key: String) = assertNotNull(RelayAddress.parse(key))

    /** [reach] = servers this phone gets through to; a test message sent over one lands in [air]. */
    private inner class Side(val phone: SharePhone, var reach: Set<String> = setOf(old, new)) {
        var plan = emptyList<SideServer>()
        val air = ArrayList<Triple<String, String, ByteArray>>()
        val servers = ContactServerService(
            { phone.db }, phone.settings, phone.outbox, { phone.self }, { plan = it },
            { server, contact, wire, _ -> (server in reach).also { if (it) air += Triple(server, contact, wire) } },
        )
        private val receiver = Receiver(phone.self, RoomReceiverStore(phone.db), servers.handlers(), AckSink { from, ack -> phone.outbox.onAck(from, ack) })

        fun main(key: String, keepOld: Boolean = true) {
            if (!keepOld) phone.settings.updateRelayServers { emptyList() }
            address(key).let { phone.settings.addRelayServer(it.host, it.port) }
            servers.maintain(t)
        }

        fun take(from: Side, wire: ByteArray, nowMs: Long) {
            receiver.receive(from.phone.self, wire, nowMs)
            servers.afterReceive(nowMs)
        }

        fun mail(other: Side, nowMs: Long) = phone.outbox.due(nowMs, recipient = other.phone.self).forEach { item ->
            phone.outbox.onTransportResult(item.eventId, TransportResult.Handed, nowMs)
            other.take(this, item.wire, nowMs)
        }

        /** Sends the tests that are due; the other phone gets those over a server it reaches too. */
        fun test(other: Side, nowMs: Long) {
            servers.sendTests(nowMs)
            val sent = air.toList().also { air.clear() }
            sent.filter { (server, to) -> to == other.phone.self && server in other.reach }.forEach { other.take(this, it.third, nowMs) }
        }

        fun talk(other: Side) = servers.state.value.talks[other.phone.self]?.status
        fun server(other: Side) = servers.serverOf(other.phone.self)
        fun routed() = plan.associate { it.server.key to it.routed }
    }

    private fun side(name: String, vararg contacts: String) = Side(phones.phone(name, *contacts)).apply { main(old) }

    @Test
    fun `a new main server keeps every contact where they were and only the one who agrees moves`() {
        val (alice, bob, carol) = listOf(side("alice", "bob", "carol"), side("bob", "alice"), side("carol", "alice"))
        alice.main(new)
        assertEquals(mapOf(old to setOf("bob", "carol")), alice.routed(), "nobody is left behind by the change")
        assertEquals(old, alice.server(bob))

        alice.servers.offer(listOf("bob"), address(new), nowMs = t + 1)
        alice.mail(bob, t + 1)
        assertEquals(Status.INCOMING, bob.talk(alice))
        assertTrue(bob.plan.isEmpty(), "nothing connects to an offered server before the person agrees")

        bob.servers.accept("alice", t + 2)
        assertEquals(mapOf(new to emptySet()), bob.routed(), "listening there, still sending the old way")
        bob.mail(alice, t + 2)
        assertEquals(Status.TESTING, alice.talk(bob))

        repeat(3) { alice.test(bob, t + 3 + it); bob.test(alice, t + 3 + it) }
        assertEquals(listOf(new, new), listOf(alice.server(bob), bob.server(alice)))
        assertEquals(listOf(null, null), listOf(alice.talk(bob), bob.talk(alice)))
        assertEquals(old, alice.server(carol))
        assertEquals(mapOf(new to setOf("alice")), bob.routed())
        assertTrue(alice.servers.state.value.replies.isEmpty() && bob.servers.state.value.replies.isEmpty(), "nothing goes back and forth")
        alice.servers.sendTests(t + 3_600_000)
        assertTrue(alice.air.isEmpty())
    }

    @Test
    fun `data keep going the old way until a test really comes through and the attempt ends by itself`() {
        val (alice, bob) = side("alice", "bob") to side("bob", "alice")
        bob.reach = setOf(old)
        alice.servers.offer(listOf("bob"), address(new), nowMs = t)
        alice.mail(bob, t)
        bob.servers.accept("alice", t)
        bob.mail(alice, t)
        val hour = 3_600_000L
        var sent = 0
        for (h in 0..167) {
            alice.servers.sendTests(t + h * hour)
            sent += alice.air.size.also { alice.air.clear() }
        }
        assertTrue(sent in 5..40, "tests to an unreachable phone get rarer: $sent")
        assertEquals(old, alice.server(bob))

        val late = t + ContactServerService.GIVE_UP_MS
        alice.servers.maintain(late)
        assertEquals(Status.FAILED, alice.talk(bob))
        assertTrue(alice.plan.isEmpty(), "the server is not visited any more")
        alice.mail(bob, late)
        assertEquals(Status.DECLINED, bob.talk(alice))
        assertEquals(old, bob.server(alice))
    }

    @Test
    fun `a lost confirmation is asked for again and the old server is listened to until both moved`() {
        val (alice, bob) = side("alice", "bob") to side("bob", "alice")
        // Bob's main server is the third one, so the old one is only agreed with Alice.
        bob.main("third.example.org:4242")
        alice.servers.offer(listOf("bob"), address(new), nowMs = t)
        alice.mail(bob, t)
        bob.servers.accept("alice", t)
        bob.mail(alice, t)
        alice.test(bob, t)
        bob.test(alice, t) // Alice is done
        alice.servers.sendTests(t)
        alice.air.clear() // her confirmation is lost
        assertEquals(new to old, alice.server(bob) to bob.server(alice))
        assertEquals(setOf(old, new), bob.routed().keys)

        val later = t + ContactServerService.TEST_MIN_PAUSE_MS
        bob.test(alice, later)
        alice.test(bob, later)
        assertEquals(new, bob.server(alice))
        assertEquals(setOf(old, new), bob.routed().keys)
        bob.servers.maintain(later + ContactServerService.GIVE_UP_MS)
        assertEquals(setOf(new), bob.routed().keys)
    }

    @Test
    fun `declining and offers of the same server need no further question`() {
        val (alice, bob) = side("alice", "bob") to side("bob", "alice")
        alice.servers.offer(listOf("bob"), address(new), nowMs = t)
        alice.mail(bob, t)
        bob.servers.dismiss("alice", t)
        bob.mail(alice, t)
        assertEquals(Status.DECLINED to null, alice.talk(bob) to bob.talk(alice))

        alice.servers.offer(listOf("bob"), address(new), nowMs = t + 1)
        bob.servers.offer(listOf("alice"), address(new), nowMs = t + 2)
        alice.mail(bob, t + 3)
        bob.mail(alice, t + 3)
        assertEquals(Status.TESTING to Status.TESTING, alice.talk(bob) to bob.talk(alice))
        repeat(2) { alice.test(bob, t + 4 + it); bob.test(alice, t + 4 + it) }
        assertEquals(new to new, alice.server(bob) to bob.server(alice))
    }

    @Test
    fun `removing the old main server moves its contacts to the new one and a contact can always return to main`() {
        val alice = side("alice", "bob", "carol")
        alice.servers.useWith("carol", address(new))
        assertEquals(mapOf(new to setOf("carol")), alice.routed())
        assertEquals(setOf("carol"), alice.servers.contactsOn(new))
        alice.main("third.example.org:4242", keepOld = false)
        assertEquals("third.example.org:4242", alice.servers.serverOf("bob"))
        assertEquals(new, alice.servers.serverOf("carol"))
        alice.servers.useMain("carol")
        assertTrue(alice.plan.isEmpty())
    }

    @Test
    fun `the number of servers is limited and wrong offers are refused`() {
        val (alice, bob) = side("alice", "bob", "c1", "c2", "c3", "c4") to side("bob", "alice")
        for (n in 1..ContactServerService.MAX_SIDE_SERVERS) {
            assertTrue(alice.servers.hasRoomFor(address("s$n.example.org:1")))
            alice.servers.useWith("c$n", address("s$n.example.org:1"))
        }
        assertFalse(alice.servers.hasRoomFor(address(new)))
        assertTrue(alice.servers.hasRoomFor(address("s1.example.org:1")) && alice.servers.hasRoomFor(address(old)))

        alice.servers.offer(listOf("bob"), address("192.168.1.5:4242"), nowMs = t)
        alice.mail(bob, t)
        assertNull(bob.talk(alice), "an address that works only at the sender's home is not offered")
        assertTrue(bob.phone.db.outbox().openRows().none { it.kind == Kinds.CONTACT_SERVER })
    }

    @Test
    fun `an agreed server follows the contact to a new identity`() {
        val alice = side("alice", "bob")
        alice.servers.useWith("bob", address(new))
        val raw = alice.phone.settings.getRaw(ContactServerService.KEY)
        val moved = assertNotNull(ContactServerService.remap(raw, "bob", "bob2", own = false))
        val state = Wire.json.decodeFromString<ContactServerService.State>(moved)
        assertEquals(mapOf("bob2" to new), state.routes.mapValues { it.value.server })
        assertNull(ContactServerService.remap(raw, "nobody", "other", own = false))
    }
}
