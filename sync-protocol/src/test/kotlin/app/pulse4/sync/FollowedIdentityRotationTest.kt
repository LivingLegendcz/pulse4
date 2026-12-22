package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * Review I-01: a contact that changed its key may repeat the notice of that change under the old identity (the answer
 * to the first copy can get lost), and gets nothing else.
 */
class FollowedIdentityRotationTest {
    private class Store(contacts: Set<String>, private val followed: Set<String>) : ReceiverStore by MemReceiverStore(contacts) {
        override fun followedIdentity(identity: String) = identity in followed
    }

    private var handled = 0
    private fun receiver(store: ReceiverStore, result: HandlerResult) = Receiver(
        "josef",
        store,
        BuiltInHandlers.all() + (Kinds.IDENTITY_ROTATE to KindHandler { _, _, _, _ -> handled++; result }),
        AckSink { _, _ -> },
        builder = MessageBuilder("josef") { "own-ack" },
    )

    private fun notice(from: String, eventId: String = "rot-1", to: String = "josef") =
        Wire.encode(MessageBuilder(from) { eventId }.build(to, Kinds.IDENTITY_ROTATE, "identity", from, 1, "{}", 5))

    private fun status(outcome: Outcome) = Wire.json.decodeFromString(Ack.serializer(), assertNotNull(outcome.ack).payload).status

    @Test
    fun `the notice of a change that was applied is answered again`() {
        val store = Store(contacts = setOf("old-bob"), followed = emptySet())
        assertIs<Outcome.Applied>(receiver(store, HandlerResult.Applied).receive("old-bob", notice("old-bob"), 10))

        // The contact now lives under its new identity; the old one only repeats what it sent.
        val after = object : ReceiverStore by store {
            override fun isVerifiedContact(identity: String) = identity == "new-bob"
            override fun followedIdentity(identity: String) = identity == "old-bob"
        }
        val again = receiver(after, HandlerResult.Rejected(RejectReason.ID_CONFLICT)).receive("old-bob", notice("old-bob"), 20)

        assertIs<Outcome.Duplicate>(again)
        assertEquals(Ack.Status.DUPLICATE, status(again))
        assertEquals(1, handled, "the repeated notice is not handled a second time")
    }

    @Test
    fun `the same change in a new message is answered as the handler decides and a refusal gets no answer`() {
        val store = Store(contacts = setOf("new-bob"), followed = setOf("old-bob"))

        val stale = receiver(store, HandlerResult.Stale).receive("old-bob", notice("old-bob", "rot-2"), 10)
        assertEquals(Ack.Status.STALE, status(assertIs<Outcome.Stale>(stale)))

        val refused = receiver(store, HandlerResult.Rejected(RejectReason.ID_CONFLICT)).receive("old-bob", notice("old-bob", "rot-3"), 20)
        assertEquals(RejectReason.ID_CONFLICT, assertIs<Outcome.Rejected>(refused).reason)
        assertNull(refused.ack, "no reply to an identity that is not a contact")
    }

    @Test
    fun `nothing but that notice is accepted from the old identity`() {
        val rx = receiver(Store(contacts = setOf("new-bob"), followed = setOf("old-bob")), HandlerResult.Applied)
        val data = MessageBuilder("old-bob") { "e1" }.build("josef", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 1, "{}", 5)
        val ack = MessageBuilder("old-bob") { "a1" }
            .build("josef", Kinds.ACK, "ack", "x", 0, Wire.json.encodeToString(Ack.serializer(), Ack("x", Ack.Status.ACCEPTED)), 5)

        for (message in listOf(data, ack)) {
            val outcome = rx.receive("old-bob", Wire.encode(message), 10)
            assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
            assertNull(outcome.ack)
        }
        assertEquals(0, handled)
    }

    @Test
    fun `a notice from an identity nobody followed is dropped as before`() {
        val rx = receiver(Store(contacts = setOf("new-bob"), followed = emptySet()), HandlerResult.Stale)

        val outcome = rx.receive("mallory", notice("mallory"), 10)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack)
        assertEquals(0, handled)
    }

    @Test
    fun `a notice addressed to somebody else is refused without an answer`() {
        val rx = receiver(Store(contacts = setOf("new-bob"), followed = setOf("old-bob")), HandlerResult.Stale)

        val outcome = rx.receive("old-bob", notice("old-bob", to = "somebody-else"), 10)

        assertEquals(RejectReason.WRONG_RECIPIENT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack)
        assertEquals(0, handled)
    }
}
