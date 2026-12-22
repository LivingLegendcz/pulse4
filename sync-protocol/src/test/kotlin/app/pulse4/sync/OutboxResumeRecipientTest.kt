package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Odložení nedostupného příjemce (5 min) nesmí zablokovat odeslání, když se příjemce vzápětí objeví v síti:
 * objevení naplánuje odeslání a fronta pro něj musí být hned splatná.
 */
class OutboxResumeRecipientTest {
    private val josef = MessageBuilder("josef")
    private val fiveMinutes = 5L * 60_000L

    private fun OutboxManager.queue(recipient: String, objectId: String): String {
        val m = josef.build(recipient, Kinds.PROJECTION_UPSERT, "daily", objectId, 1, "{}", 0)
        val e = m.envelope
        enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, e.grantRef, Wire.encode(m), 0))
        return e.eventId
    }

    @Test
    fun aDiscoveredRecipientIsDueAgainRightAway() {
        val ob = OutboxManager(InMemoryOutboxStore())
        ob.queue("bob", "2026-12-15")
        ob.queue("bob", "2026-12-16")
        ob.queue("carol", "2026-12-16")
        val now = 10_000L

        // The pump found both offline and deferred their queues.
        ob.deferRecipient("bob", now, fiveMinutes)
        ob.deferRecipient("carol", now, fiveMinutes)
        assertTrue(ob.due(now + 1_000L).isEmpty())

        // Bob shows up on the local network a second later.
        assertEquals(2, ob.resumeRecipient("bob", now + 1_000L))

        assertEquals(listOf("bob", "bob"), ob.due(now + 1_000L).map { it.recipient })
    }

    @Test
    fun aMessageInFlightIsNotSentTwice() {
        val ob = OutboxManager(InMemoryOutboxStore())
        val inFlight = ob.queue("bob", "2026-12-16")
        val now = 10_000L
        ob.markAttempt(inFlight, now, waitMs = 30_000L)

        assertEquals(0, ob.resumeRecipient("bob", now + 1_000L))
        assertTrue(ob.due(now + 1_000L).isEmpty(), "the send in progress is not duplicated")
    }

    @Test
    fun finishedAndStoredItemsAreLeftAlone() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val stored = ob.queue("bob", "2026-12-15")
        val acked = ob.queue("bob", "2026-12-16")
        ob.onTransportResult(stored, TransportResult.StoredInPropagation, nowMs = 1_000L)
        ob.onAck("bob", Ack(acked, Ack.Status.ACCEPTED), nowMs = 1_000L)

        assertEquals(0, ob.resumeRecipient("bob", 2_000L))
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(stored)!!.state)
        assertEquals(DeliveryState.ACKED, store.find(acked)!!.state)
    }
}
