package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.EnqueueResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.TransportResult
import app.pulse4.sync.Wire
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Fronta nad skutečnou databází: plánovač a příjem řadí do fronty zevnitř transakce, odesílání mezitím hlásí výsledky
 * z jiného vlákna. Hlášení výsledku nesmí držet zámek fronty, když čeká na zápis do databáze; jinak obě vlákna čekají
 * na sebe a synchronizace i každý další zápis zůstanou stát. Obecné pravidlo hlídá OutboxLockOrderTest v sync-protocol.
 */
class OutboxLockOrderRoomTest {
    private val alice = MessageBuilder("alice")

    private fun day(date: String): OutboxItem {
        val m = alice.build("bob", Kinds.PROJECTION_UPSERT, "daily", date, 1, "{}", 0)
        val e = m.envelope
        return OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(m), 0)
    }

    @Test
    fun `a transport result reported while another thread enqueues inside a transaction does not block it`() = withJdbcRoomDb { db ->
        val outbox = OutboxManager(RoomOutboxStore(db))
        val sent = day("2026-10-21")
        assertTrue(outbox.enqueue(sent) is EnqueueResult.Queued)
        val next = day("2026-10-22")

        val pump = thread(start = false, isDaemon = true) {
            outbox.onTransportResult(sent.eventId, TransportResult.Failed("offline"), 1_000)
        }
        val planner = thread(isDaemon = true) {
            db.runInTransaction(
                Runnable {
                    pump.start()
                    // Hlášení výsledku má čas dojít tam, kde čeká na konec této transakce.
                    pump.join(300)
                    outbox.enqueue(next)
                },
            )
        }
        planner.join(10_000)

        assertFalse(planner.isAlive, "the planner waits for the queue lock held by a thread that waits for the planner's transaction")
        pump.join(10_000)
        assertFalse(pump.isAlive)
        assertEquals(DeliveryState.QUEUED.name, db.outbox().find(next.eventId)?.state)
        assertEquals("offline", db.outbox().find(sent.eventId)?.lastError, "the transport result was lost")
    }
}
