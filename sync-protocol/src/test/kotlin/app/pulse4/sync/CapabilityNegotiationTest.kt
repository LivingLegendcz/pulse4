package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * I-09: kontakty si vyměňují podporované druhy zpráv. Zpráva, kterou starší verze příjemce odmítla jako neznámý
 * druh, se dřív už nikdy nedoručila (A-05 ji odložila natrvalo); teď odejde, jakmile příjemce aplikaci aktualizuje.
 */
class CapabilityNegotiationTest {
    private val newKind = "guardian.age.majority"
    private var now = 1_800_000_000_000L

    // Id událostí jedinečná napříč telefony i jejich „aktualizovanými“ instancemi (v aplikaci UUID).
    private var seq = 0

    /** Jeden telefon: příjemce, fronta a evidence schopností jako v aplikaci. [kinds] = druhy navíc proti základu. */
    private inner class Phone(val id: String, contacts: Set<String>, kinds: Set<String>, val exchangesCapabilities: Boolean = true) {
        val outbox = OutboxManager(InMemoryOutboxStore())
        var bookJson: String? = null
        val book = PeerCapabilityBook({ bookJson }, { bookJson = it })
        val received = mutableListOf<String>()
        private val builder = MessageBuilder(id) { "$id-${++seq}" }
        private val handlers: Map<String, KindHandler> = buildMap {
            putAll(BuiltInHandlers.all())
            kinds.forEach { kind -> put(kind, KindHandler { _, _, _, _ -> HandlerResult.Applied.also { received += kind } }) }
            if (exchangesCapabilities) {
                put(Kinds.CAPABILITIES, CapabilityExchange.handler(book, { own }) { peer, supported, nowMs -> outbox.requeueRejectedByPeer(peer, supported, nowMs) })
            }
        }
        val own: PeerCapabilities get() = CapabilityExchange.own(handlers.keys)
        val receiver = Receiver(
            id, MemReceiverStore(contacts), handlers,
            AckSink { from, ack ->
                outbox.onAck(from, ack, now)
                if (exchangesCapabilities) book.onAck(from, ack, outbox.find(ack.refEventId))
            },
            builder = MessageBuilder(id) { "$id-ack-${++seq}" },
        )

        fun advertise(contacts: Collection<String>): Int {
            val targets = if (exchangesCapabilities) book.toAdvertise(contacts, own) else emptyList()
            if (targets.isEmpty()) return 0
            val version = book.nextOwnVersion(now)
            return targets.count { (peer, seen) ->
                outbox.enqueue(CapabilityExchange.outboxItem(builder, peer, own, seen, now, version)) is EnqueueResult.Queued
            }
        }

        fun send(to: String, kind: String, grantId: String? = null, createdAtMs: Long = now): String {
            val msg = builder.build(to, kind, "x", "o-$seq", now, """{"v":1}""", createdAtMs)
            outbox.enqueue(OutboxItem(msg.envelope.eventId, to, kind, "x", msg.envelope.objectId, now, grantId, Wire.encode(msg), createdAtMs))
            return msg.envelope.eventId
        }

        fun state(eventId: String) = outbox.find(eventId)?.state
    }

    /** Doručí všechno splatné mezi [a] a [b] (včetně potvrzení) a vrátí počet doručených zpráv se schopnostmi. */
    private fun deliver(a: Phone, b: Phone): Int {
        var capabilityMessages = 0
        repeat(4) {
            for ((from, to) in listOf(a to b, b to a)) {
                for (item in from.outbox.due(now, recipient = to.id)) {
                    from.outbox.onTransportResult(item.eventId, TransportResult.Handed, now)
                    if (item.kind == Kinds.CAPABILITIES) capabilityMessages++
                    val ack = to.receiver.receive(from.id, item.wire, now).ack ?: continue
                    from.receiver.receive(to.id, Wire.encode(ack), now)
                }
            }
            now += 1_000
        }
        return capabilityMessages
    }

    /** Několik kol „oznam schopnosti, doruč“ na obou stranách; vrací počet doručených zpráv se schopnostmi. */
    private fun sync(a: Phone, b: Phone): Int {
        var messages = 0
        repeat(3) {
            a.advertise(listOf(b.id))
            b.advertise(listOf(a.id))
            messages += deliver(a, b)
        }
        return messages
    }

