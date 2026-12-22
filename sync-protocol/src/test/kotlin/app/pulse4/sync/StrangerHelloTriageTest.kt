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

        fun hello(to: Phone, at: Long, invite: String? = null): OutboxItem = ContactHello.message(address, pub, name, to.address, at, invite)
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
    fun `a hello from a phone with an overlong or invisible name still arrives as a request`() {
        val bob = Phone("Bob")
        // The name in the settings has no limit; the hello carries the same cut name as the pairing code.
        val long = Phone("Bartoloměj Schwarzenberg-Hohenzollernský mladší")
        val item = long.hello(bob, now)
        assertEquals("Bartoloměj Schwarzenberg-Hohenzollernský", assertIs<StrangerMessage.Hello>(triage(long.seal(bob, item.wire, item.eventId), bob)).name)

        // Only direction marks: nothing would be left of the name and the receiver refuses a hello with an empty one.
        val unnamed = Phone("\u200E\u200F")
        val blank = unnamed.hello(bob, now)
        val seen = assertIs<StrangerMessage.Hello>(triage(unnamed.seal(bob, blank.wire, blank.eventId), bob))
        assertEquals(Pairing.fingerprint(unnamed.pub), seen.name)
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
        assertEquals(StrangerMessage.Hello(alice.address, alice.pub, "Alice", sentAtMs = now), known(alice, alice.hello(bob, now)))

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
    fun `a hello written for another phone is not a hello for this one even when it is sealed for it`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val carol = Phone("Carol")
        // The envelope inside names Carol; only the outer encryption was made for Bob.
        val forCarol = alice.hello(carol, now)

        val seen = triage(alice.seal(bob, forCarol.wire, forCarol.eventId), bob)

        assertEquals(StrangerMessage.Unknown(alice.address, Kinds.CONTACT_HELLO), seen)
    }

    @Test
    fun `a hello without an end of validity or with one too far ahead cannot be replayed forever`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val payload = Wire.json.encodeToString(ContactHelloPayload(pub = alice.pub, name = "Alice"))
        fun helloExpiring(expiresAtMs: Long?) = MessageBuilder(alice.address).build(
            bob.address, Kinds.CONTACT_HELLO, ContactHello.OBJECT_TYPE, alice.address, now, payload, now, expiresAtMs = expiresAtMs,
        )
        fun seen(expiresAtMs: Long?) = helloExpiring(expiresAtMs).let { triage(alice.seal(bob, Wire.encode(it), it.envelope.eventId), bob) }

        assertIs<StrangerMessage.Unknown>(seen(null), "no end of validity")
        assertIs<StrangerMessage.Unknown>(seen(Long.MAX_VALUE), "valid forever")
        assertIs<StrangerMessage.Unknown>(seen(now + ContactHello.TTL_MS + ContactHello.MAX_CLOCK_SKEW_MS + 1))
        // The sender's clock may run ahead by up to a day.
        assertIs<StrangerMessage.Hello>(seen(now + ContactHello.TTL_MS + ContactHello.MAX_CLOCK_SKEW_MS))
        assertIs<StrangerMessage.Hello>(seen(now))
    }

    @Test
    fun `a hello returns the invitation of the code it was made from and says when it was written`() {
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val invite = Pairing.newInvite()
        val item = alice.hello(bob, now - 5_000, invite)

        val hello = assertIs<StrangerMessage.Hello>(triage(alice.seal(bob, item.wire, item.eventId), bob))

        assertEquals(invite, hello.invite)
        assertEquals(now - 5_000, hello.sentAtMs)
        // Without an invitation, or with something that is not one, the hello is still a hello.
        val plain = alice.hello(bob, now)
        assertNull(assertIs<StrangerMessage.Hello>(triage(alice.seal(bob, plain.wire, plain.eventId), bob)).invite)
        val junk = Wire.json.encodeToString(ContactHelloPayload(pub = alice.pub, name = "Alice", t = "<b>" + "x".repeat(500)))
        assertNull(ContactHello.parse(junk)?.t)
        assertEquals("Alice", ContactHello.parse(junk)?.name)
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

        assertEquals(1, outbox.resumeRecipient("peer", now + 1, resendInFlight = true))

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
    fun `saving the same contact again replaces the hello that has not left the phone yet`() {
        val store = InMemoryOutboxStore()
        val outbox = OutboxManager(store)
        val alice = Phone("Alice")
        val bob = Phone("Bob")
        val first = alice.hello(bob, now)
        val second = alice.hello(bob, now + 10)
        val other = alice.hello(Phone("Carol"), now)

        outbox.enqueueReplacing(first)
        outbox.enqueueReplacing(other)
        val result = outbox.enqueueReplacing(second)

        assertEquals(listOf(first.eventId), assertIs<EnqueueResult.Queued>(result).superseded)
        assertEquals(DeliveryState.SUPERSEDED, store.find(first.eventId)?.state)
        assertEquals(setOf(second.eventId, other.eventId), outbox.due(now + 11).map { it.eventId }.toSet())

        // A hello that already left the phone stays as it is; the new one goes out next to it.
        outbox.onTransportResult(second.eventId, TransportResult.Handed, now + 12)
        val third = alice.hello(bob, now + 20)
        assertTrue(assertIs<EnqueueResult.Queued>(outbox.enqueueReplacing(third)).superseded.isEmpty())
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, store.find(second.eventId)?.state)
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
