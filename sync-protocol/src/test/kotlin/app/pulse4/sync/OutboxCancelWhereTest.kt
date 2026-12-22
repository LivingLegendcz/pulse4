package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Rušení podle pravidla volajícího ([OutboxManager.cancelWhere]) a blok pod zámky fronty
 * ([OutboxManager.exclusively]). Obojí nahrazuje `synchronized(outbox)` mimo frontu: tam se zámek fronty bral dřív než
 * databáze a seznam stavů, které ještě mohou odejít, si každý vedl sám (pořadí zámků hlídá OutboxLockOrderTest).
 */
class OutboxCancelWhereTest {
    private val josef = MessageBuilder("josef")

    private fun OutboxManager.queue(
        recipient: String,
        objectId: String,
        grant: String? = "g1",
        version: Long = 1,
        kind: String = Kinds.PROJECTION_UPSERT,
    ): String {
        val m = josef.build(recipient, kind, "daily", objectId, version, "{}", 0)
        val e = m.envelope
        enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, grant, Wire.encode(m), 0))
        return e.eventId
    }

    private fun rejected(eventId: String, reason: RejectReason) = Ack(eventId, Ack.Status.REJECTED, reason.name)

    @Test
    fun `whatever can still leave the phone is cancelled and what is closed stays as it is`() {
        val store = InMemoryOutboxStore()
        val purged = mutableListOf<String>()
        val ob = OutboxManager(store, onItemCancelled = { purged += it })

        val queued = ob.queue("bob", "day-queued")
        val handed = ob.queue("bob", "day-handed").also { ob.onTransportResult(it, TransportResult.Handed, 1_000) }
        val stored = ob.queue("bob", "day-stored").also { ob.onTransportResult(it, TransportResult.StoredInPropagation, 1_000) }
        val failed = ob.queue("bob", "day-failed").also { ob.onTransportResult(it, TransportResult.Rejected(TransportResult.TOO_LARGE), 1_000) }
        val waitsForUpdate = ob.queue("bob", "day-unknown").also { ob.onAck("bob", rejected(it, RejectReason.UNKNOWN_SCHEMA), 1_000) }
        // Closed for good: none of these can reach the recipient any more.
        val refusedForGood = ob.queue("bob", "day-invalid").also { ob.onAck("bob", rejected(it, RejectReason.INVALID_PAYLOAD), 1_000) }
        val acked = ob.queue("bob", "day-acked").also { ob.onAck("bob", Ack(it, Ack.Status.ACCEPTED), 1_000) }
        val superseded = ob.queue("bob", "day-newer", version = 1).also { ob.queue("bob", "day-newer", grant = "other", version = 2) }
        val needsSnapshot = ob.queue("bob", "day-gap").also { ob.onAck("bob", Ack(it, Ack.Status.NEED_SNAPSHOT), 1_000) }
        val cancelledBefore = ob.queue("bob", "day-cancelled", grant = "g-revoked").also { ob.cancelForGrant("g-revoked") }
        purged.clear()
        val before = store.all().associate { it.eventId to it.state }
        assertEquals(
            mapOf(
                queued to DeliveryState.QUEUED, handed to DeliveryState.HANDED_TO_TRANSPORT, stored to DeliveryState.STORED_IN_PROPAGATION,
                failed to DeliveryState.FAILED_PERMANENT, waitsForUpdate to DeliveryState.REJECTED_BY_PEER,
                refusedForGood to DeliveryState.REJECTED_BY_PEER, acked to DeliveryState.ACKED, superseded to DeliveryState.SUPERSEDED,
                needsSnapshot to DeliveryState.EXPIRED_NEEDS_SNAPSHOT, cancelledBefore to DeliveryState.CANCELLED,
            ),
            before.filterKeys { it in setOf(queued, handed, stored, failed, waitsForUpdate, refusedForGood, acked, superseded, needsSnapshot, cancelledBefore) },
            "precondition: one item in every state",
        )

        val cancelled = ob.cancelWhere { "g1" in it.effectiveGrantRefs }

        val leaving = setOf(queued, handed, stored, failed, waitsForUpdate)
        assertEquals(leaving, cancelled.mapTo(HashSet()) { it.eventId })
        assertEquals(leaving.associateWith { before.getValue(it) }, cancelled.associate { it.eventId to it.state }, "the caller gets the items as they were")
        assertEquals(leaving, purged.toSet(), "the transport forgets what it prepared for every cancelled item")
        for (id in leaving) assertEquals(DeliveryState.CANCELLED, store.find(id)?.state)
        for (id in before.keys - leaving) assertEquals(before.getValue(id), store.find(id)?.state, "a closed item or one of another grant does not change")
    }

    @Test
    fun `only the items the caller selects are cancelled`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val toDropped = ob.queue("dropped", "2026-12-20", grant = "circle-grant")
        val removal = ob.queue("dropped", "2026-12-19", grant = "circle-grant", kind = Kinds.PROJECTION_REMOVE)
        val toMember = ob.queue("member", "2026-12-20", grant = "circle-grant")
        val direct = ob.queue("dropped", "2026-12-18", grant = "direct-grant")

        val cancelled = ob.cancelWhere { it.recipient == "dropped" && "circle-grant" in it.effectiveGrantRefs && it.kind != Kinds.PROJECTION_REMOVE }

        assertEquals(listOf(toDropped), cancelled.map { it.eventId })
        assertEquals(DeliveryState.CANCELLED, store.find(toDropped)?.state)
        for (id in listOf(removal, toMember, direct)) assertEquals(DeliveryState.QUEUED, store.find(id)?.state)
        assertEquals(emptyList(), ob.cancelWhere { false })
    }

    @Test
    fun `a cancelled message that waited for the recipient's update does not go out after the update`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val parked = ob.queue("bob", "2026-12-20")
        assertEquals(1, ob.parkUnsupported(1_000) { _, _ -> false })
        assertTrue(OutboxManager.awaitsPeerUpgrade(store.find(parked)!!), "precondition: the message waits for bob's update")

        assertEquals(listOf(parked), ob.cancelWhere { it.recipient == "bob" }.map { it.eventId })

        assertEquals(0, ob.requeueRejectedByPeer("bob", setOf(Kinds.PROJECTION_UPSERT), 2_000), "bob updated the app: nothing comes back")
        assertEquals(DeliveryState.CANCELLED, store.find(parked)?.state)
        assertTrue(ob.due(3_000).isEmpty())
    }

    @Test
    fun `a cancelled item is not revived by a late transport result or the recipient showing up`() {
        val store = InMemoryOutboxStore()
        val ob = OutboxManager(store)
        val inFlight = ob.queue("bob", "2026-12-20")
        assertTrue(ob.markAttempt(inFlight, 1_000, waitMs = 30_000))

        ob.cancelWhere { it.eventId == inFlight }
        ob.onTransportResult(inFlight, TransportResult.Failed("offline"), 2_000)

        assertEquals(DeliveryState.CANCELLED, store.find(inFlight)?.state)
        assertEquals(0, ob.resumeRecipient("bob", 2_000, resendInFlight = true))
        assertFalse(ob.markAttempt(inFlight, 3_000, waitMs = 30_000), "the pump does not hand a cancelled item to the transport")
        assertTrue(ob.due(60_000).isEmpty())
    }

    /** Úložiště, které ví, zda právě běží jeho transakce (jako databáze telefonu). */
    private class TransactionAwareStore : OutboxStore {
        private val inner = InMemoryOutboxStore()
        var depth = 0
        var rolledBack = 0
        override fun insert(item: OutboxItem) = inner.insert(item)
        override fun update(item: OutboxItem) = inner.update(item)
        override fun find(eventId: String) = inner.find(eventId)
        override fun all() = inner.all()
        override fun <T> inTransaction(block: () -> T): T {
            depth++
            try {
                return block()
            } catch (e: IllegalStateException) {
                if (depth == 1) rolledBack++
                throw e
            } finally {
                depth--
            }
        }
    }

    @Test
    fun `an exclusive block runs inside a store transaction and under the queue lock`() {
        val store = TransactionAwareStore()
        val ob = OutboxManager(store)
        val waiting = ob.queue("bob", "2026-12-20")

        val seen = ob.exclusively {
            assertEquals(1, store.depth, "the store transaction is open before the queue lock is taken")
            assertTrue(Thread.holdsLock(ob))
            // The queue's own methods can be called from the block: both locks are re-entrant.
            ob.find(waiting)?.state
        }

        assertEquals(DeliveryState.QUEUED, seen, "the block's value is returned")
        assertEquals(0, store.depth)
        assertFalse(Thread.holdsLock(ob))
    }

    @Test
    fun `an exclusive block that fails lets go of both locks and the failure reaches the caller`() {
        val store = TransactionAwareStore()
        val ob = OutboxManager(store)

        assertFailsWith<IllegalStateException> { ob.exclusively { error("the caller's check failed") } }

        assertEquals(1, store.rolledBack, "the store saw the failure, so a database rolls the transaction back")
        assertEquals(0, store.depth)
        assertFalse(Thread.holdsLock(ob))
    }

    @Test
    fun `cancelling by the caller's rule runs inside a store transaction`() {
        val store = TransactionAwareStore()
        val ob = OutboxManager(store)
        ob.queue("bob", "2026-12-20")
        val depths = mutableListOf<Int>()

        ob.cancelWhere { depths += store.depth; true }

        assertEquals(listOf(1), depths, "the rule is asked inside the transaction, so the rows it sees cannot change before they are cancelled")
    }
}
