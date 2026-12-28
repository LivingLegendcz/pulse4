package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** R4-8: FAILED(REJECTED_BY_NODE / TOO_LARGE) is terminal in the outbox, not an endless retry loop. */
class OutboxPermanentFailureTest {
    private val josef = MessageBuilder("josef")

    private fun item(m: WireMessage, at: Long = 0) =
        OutboxItem(m.envelope.eventId, m.envelope.recipient, m.envelope.kind, m.envelope.objectType, m.envelope.objectId, m.envelope.objectVersion, m.envelope.grantRef, Wire.encode(m), at)

    @Test
    fun `bridge failure reasons map to permanent or transient results`() {
        assertEquals(TransportResult.Handed, TransportResult.fromBridge("HANDED", null))
        assertEquals(TransportResult.StoredInPropagation, TransportResult.fromBridge("STORED", null))
        assertEquals(TransportResult.Rejected("REJECTED_BY_NODE"), TransportResult.fromBridge("FAILED", "REJECTED_BY_NODE"))
        assertEquals(TransportResult.Rejected("TOO_LARGE: 40 KB > 32 KB"), TransportResult.fromBridge("FAILED", "TOO_LARGE: 40 KB > 32 KB"))
        assertEquals(TransportResult.Failed("LINK_TEARDOWN"), TransportResult.fromBridge("FAILED", "LINK_TEARDOWN"))
        assertEquals(TransportResult.Failed("RESOURCE_TIMEOUT"), TransportResult.fromBridge("FAILED", "RESOURCE_TIMEOUT"))
        assertEquals(TransportResult.Failed("failed"), TransportResult.fromBridge("FAILED", null))
    }

