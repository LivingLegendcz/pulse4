package app.pulse4.sync

import java.security.SecureRandom
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.encodeToString
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters

/**
 * H2-01: zprávu od odesílatele mimo kontakty telefon nepřijme, ale pozdrav s klíčem ověří a nabídne ke spárování;
 * u ostatních zpráv zůstane jen nápověda, kdo se ozval. Nic z toho se nepřijme samo.
 */
class StrangerHelloTriageTest {
    private val now = 1_765_000_000_000L

    private class Phone(val name: String) {
        val x: Pair<ByteArray, ByteArray> = E2eeCrypto.generateX25519KeyPair()
        private val ed = Ed25519PrivateKeyParameters(SecureRandom())
        val edPriv: ByteArray = ed.encoded
        val pub: String = Base64.getEncoder().encodeToString(x.second + ed.generatePublicKey().encoded)
        val address: String = addressOf(pub)

        fun seal(to: Phone, wire: ByteArray, eventId: String, signWith: ByteArray = edPriv, claimedSender: String = address): String =
            E2eeCrypto.encodeEnvelope(
                E2eeCrypto.encrypt(claimedSender, to.address, wire.toString(Charsets.UTF_8), eventId, signWith, to.x.second),
            )

        fun hello(to: Phone, at: Long): OutboxItem = ContactHello.message(address, pub, name, to.address, at)
    }

    private fun triage(raw: String, at: Phone, nowMs: Long = now) =
        ContactHello.triage(raw, at.x.first, setOf(at.address), nowMs, ::addressOf)

    @Test
    fun `a hello from someone who scanned our code is verified with the key it carries`() {
        val alice = Phone("Alice Nováková")
        val bob = Phone("Bob")
        val item = alice.hello(bob, now)

        val seen = triage(alice.seal(bob, item.wire, item.eventId), bob)

        val hello = assertIs<StrangerMessage.Hello>(seen)
        assertEquals(alice.address, hello.address)
        assertEquals(alice.pub, hello.pub)
        assertEquals("Alice Nováková", hello.name)
        assertEquals(Pairing.fingerprint(alice.pub), hello.fingerprint)
        assertEquals(Kinds.CONTACT_HELLO, item.kind)
        assertEquals(now + ContactHello.TTL_MS, Wire.decode(item.wire)?.envelope?.expiresAtMs)
    }

    @Test
    fun `a hello that carries someone else's key or address is never offered for pairing`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val mallory = Phone("Mallory")

        // Mallory sends Alice's key and address, but can only sign with her own key.
        val stolenKey = alice.hello(bob, now)
        val forged = triage(mallory.seal(bob, stolenKey.wire, stolenKey.eventId, claimedSender = alice.address), bob)
        assertEquals(StrangerMessage.Unknown(alice.address, Kinds.CONTACT_HELLO), forged)

