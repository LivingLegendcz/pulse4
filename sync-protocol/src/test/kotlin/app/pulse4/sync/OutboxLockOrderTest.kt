package app.pulse4.sync

import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Pořadí zámků fronty: nejdřív úložiště (transakce databáze), potom zámek fronty. Kdo do fronty řadí zevnitř vlastní
 * transakce (příjem zprávy, plánovač, návrh k plánu), drží databázi a čeká na zámek fronty. Metoda, která by si vzala
 * zámek fronty napřed a teprve pod ním sáhla do databáze, by s ním uvázla: každé vlákno drží to, na co čeká druhé.
 */
class OutboxLockOrderTest {
    private val josef = MessageBuilder("josef")

    private fun item(m: WireMessage) =
        OutboxItem(m.envelope.eventId, m.envelope.recipient, m.envelope.kind, m.envelope.objectType, m.envelope.objectId, m.envelope.objectVersion, "g1", Wire.encode(m), 0)

    private fun day(date: String, version: Long = 1) = item(josef.build("bob", Kinds.PROJECTION_UPSERT, "daily", date, version, "{}", 0))

    /**
     * Úložiště s jediným spojením, jako databáze telefonu: transakce ho drží do svého konce a každý jiný přístup
     * (na zařízení bez WAL i čtení) na něj čeká. Počítá také přístupy pod zámkem fronty mimo transakci.
     */
    private class SingleConnectionStore : OutboxStore {
        private val inner = InMemoryOutboxStore()
        private val connection = ReentrantLock()
        lateinit var manager: OutboxManager
        val underQueueLockWithoutTransaction = mutableListOf<String>()

        private fun <T> use(what: String, block: () -> T): T {
            if (!connection.isHeldByCurrentThread && Thread.holdsLock(manager)) {
                synchronized(underQueueLockWithoutTransaction) { underQueueLockWithoutTransaction += what }
            }
            connection.lock()
            try {
                return block()
            } finally {
                connection.unlock()
            }
        }

        override fun insert(item: OutboxItem) = use("insert") { inner.insert(item) }
        override fun update(item: OutboxItem) = use("update") { inner.update(item) }
        override fun find(eventId: String): OutboxItem? = use("find") { inner.find(eventId) }
        override fun all(): List<OutboxItem> = use("all") { inner.all() }
        override fun openItems(): List<OutboxItem> = use("openItems") { inner.openItems() }
        override fun inFlight(): List<InFlight> = use("inFlight") { inner.inFlight() }
        override fun openFor(recipient: String, objectKey: String): List<OutboxItem> = use("openFor") { inner.openFor(recipient, objectKey) }
        override fun snapshotResetsPending(): List<OutboxItem> = use("snapshotResetsPending") { inner.snapshotResetsPending() }

        override fun <T> inTransaction(block: () -> T): T {
            connection.lock()
            try {
                return block()
            } finally {
                connection.unlock()
            }
        }
    }

    private fun queue(): Pair<SingleConnectionStore, OutboxManager> {
        val store = SingleConnectionStore()
        val ob = OutboxManager(store)
        store.manager = ob
        return store to ob
    }

    /** Vše, co se na frontě volá odjinud než zevnitř cizí transakce: odesílání, jeho výsledky, rušení, čtení. */
    private val calls: Map<String, (OutboxManager, OutboxItem) -> Unit> = mapOf(
        "onTransportResult handed" to { ob, sent -> ob.onTransportResult(sent.eventId, TransportResult.Handed, 1_000) },
        "onTransportResult stored" to { ob, sent -> ob.onTransportResult(sent.eventId, TransportResult.StoredInPropagation, 1_000) },
        "onTransportResult failed" to { ob, sent -> ob.onTransportResult(sent.eventId, TransportResult.Failed("offline"), 1_000) },
        "markAttempt" to { ob, sent -> ob.markAttempt(sent.eventId, 1_000, 15_000) },
        "deferRecipient" to { ob, sent -> ob.deferRecipient(sent.recipient, 1_000, 60_000) },
        "resetBackoffForManualSync" to { ob, _ -> ob.resetBackoffForManualSync(1_000) },
        "requeuePermanentFailures" to { ob, _ -> ob.requeuePermanentFailures(1_000) },
        "redepositStored" to { ob, _ -> ob.redepositStored(1_000) },
        "cancelForGrant" to { ob, _ -> ob.cancelForGrant("g1") },
        "cancelForRecipient" to { ob, sent -> ob.cancelForRecipient(sent.recipient) },
        "onAck" to { ob, sent -> ob.onAck(sent.recipient, Ack(sent.eventId, Ack.Status.ACCEPTED), 1_000) },
        "expireStale" to { ob, _ -> ob.expireStale(1_000) },
        "enqueue" to { ob, _ -> ob.enqueue(day("2026-10-25")) },
        "enqueueAll" to { ob, _ -> ob.enqueueAll(listOf(day("2026-10-26"), day("2026-10-27"))) },
        "due" to { ob, _ -> ob.due(1_000) },
        "inFlight" to { ob, _ -> ob.inFlight() },
        "queuedBytes" to { ob, _ -> ob.queuedBytes() },
        "hasPendingFor" to { ob, sent -> ob.hasPendingFor(sent.recipient) },
        "pendingCountFor" to { ob, sent -> ob.pendingCountFor(sent.recipient) },
    )

    @Test
    fun `no queue call waits for the database while it holds the queue lock`() {
        val stuck = mutableListOf<String>()
        for ((name, call) in calls) {
            val (store, ob) = queue()
            val waiting = day("2026-10-21")
            ob.enqueue(waiting)
            val other = thread(start = false, isDaemon = true) { call(ob, waiting) }
            // Plánovač nebo příjem: drží transakci databáze a teprve v ní řadí do fronty.
            val planner = thread(isDaemon = true) {
                store.inTransaction {
                    other.start()
                    // Druhé vlákno má čas dojít tam, kde čeká na konec této transakce. Nesmí při tom držet zámek fronty.
                    other.join(WAIT_FOR_THE_OTHER_MS)
                    ob.enqueue(day("2026-10-22"))
                }
            }
            planner.join(STUCK_AFTER_MS)
            if (planner.isAlive) stuck += name else other.join(STUCK_AFTER_MS)
        }
        assertEquals(emptyList(), stuck, "these calls hold the queue lock while they wait for the database, and whoever enqueues inside a transaction then waits for them for ever")
    }

    @Test
    fun `every access to the store under the queue lock happens inside a store transaction`() {
        val (store, ob) = queue()
        val first = day("2026-10-21")
        val second = day("2026-10-22")
        val third = day("2026-10-23")
        listOf(first, second, third).forEach { assertTrue(ob.enqueue(it) is EnqueueResult.Queued) }

        for ((_, call) in calls) call(ob, first)
        // A ještě cesty, které potřebují jiný stav položky: odmítnutí příjemcem a trvalé selhání transportu.
        ob.onAck("bob", Ack(second.eventId, Ack.Status.REJECTED, RejectReason.NOT_PERMITTED.name), 2_000)
        ob.onTransportResult(third.eventId, TransportResult.Rejected("TOO_LARGE"), 2_000)
        ob.requeuePermanentFailures(3_000)

        assertEquals(emptyList(), store.underQueueLockWithoutTransaction.distinct())
        assertFalse(Thread.holdsLock(ob))
    }

    private companion object {
        const val WAIT_FOR_THE_OTHER_MS = 100L
        const val STUCK_AFTER_MS = 3_000L
    }
}