    @Test
    fun `rejected by node is terminal, never due again and a late HANDED does not resurrect it`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "activity", "garmin-1", 1, "{}", 0)
        ob.enqueue(item(m))

        ob.onTransportResult(m.envelope.eventId, TransportResult.fromBridge("FAILED", "REJECTED_BY_NODE"), nowMs = 1_000L)
        val failed = store.find(m.envelope.eventId)!!
        assertEquals(DeliveryState.FAILED_PERMANENT, failed.state)
        assertEquals("REJECTED_BY_NODE", failed.lastError)

        // Late HANDED (emitted by the send thread after the RCL) and transient FAILED are ignored.
        ob.onTransportResult(m.envelope.eventId, TransportResult.Handed, nowMs = 2_000L)
        ob.onTransportResult(m.envelope.eventId, TransportResult.Failed("LINK_TEARDOWN"), nowMs = 3_000L)
        assertEquals(DeliveryState.FAILED_PERMANENT, store.find(m.envelope.eventId)!!.state)

        // Never retried, not counted as queued bytes, no pending item for the recipient.
        for (t in listOf(10_000L, 7L * 24 * 3600 * 1000, 30L * 24 * 3600 * 1000)) {
            assertTrue(ob.due(t).isEmpty())
        }
        assertEquals(0L, ob.queuedBytes())
        assertFalse(ob.hasPendingFor("bob"))

        // An ACK from the recipient (e.g. direct delivery succeeded meanwhile) still wins.
        assertTrue(ob.onAck("bob", Ack(m.envelope.eventId, Ack.Status.ACCEPTED, null)))
        assertEquals(DeliveryState.ACKED, store.find(m.envelope.eventId)!!.state)
    }

    @Test
    fun `transient failure keeps retrying with backoff`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-11-18", 1, "{}", 0)
        ob.enqueue(item(m))
        ob.onTransportResult(m.envelope.eventId, TransportResult.fromBridge("FAILED", "PROOF_TIMEOUT"), nowMs = 1_000L)
        assertEquals(DeliveryState.QUEUED, store.find(m.envelope.eventId)!!.state)
        assertEquals(1, ob.due(1_000L + 7L * 3600 * 1000).size)
    }

    @Test
    fun `A5-7 requeuePermanentFailures moves failed items back to QUEUED by recipient or globally`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val mBob = josef.build("bob", Kinds.PROJECTION_UPSERT, "activity", "g-1", 1, "{}", 0)
        val mAlice = josef.build("alice", Kinds.PROJECTION_UPSERT, "activity", "g-2", 1, "{}", 0)
        ob.enqueue(item(mBob))
        ob.enqueue(item(mAlice))

        ob.onTransportResult(mBob.envelope.eventId, TransportResult.fromBridge("FAILED", "TOO_LARGE: 40 KB > 32 KB"), 1_000L)
        ob.onTransportResult(mAlice.envelope.eventId, TransportResult.fromBridge("FAILED", "REJECTED_BY_NODE"), 1_000L)
        assertTrue(ob.due(2_000L).isEmpty())

        // Peer "bob" discovered on LAN -> only bob's FAILED_PERMANENT is requeued
        assertEquals(1, ob.requeuePermanentFailures(2_000L, recipient = "bob"))
        assertEquals(DeliveryState.QUEUED, store.find(mBob.envelope.eventId)!!.state)
        assertEquals(DeliveryState.FAILED_PERMANENT, store.find(mAlice.envelope.eventId)!!.state)

        // Global requeue (PN changed / manual sync) -> alice's item also requeued
        assertEquals(1, ob.requeuePermanentFailures(3_000L))
        assertEquals(DeliveryState.QUEUED, store.find(mAlice.envelope.eventId)!!.state)
        assertEquals(2, ob.due(3_000L).size)
    }

    @Test
    fun `requeue does not bring back a version that a later removal or newer version replaced`() {
        for (newerKind in listOf(Kinds.PROJECTION_REMOVE, Kinds.PROJECTION_UPSERT)) {
            val store = InMemoryOutboxStore()
            val ob = OutboxManager(store)
            val v1 = josef.build("bob", Kinds.PROJECTION_UPSERT, "activity", "a", 1, "{}", 0)
            ob.enqueue(item(v1))
            ob.onTransportResult(v1.envelope.eventId, TransportResult.fromBridge("FAILED", "TOO_LARGE: 40 KB > 32 KB"), 1_000L)
            val v2 = josef.build("bob", newerKind, "activity", "a", 2, "{}", 0)
            ob.enqueue(item(v2, at = 2_000L))
            ob.onTransportResult(v2.envelope.eventId, TransportResult.Handed, 2_000L)
            assertTrue(ob.onAck("bob", Ack(v2.envelope.eventId, Ack.Status.ACCEPTED, null)))

            assertEquals(0, ob.requeuePermanentFailures(3_000L), newerKind)
            assertEquals(DeliveryState.SUPERSEDED, store.find(v1.envelope.eventId)!!.state, newerKind)
            assertTrue(ob.due(3_000L).isEmpty(), newerKind)
        }
    }

    @Test
    fun `A5-9 cancelForRecipient cancels all open items for removed contact only`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val mBob = josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-01", 1, "{}", 0)
        val mAlice = josef.build("alice", Kinds.PROJECTION_UPSERT, "daily", "2026-12-01", 1, "{}", 0)
        ob.enqueue(item(mBob))
        ob.enqueue(item(mAlice))

        val res = ob.cancelForRecipient("bob")
        assertEquals(1, res.cancelled)
        assertEquals(DeliveryState.CANCELLED, store.find(mBob.envelope.eventId)!!.state)
        assertEquals(DeliveryState.QUEUED, store.find(mAlice.envelope.eventId)!!.state)
    }

    @Test
    fun `one send counts as one attempt whether the node confirms storage or not`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val m = josef.build("bob", Kinds.PROJECTION_UPSERT, "activity", "garmin-3", 1, "{}", 0)
        ob.enqueue(item(m))
        val id = m.envelope.eventId

        // Usual order: handed to the transport, then the node proves it stored the message.
        ob.onTransportResult(id, TransportResult.Handed, nowMs = 1_000L)
        ob.onTransportResult(id, TransportResult.StoredInPropagation, nowMs = 1_100L)
        assertEquals(1, store.find(id)!!.attempts)
        assertEquals(DeliveryState.STORED_IN_PROPAGATION, store.find(id)!!.state)

        // The proof arrived first, so the transport reports only STORED for the retry.
        ob.onTransportResult(id, TransportResult.StoredInPropagation, nowMs = 2_000L)
        assertEquals(2, store.find(id)!!.attempts)

        // A transient transfer cancellation by the receiver keeps the item queued.
        ob.onTransportResult(id, TransportResult.fromBridge("FAILED", TransportReasons.TRANSFER_CANCELLED), nowMs = 3_000L)
        assertEquals(DeliveryState.QUEUED, store.find(id)!!.state)
    }
}