        // Mallory signs with her own key and sends it, but claims Alice's address: the address must come from the key.
        val ownKey = ContactHello.message(alice.address, mallory.pub, "Alice", bob.address, now)
        val claimed = triage(mallory.seal(bob, ownKey.wire, ownKey.eventId, claimedSender = alice.address), bob)
        assertEquals(StrangerMessage.Unknown(alice.address, Kinds.CONTACT_HELLO), claimed)
    }

    @Test
    fun `any other message from an unknown sender leaves only who tried and what`() {
        val child = Phone("Dítě")
        val parent = Phone("Rodič")
        val request = MessageBuilder(child.address).build(
            parent.address, Kinds.FAMILY_LINK_REQUEST, "family_link", "link-1", 1, """{"id":"link-1"}""", now,
        )

        val seen = triage(child.seal(parent, Wire.encode(request), request.envelope.eventId), parent)

        assertEquals(StrangerMessage.Unknown(child.address, Kinds.FAMILY_LINK_REQUEST), seen)
        val odd = MessageBuilder(child.address).build(parent.address, "x.<script>", "t", "o", 1, "{}", now)
        assertEquals(StrangerMessage.Unknown(child.address, null), triage(child.seal(parent, Wire.encode(odd), odd.envelope.eventId), parent))
    }

    @Test
    fun `an envelope for another phone, garbage or an expired hello offers nothing to accept`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val carol = Phone("Carol")
        val item = alice.hello(carol, now)

        assertNull(triage(alice.seal(carol, item.wire, item.eventId), bob), "sealed for Carol")
        assertNull(triage("""{"v":3,"iv":"AAAA","ciphertext":"AAAA"}""", bob))
        assertNull(triage("not json", bob))
        val late = alice.hello(bob, now)
        val expired = triage(alice.seal(bob, late.wire, late.eventId), bob, nowMs = now + ContactHello.TTL_MS + 1)
        assertIs<StrangerMessage.Unknown>(expired)
    }

    @Test
    fun `a hello the transport could read but the receiver refused is offered for pairing only when it is genuine`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val mallory = Phone("Mallory")
        fun known(sender: Phone, item: OutboxItem, nowMs: Long = now) =
            ContactHello.fromKnownSender(sender.address, item.wire.toString(Charsets.UTF_8), setOf(bob.address), nowMs, ::addressOf)

        // Bob's transport knows Alice's key (a key passed on by a circle admin) but Alice is not Bob's contact.
        assertEquals(StrangerMessage.Hello(alice.address, alice.pub, "Alice"), known(alice, alice.hello(bob, now)))

        // Mallory's own hello carrying Alice's key, a hello for another phone, an expired one or another kind: nothing.
        assertNull(known(mallory, ContactHello.message(mallory.address, alice.pub, "Alice", bob.address, now)))
        assertNull(known(alice, alice.hello(Phone("Carol"), now)))
        assertNull(known(alice, alice.hello(bob, now), nowMs = now + ContactHello.TTL_MS + 1))
        val request = MessageBuilder(alice.address).build(bob.address, Kinds.FAMILY_LINK_REQUEST, "family_link", "l-1", 1, "{}", now)
        assertNull(
            ContactHello.fromKnownSender(alice.address, Wire.encode(request).toString(Charsets.UTF_8), setOf(bob.address), now, ::addressOf),
        )
        assertNull(ContactHello.fromKnownSender("not-an-address", "{}", setOf(bob.address), now, ::addressOf))
    }

    @Test
    fun `a hello with a broken key or an empty name is not a valid hello`() {
        assertNull(ContactHello.parse(Wire.json.encodeToString(ContactHelloPayload(pub = "AAAA", name = "X"))))
        val pub = Phone("P").pub
        assertNull(ContactHello.parse(Wire.json.encodeToString(ContactHelloPayload(pub = pub, name = " \n\t "))))
        assertEquals("Jan Novák", ContactHello.parse(Wire.json.encodeToString(ContactHelloPayload(pub = pub, name = "Jan\nNovák")))?.name)
        assertNull(ContactHello.parse(Wire.json.encodeToString(ContactHelloPayload(v = 2, pub = pub, name = "Jan"))))
    }

    @Test
    fun `pairing makes the queue retry the new contact at once and leaves other recipients waiting`() {
        val outbox = OutboxManager(InMemoryOutboxStore())
        val builder = MessageBuilder("me")
        listOf("peer", "other").forEach { r ->
            val m = builder.build(r, Kinds.FAMILY_LINK_REQUEST, "family_link", "l-$r", 1, "{}", now)
            outbox.enqueue(OutboxItem(m.envelope.eventId, r, m.envelope.kind, "family_link", "l-$r", 1, null, Wire.encode(m), now))
        }
        outbox.due(now).forEach { outbox.markAttempt(it.eventId, now, waitMs = 6 * 3_600_000L) }
        assertTrue(outbox.due(now + 1).isEmpty(), "precondition: both wait for the next backoff slot")

        assertEquals(1, outbox.resetBackoffFor("peer", now + 1))

        assertEquals(listOf("peer"), outbox.due(now + 1).map { it.recipient })
    }

    @Test
    fun `what lies on the mailbox for a peer who just paired us is deposited again from scratch`() {
        val outbox = OutboxManager(InMemoryOutboxStore())
        val builder = MessageBuilder("me")
        listOf("peer", "other").forEach { r ->
            val m = builder.build(r, Kinds.FAMILY_LINK_REQUEST, "family_link", "l-$r", 1, "{}", now)
            outbox.enqueue(OutboxItem(m.envelope.eventId, r, m.envelope.kind, "family_link", "l-$r", 1, null, Wire.encode(m), now))
        }
        outbox.due(now).forEach { outbox.onTransportResult(it.eventId, TransportResult.StoredInPropagation, now) }
        assertTrue(outbox.due(now + 1).isEmpty(), "precondition: stored items are not deposited again on their own")

        val rebuilt = mutableListOf<String>()
        assertEquals(1, outbox.redepositStored(now + 1, "peer") { rebuilt += it.recipient })

        // The peer deleted the old copy while it did not know us; the node would refuse the very same deposit again,
        // so the transport is told to drop the prepared deposit and seal the message anew.
        assertEquals(listOf("peer"), rebuilt)
        assertEquals(listOf("peer"), outbox.due(now + 1).map { it.recipient })
    }

    @Test
    fun `a hello nobody picked up leaves the queue after the control message lifetime`() {
        val store = InMemoryOutboxStore()
        val outbox = OutboxManager(store)
        val item = Phone("Alice").hello(Phone("Bob"), now)
        outbox.enqueue(item)
        val later = now + ProtocolLimits().controlTtlMs + 1

        assertTrue(outbox.expireStale(later).isEmpty(), "an expired hello asks for no snapshot")

        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, store.find(item.eventId)?.state)
        assertEquals(OutboxManager.CONTROL_TTL_EXPIRED, store.find(item.eventId)?.lastError)
        assertTrue(outbox.due(later).isEmpty())
    }

    private companion object {
        fun addressOf(pub: String): String = Wire.sha256Hex(Base64.getDecoder().decode(pub)).take(32)
    }
}
