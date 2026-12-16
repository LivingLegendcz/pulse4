package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

/** Chyba neúspěšného pokusu platí jen do dalšího úspěšného předání: odeslaná ani potvrzená zpráva ji nenese dál. */
class OutboxLastErrorTest {
    private val josef = MessageBuilder("josef")

    private fun queued(ob: OutboxManager): WireMessage {
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-16", 1, "{}", 0)
        val e = m.envelope
        ob.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, e.grantRef, Wire.encode(m), 0))
        return m
    }

    @Test
    fun aHandedAttemptClearsTheErrorOfTheFailedOneBefore() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val id = queued(ob).envelope.eventId

        ob.onTransportResult(id, TransportResult.Failed("RECIPIENT_UNREACHABLE"), nowMs = 1_000L)
        assertEquals("RECIPIENT_UNREACHABLE", store.find(id)!!.lastError)

        ob.onTransportResult(id, TransportResult.Handed, nowMs = 120_000L)
        assertEquals(DeliveryState.HANDED_TO_TRANSPORT, store.find(id)!!.state)
        assertNull(store.find(id)!!.lastError)
    }

    @Test
    fun aMessageStoredAtThePropagationNodeHasNoStaleError() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val id = queued(ob).envelope.eventId

        ob.onTransportResult(id, TransportResult.Failed("TIMEOUT"), nowMs = 1_000L)
        ob.onTransportResult(id, TransportResult.StoredInPropagation, nowMs = 120_000L)
        assertNull(store.find(id)!!.lastError)
    }

    @Test
    fun anAcknowledgedMessageHasNoStaleError() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val id = queued(ob).envelope.eventId

        ob.onTransportResult(id, TransportResult.Failed("TIMEOUT"), nowMs = 1_000L)
        ob.onAck("bob", Ack(refEventId = id, status = Ack.Status.ACCEPTED), nowMs = 2_000L)

        assertEquals(DeliveryState.ACKED, store.find(id)!!.state)
        assertNull(store.find(id)!!.lastError)
    }

    @Test
    fun aFailureAfterAHandedAttemptIsStillReported() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val id = queued(ob).envelope.eventId

        ob.onTransportResult(id, TransportResult.Handed, nowMs = 1_000L)
        ob.onTransportResult(id, TransportResult.Failed("LINK_CLOSED"), nowMs = 200_000L)

        assertEquals(DeliveryState.QUEUED, store.find(id)!!.state)
        assertEquals("LINK_CLOSED", store.find(id)!!.lastError)
    }
}
