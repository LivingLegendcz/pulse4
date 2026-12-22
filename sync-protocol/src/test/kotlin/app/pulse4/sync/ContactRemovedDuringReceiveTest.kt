package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 2026-12 (32, 42): the receiver looked the sender up before its transaction, so a contact that was deleted
 * in between still got its message stored. The lookup is repeated inside the transaction, where the deletion (one
 * transaction of its own) can no longer interleave.
 */
class ContactRemovedDuringReceiveTest {
    /** A store in which the contact disappears after the first lookup and before the receive transaction starts. */
    private class RacingStore(
        private val inner: MemReceiverStore,
        private val cleaningUp: () -> Set<String> = { emptySet() },
    ) : ReceiverStore by inner {
        val removed = HashSet<String>()
        var beforeTransaction: () -> Unit = {}

        override fun isVerifiedContact(identity: String) = identity !in removed && inner.isVerifiedContact(identity)
        override fun acceptsAckFrom(identity: String) = identity in cleaningUp()
        override fun <T> inTransaction(block: () -> T): T {
            beforeTransaction()
            return inner.inTransaction(block)
        }
    }

    private val acks = mutableListOf<Pair<String, Ack>>()
    private val handled = mutableListOf<String>()
    private val request = KindHandler { env, _, _, _ ->
        handled += env.eventId
        HandlerResult.Applied
    }

    private fun receiver(store: ReceiverStore) = Receiver(
        "josef", store, BuiltInHandlers.all() + (Kinds.FAMILY_LINK_REQUEST to request),
        AckSink { from, ack -> acks += from to ack }, builder = MessageBuilder("josef") { "own-ack" },
    )

    private fun upsert(id: String) =
        MessageBuilder("bob") { id }.build("josef", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 1, """{"d":1}""", 5)

    private fun ackFrom(who: String, refEventId: String): ByteArray {
        val payload = Wire.json.encodeToString(Ack.serializer(), Ack(refEventId, Ack.Status.ACCEPTED))
        return Wire.encode(MessageBuilder(who) { "ack-$refEventId" }.build("josef", Kinds.ACK, "ack", refEventId, 0, payload, 5))
    }

    @Test
    fun `data of a contact deleted while its message was being received is not stored`() {
        val mem = MemReceiverStore(setOf("bob"))
        val store = RacingStore(mem)
        store.beforeTransaction = { store.removed += "bob" }
        val msg = upsert("e1")

        val outcome = receiver(store).receive("bob", Wire.encode(msg), 10)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack, "an identity that is no longer a contact gets no answer")
        assertTrue(mem.objects.isEmpty(), "stored after the contact was deleted: ${mem.objects}")
        assertTrue(mem.receipts.isEmpty(), "a receipt was written for a message that was not applied: ${mem.receipts}")
    }

    @Test
    fun `a request of a contact deleted in between does not reach its handler`() {
        val mem = MemReceiverStore(setOf("bob"))
        val store = RacingStore(mem)
        store.beforeTransaction = { store.removed += "bob" }
        val link = MessageBuilder("bob") { "l1" }.build("josef", Kinds.FAMILY_LINK_REQUEST, "family_link", "link-1", 1, "{}", 5)

        val outcome = receiver(store).receive("bob", Wire.encode(link), 10)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertTrue(handled.isEmpty(), "the handler ran for a deleted contact: $handled")
    }

    @Test
    fun `a duplicate from a contact deleted in between is not confirmed either`() {
        val mem = MemReceiverStore(setOf("bob"))
        val store = RacingStore(mem)
        val msg = upsert("e1")
        assertIs<Outcome.Applied>(receiver(store).receive("bob", Wire.encode(msg), 10))
        store.beforeTransaction = { store.removed += "bob" }

        val outcome = receiver(store).receive("bob", Wire.encode(msg), 11)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack)
    }

    @Test
    fun `an ack of a contact deleted in between is taken only while the clean-up waits for it`() {
        // Deleted with nothing left to deliver: the acknowledgement has nothing to confirm and is dropped.
        val plain = RacingStore(MemReceiverStore(setOf("bob")))
        plain.beforeTransaction = { plain.removed += "bob" }
        val dropped = receiver(plain).receive("bob", ackFrom("bob", "rm-1"), 10)
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(dropped).reason)
        assertTrue(acks.isEmpty(), "the outbox was told about an ack of a deleted contact: $acks")

        // Deleted with removal requests still on the way: the same transaction that deleted it marked the clean-up.
        val cleaning = HashSet<String>()
        val kept = RacingStore(MemReceiverStore(setOf("bob")), cleaningUp = { cleaning })
        kept.beforeTransaction = {
            kept.removed += "bob"
            cleaning += "bob"
        }
        assertIs<Outcome.AckProcessed>(receiver(kept).receive("bob", ackFrom("bob", "rm-2"), 10))
        assertEquals(listOf("bob" to Ack("rm-2", Ack.Status.ACCEPTED)), acks)
    }

    @Test
    fun `a contact that stays a contact is received as before, with one transaction`() {
        val mem = MemReceiverStore(setOf("bob"))
        val outcome = receiver(RacingStore(mem)).receive("bob", Wire.encode(upsert("e1")), 10)

        assertIs<Outcome.Applied>(outcome)
        assertEquals(1, mem.transactions)
        assertEquals(1, mem.objects.size)
    }
}