    @Test
    fun `a new contact gets the capabilities once and answers with its own`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val bob = Phone("bob", setOf("alice"), setOf(newKind))
        alice.advertise(listOf("bob"))
        var messages = deliver(alice, bob)
        bob.advertise(listOf("alice"))
        messages += deliver(alice, bob)
        assertEquals(2, messages, "one message each way")
        assertEquals(true, alice.book.supports("bob", newKind))
        assertEquals(true, bob.book.supports("alice", newKind))
        assertEquals(false, alice.book.supports("bob", "kind.from.the.future"))
        // Další kola už nic neposílají.
        assertEquals(0, sync(alice, bob))
    }

    @Test
    fun `capabilities sent by both sides at once settle after at most one extra message`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val bob = Phone("bob", setOf("alice"), emptySet())
        val messages = sync(alice, bob)
        assertTrue(messages in 2..3, "messages: $messages")
        assertEquals(false, alice.book.supports("bob", newKind))
        assertEquals(true, bob.book.supports("alice", newKind))
        assertEquals(0, sync(alice, bob))
    }

    @Test
    fun `a message an older version rejected as unknown leaves once the recipient upgrades`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val oldBob = Phone("bob", setOf("alice"), emptySet(), exchangesCapabilities = false)
        alice.advertise(listOf("bob"))
        val waiting = alice.send("bob", newKind)
        deliver(alice, oldBob)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(waiting))
        assertTrue(alice.book.isLegacy("bob"))
        // Starší verzi se schopnosti znovu neposílají, dokud se nezmění vlastní.
        assertEquals(0, alice.advertise(listOf("bob")))

        // Bob si po deseti dnech aplikaci aktualizuje a ozve se se svými schopnostmi: odložená zpráva odejde.
        now += 10L * 24 * 3600 * 1000
        val newBob = Phone("bob", setOf("alice"), setOf(newKind))
        newBob.advertise(listOf("alice"))
        deliver(alice, newBob)
        assertEquals(DeliveryState.ACKED, alice.state(waiting))
        assertEquals(listOf(newKind), newBob.received)
        assertFalse(alice.book.isLegacy("bob"))
        // Bob neuvedl Aliciny schopnosti jako známé: Alice mu je pošle znovu.
        assertEquals(1, alice.advertise(listOf("bob")))
        deliver(alice, newBob)
        assertEquals(true, newBob.book.supports("alice", newKind))
        assertEquals(0, sync(alice, newBob))
    }

    @Test
    fun `a kind the recipient did not announce is not sent and leaves after the recipient's upgrade`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val bob = Phone("bob", setOf("alice"), emptySet())
        bob.advertise(listOf("alice"))
        deliver(alice, bob)
        assertEquals(false, alice.book.supports("bob", newKind))

        val waiting = alice.send("bob", newKind)
        assertEquals(1, alice.outbox.parkUnsupported(now) { r, k -> alice.book.supports(r, k) })
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(waiting))
        assertEquals(RejectReason.UNKNOWN_SCHEMA.name, alice.outbox.find(waiting)?.lastError)
        assertTrue(alice.outbox.due(now, recipient = "bob").none { it.eventId == waiting }, "not sent at all")

        val upgradedBob = Phone("bob", setOf("alice"), setOf(newKind))
        upgradedBob.bookJson = bob.bookJson
        upgradedBob.advertise(listOf("alice"))
        deliver(alice, upgradedBob)
        assertEquals(DeliveryState.ACKED, alice.state(waiting))
        assertEquals(listOf(newKind), upgradedBob.received)
    }

    @Test
    fun `a revoked grant or a removed contact cancels what waits for the recipient's update`() {
        val alice = Phone("alice", setOf("bob", "carol"), setOf(newKind))
        val oldBob = Phone("bob", setOf("alice"), emptySet(), exchangesCapabilities = false)
        val ofGrant = alice.send("bob", newKind, grantId = "g1")
        val forBob = alice.send("bob", newKind)
        deliver(alice, oldBob)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(ofGrant))

        alice.outbox.cancelForGrant("g1")
        assertEquals(DeliveryState.CANCELLED, alice.state(ofGrant))
        alice.outbox.cancelForRecipient("bob")
        assertEquals(DeliveryState.CANCELLED, alice.state(forBob))
        // Ani pozdější aktualizace u Boba už zrušené zprávy neposílá.
        assertEquals(0, alice.outbox.requeueRejectedByPeer("bob", setOf(newKind), now))
    }

    @Test
    fun `a message older than a propagation node would keep it is not requeued and other rejections stay final`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val oldBob = Phone("bob", setOf("alice"), emptySet(), exchangesCapabilities = false)
        val old = alice.send("bob", newKind, createdAtMs = now - OutboxManager.PEER_UPGRADE_WAIT_MS - 1)
        deliver(alice, oldBob)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(old))
        assertEquals(0, alice.outbox.requeueRejectedByPeer("bob", setOf(newKind), now))

        // Neplatný obsah se aktualizací příjemce nespraví: zůstává odmítnutý.
        val invalid = alice.send("bob", Kinds.PROJECTION_UPSERT)
        deliver(alice, oldBob)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(invalid))
        assertEquals(RejectReason.INVALID_PAYLOAD.name, alice.outbox.find(invalid)?.lastError)
        assertEquals(0, alice.outbox.requeueRejectedByPeer("bob", setOf(Kinds.PROJECTION_UPSERT), now))
    }

    @Test
    fun `invalid capabilities are refused and an older announcement does not overwrite a newer one`() {
        val book = PeerCapabilityBook({ null }, {})
        val handler = CapabilityExchange.handler(book, { CapabilityExchange.own(emptySet()) }) { _, _, _ -> }
        val env = { version: Long -> MessageBuilder("bob").build("alice", Kinds.CAPABILITIES, "capabilities", "self", version, "", now).envelope }
        val tooMany = Wire.json.encodeToString(PeerCapabilities.serializer(), PeerCapabilities(1, List(CapabilityExchange.MAX_KINDS + 1) { "k$it" }))
        assertIs<HandlerResult.Rejected>(handler.handle(env(1), tooMany, MemReceiverStore(setOf("bob")), now))
        assertIs<HandlerResult.Rejected>(handler.handle(env(1), "not json", MemReceiverStore(setOf("bob")), now))

        var json: String? = null
        val stored = PeerCapabilityBook({ json }, { json = it })
        val own = CapabilityExchange.own(emptySet())
        assertTrue(stored.onReceived("bob", PeerCapabilities(1, listOf("a", "b")), 20, own, now))
        assertFalse(stored.onReceived("bob", PeerCapabilities(1, listOf("a")), 10, own, now))
        assertEquals(true, stored.supports("bob", "b"))
        assertNull(stored.supports("carol", "b"), "unknown until carol announces")
    }

    @Test
    fun `a rejection that arrives after the recipient's update still lets the message through`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val oldBob = Phone("bob", setOf("alice"), emptySet(), exchangesCapabilities = false)
        // Zpráva doletí ke staré verzi, ta ji odmítne, ale odmítnutí se zdrží na cestě (leží na uzlu).
        val waiting = alice.send("bob", newKind)
        val item = alice.outbox.due(now, recipient = "bob").single()
        alice.outbox.onTransportResult(item.eventId, TransportResult.Handed, now)
        val lateRejection = checkNotNull(oldBob.receiver.receive("alice", item.wire, now).ack)

        // Bob mezitím aktualizuje a oznámí schopnosti: v tu chvíli Alice na odpověď ještě čeká.
        val newBob = Phone("bob", setOf("alice"), setOf(newKind))
        newBob.advertise(listOf("alice"))
        deliver(alice, newBob)
        assertEquals(true, alice.book.supports("bob", newKind))
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, alice.state(waiting))

        // Teprve teď dorazí odmítnutí od staré verze. Dřív zpráva zůstala odmítnutá, dokud ji fronta po měsíci nesmazala.
        alice.receiver.receive("bob", Wire.encode(lateRejection), now)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(waiting))
        sync(alice, newBob)
        assertEquals(DeliveryState.ACKED, alice.state(waiting))
        assertEquals(listOf(newKind), newBob.received)
        assertEquals(0, sync(alice, newBob), "and the exchange settles again")
    }

    @Test
    fun `a contact that went back to a version without the exchange is recognised and nothing loops`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        val bob = Phone("bob", setOf("alice"), setOf(newKind))
        sync(alice, bob)
        assertEquals(true, alice.book.supports("bob", newKind))

        // Bob přeinstaluje starší verzi, která výměnu schopností nezná: sám nic neoznámí.
        val oldBob = Phone("bob", setOf("alice"), emptySet(), exchangesCapabilities = false)
        val first = alice.send("bob", newKind)
        deliver(alice, oldBob)
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(first))
        assertNull(alice.book.supports("bob", newKind), "the announcement no longer holds")

        // Alice se zeptá jednou; starší verze zprávu se schopnostmi odmítne a tím je jasno.
        assertEquals(1, alice.advertise(listOf("bob")))
        deliver(alice, oldBob)
        assertTrue(alice.book.isLegacy("bob"))
        assertEquals(0, alice.advertise(listOf("bob")))
        assertEquals(PeerCapabilityBook.Summary(announced = 0, legacy = 1, unknown = 0), alice.book.summary(listOf("bob")))

        // Zpráva čeká na Bobovu aktualizaci a po ní odejde.
        val newBob = Phone("bob", setOf("alice"), setOf(newKind))
        newBob.advertise(listOf("alice"))
        deliver(alice, newBob)
        assertEquals(DeliveryState.ACKED, alice.state(first))
    }

    @Test
    fun `capabilities refused for another reason are not sent again at every sync`() {
        val alice = Phone("alice", setOf("bob"), setOf(newKind))
        assertEquals(1, alice.advertise(listOf("bob")))
        val item = alice.outbox.due(now, recipient = "bob").single()
        alice.outbox.onTransportResult(item.eventId, TransportResult.Handed, now)
        // Verze, která zprávu zná, ale její obsah neuzná (například má nižší limit počtu druhů).
        val refusal = Ack(item.eventId, Ack.Status.REJECTED, RejectReason.INVALID_PAYLOAD.name)
        alice.outbox.onAck("bob", refusal, now)
        alice.book.onAck("bob", refusal, alice.outbox.find(item.eventId))
        assertEquals(DeliveryState.REJECTED_BY_PEER, alice.state(item.eventId))

        assertEquals(0, alice.advertise(listOf("bob")), "the same capabilities must not go out with every sync")
        assertFalse(alice.book.isLegacy("bob"))
    }

    @Test
    fun `a phone whose clock was moved back still gets its new capabilities through`() {
        val alice = Phone("alice", setOf("bob"), emptySet())
        val bob = Phone("bob", setOf("alice"), emptySet())
        sync(alice, bob)
        assertEquals(false, bob.book.supports("alice", newKind))

        // Alice měla hodiny o den napřed. Opraví je a aktualizuje aplikaci (evidence v telefonu zůstává).
        now -= 24L * 3600 * 1000
        val updated = Phone("alice", setOf("bob"), setOf(newKind))
        updated.bookJson = alice.bookJson
        assertEquals(1, updated.advertise(listOf("bob")))
        deliver(updated, bob)
        assertEquals(true, bob.book.supports("alice", newKind), "the new announcement is not dropped as outdated")
    }

    @Test
    fun `a stored version from a clock far ahead does not block later announcements`() {
        var json: String? = null
        val book = PeerCapabilityBook({ json }, { json = it })
        val own = CapabilityExchange.own(emptySet())
        val farAhead = now + 400L * 24 * 3600 * 1000
        assertTrue(book.onReceived("bob", PeerCapabilities(1, listOf("a")), farAhead, own, now))
        // Bob si hodiny opravil a aplikaci nainstaloval znovu: jeho další oznámení má „starší“ verzi.
        assertTrue(book.onReceived("bob", PeerCapabilities(1, listOf("a", "b")), now + 1_000, own, now + 1_000))
        assertEquals(true, book.supports("bob", "b"))
        // Běžné pořadí platí dál: starší oznámení novější nepřepíše.
        assertFalse(book.onReceived("bob", PeerCapabilities(1, listOf("a")), now, own, now + 2_000))
        assertEquals(true, book.supports("bob", "b"))
    }

    @Test
    fun `the same announcement processed twice still returns waiting messages to the queue`() {
        var json: String? = null
        val book = PeerCapabilityBook({ json }, { json = it })
        val requeued = mutableListOf<Set<String>>()
        val handler = CapabilityExchange.handler(book, { CapabilityExchange.own(emptySet()) }) { _, kinds, _ -> requeued += kinds }
        val payload = Wire.json.encodeToString(PeerCapabilities.serializer(), PeerCapabilities(1, listOf("a", "b")))
        val env = MessageBuilder("bob").build("alice", Kinds.CAPABILITIES, "capabilities", "self", 20, payload, now).envelope
        val store = MemReceiverStore(setOf("bob"))
        assertEquals(HandlerResult.Applied, handler.handle(env, payload, store, now))
        // Transakce příjmu selhala až po zápisu evidence (aplikace ji drží i v paměti) a zpráva přišla znovu.
        assertEquals(HandlerResult.Applied, handler.handle(env, payload, store, now))
        assertEquals(listOf(setOf("a", "b"), setOf("a", "b")), requeued)
        // Jiný obsah pod stejnou verzí platný není.
        val other = Wire.json.encodeToString(PeerCapabilities.serializer(), PeerCapabilities(1, listOf("a")))
        assertEquals(HandlerResult.Stale, handler.handle(env, other, store, now))
    }

    @Test
    fun `unacknowledged capabilities expire like control messages`() {
        val alice = Phone("alice", setOf("bob"), emptySet())
        alice.advertise(listOf("bob"))
        val item = alice.outbox.due(now).single()
        now += ProtocolLimits().controlTtlMs + 1
        alice.outbox.expireStale(now)
        assertEquals(DeliveryState.EXPIRED_NEEDS_SNAPSHOT, alice.state(item.eventId))
    }
}
