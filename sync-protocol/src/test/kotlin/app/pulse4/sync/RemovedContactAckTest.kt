package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

/** A contact that was removed still has to be able to confirm the removal requests sent to it. */
class RemovedContactAckTest {
    private class Store(private val contacts: Set<String>, private val cleaningUp: Set<String>) : ReceiverStore by MemReceiverStore(contacts) {
        override fun acceptsAckFrom(identity: String) = identity in cleaningUp
    }

    private val acks = mutableListOf<Pair<String, Ack>>()
    private fun receiver(store: ReceiverStore) =
        Receiver("josef", store, BuiltInHandlers.all(), AckSink { from, ack -> acks += from to ack }, builder = MessageBuilder("josef") { "own-ack" })

    private fun ackFrom(who: String, refEventId: String): ByteArray {
        val payload = Wire.json.encodeToString(Ack.serializer(), Ack(refEventId, Ack.Status.ACCEPTED))
        return Wire.encode(MessageBuilder(who) { "ack-$refEventId" }.build("josef", Kinds.ACK, "ack", refEventId, 0, payload, 5))
    }

    @Test
    fun `an ack from a contact that is being cleaned up reaches the outbox`() {
        val rx = receiver(Store(contacts = emptySet(), cleaningUp = setOf("bob")))

        assertIs<Outcome.AckProcessed>(rx.receive("bob", ackFrom("bob", "rm-1"), 10))

        assertEquals(listOf("bob" to Ack("rm-1", Ack.Status.ACCEPTED)), acks)
    }

    @Test
    fun `nothing but an ack is accepted from it and it gets no answer`() {
        val rx = receiver(Store(contacts = emptySet(), cleaningUp = setOf("bob")))
        val data = MessageBuilder("bob") { "e1" }.build("josef", Kinds.PROJECTION_UPSERT, "daily", "2026-10-20", 1, "{}", 5)

        val outcome = rx.receive("bob", Wire.encode(data), 10)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack)
    }

    @Test
    fun `an ack from an identity that is neither a contact nor being cleaned up is dropped`() {
        val rx = receiver(Store(contacts = emptySet(), cleaningUp = emptySet()))

        val outcome = rx.receive("mallory", ackFrom("mallory", "rm-1"), 10)

        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(outcome).reason)
        assertEquals(emptyList(), acks)
    }

    @Test
    fun `an ack addressed to somebody else is still refused`() {
        val rx = receiver(Store(contacts = emptySet(), cleaningUp = setOf("bob")))
        val payload = Wire.json.encodeToString(Ack.serializer(), Ack("rm-1", Ack.Status.ACCEPTED))
        val foreign = MessageBuilder("bob") { "a1" }.build("somebody-else", Kinds.ACK, "ack", "rm-1", 0, payload, 5)

        val outcome = rx.receive("bob", Wire.encode(foreign), 10)

        assertEquals(RejectReason.WRONG_RECIPIENT, assertIs<Outcome.Rejected>(outcome).reason)
        assertNull(outcome.ack, "no reply to an identity that is not a contact")
        assertEquals(emptyList(), acks)
    }
}
