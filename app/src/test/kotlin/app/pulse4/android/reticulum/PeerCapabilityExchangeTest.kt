package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.Ack
import app.pulse4.sync.CapabilityExchange
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.PeerCapabilities
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.ui.ProtocolStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** I-09: výměna schopností v aplikaci nad Room: oznámení kontaktům, vrácení odložených zpráv a úklid fronty. */
class PeerCapabilityExchangeTest {
    private val now = 1_800_000_000_000L
    private val day = 24L * 3600 * 1000
    private val newKind = "guardian.age.majority"

    private fun contact(db: AppDatabase, id: String) = db.contacts().upsert(ContactRow(id, id, "pk-$id", "fp-$id", 0L))

    private fun exchange(db: AppDatabase, outbox: OutboxManager) =
        PeerCapabilityExchange(Settings(db), db, outbox) { setOf(Kinds.PROJECTION_UPSERT, newKind) }

    private fun item(id: String, kind: String, state: DeliveryState, lastError: String?, createdAtMs: Long, recipient: String = "bob") =
        OutboxItem(id, recipient, kind, "x", id, 1, null, "{}".toByteArray(), createdAtMs, state = state, lastError = lastError)

    @Test
    fun `own capabilities go to each contact once and a contact on an older version is not asked again`(): Unit = withJdbcRoomDb { db ->
        contact(db, "bob")
        contact(db, "carol")
        val outbox = OutboxManager(RoomOutboxStore(db))
        val exchange = exchange(db, outbox)
        assertEquals(2, exchange.advertise("alice", now))
        assertEquals(0, exchange.advertise("alice", now + 1), "nothing new while a message waits")

        val sent = db.outbox().all().associate { it.recipient to it.eventId }
        val announced = CapabilityExchange.decode(checkNotNull(Wire.decode(checkNotNull(db.outbox().find(sent.getValue("bob"))).wire)).payload)
        assertEquals(true, announced?.kinds?.containsAll(listOf(Kinds.ACK, Kinds.CAPABILITIES, newKind)))

        val confirmed = Ack(sent.getValue("bob"), Ack.Status.ACCEPTED)
        outbox.onAck("bob", confirmed, now)
        exchange.onAck("bob", confirmed)
        val refused = Ack(sent.getValue("carol"), Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name)
        outbox.onAck("carol", refused, now)
        exchange.onAck("carol", refused)
        assertTrue(exchange.book.isLegacy("carol"))
        assertEquals(0, exchange.advertise("alice", now + 2))
        // Kontakt odebraný z kontaktů z evidence zmizí.
        db.contacts().delete("carol")
        exchange.advertise("alice", now + 3)
        assertEquals(false, exchange.book.isLegacy("carol"))
    }

    @Test
    fun `a contact's capabilities requeue what it refused and unsupported kinds are held back`(): Unit = withJdbcRoomDb { db ->
        contact(db, "bob")
        val store = RoomOutboxStore(db)
        val outbox = OutboxManager(store)
        val exchange = exchange(db, outbox)
        store.insert(item("refused", newKind, DeliveryState.REJECTED_BY_PEER, RejectReason.UNKNOWN_SCHEMA.name, now - day))
        store.insert(item("invalid", newKind, DeliveryState.REJECTED_BY_PEER, RejectReason.INVALID_PAYLOAD.name, now - day))

        val caps = Wire.json.encodeToString(PeerCapabilities.serializer(), PeerCapabilities(1, listOf(Kinds.ACK, Kinds.CAPABILITIES, newKind)))
        val env = MessageBuilder("bob").build("alice", Kinds.CAPABILITIES, "capabilities", "self", now, caps, now).envelope
        assertEquals(HandlerResult.Applied, exchange.handler().handle(env, caps, RoomReceiverStore(db), now))
        assertEquals(DeliveryState.QUEUED, store.find("refused")?.state)
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find("invalid")?.state, "other refusals stay final")

        store.insert(item("future", "kind.from.the.future", DeliveryState.QUEUED, null, now))
        assertEquals(1, exchange.parkUnsupported(now))
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find("future")?.state)
        assertEquals(DeliveryState.QUEUED, store.find("refused")?.state, "a kind bob announced is sent")
    }

    @Test
    fun `messages waiting for the recipient's update outlive the weekly purge but not the node expiry`(): Unit = withJdbcRoomDb { db ->
        val store = RoomOutboxStore(db)
        val unknown = RejectReason.UNKNOWN_SCHEMA.name
        store.insert(item("waiting", newKind, DeliveryState.REJECTED_BY_PEER, unknown, now - 10 * day))
        store.insert(item("invalid", newKind, DeliveryState.REJECTED_BY_PEER, RejectReason.INVALID_PAYLOAD.name, now - 10 * day))
        store.insert(item("no-reason", newKind, DeliveryState.REJECTED_BY_PEER, null, now - 10 * day))
        store.insert(item("too-old", newKind, DeliveryState.REJECTED_BY_PEER, unknown, now - 31 * day))

        db.outbox().purgeFinished(now - ReticulumTransport.FINISHED_RETENTION_MS)
        assertEquals(setOf("waiting", "too-old"), db.outbox().all().map { it.eventId }.toSet())
        db.outbox().purgeParked(now - OutboxManager.PEER_UPGRADE_WAIT_MS)
        assertEquals(listOf("waiting"), db.outbox().all().map { it.eventId })
        assertEquals(1, db.outbox().countAwaitingPeerUpgrade())
    }

    @Test
    fun `the status report counts contacts by what they announced`(): Unit = withJdbcRoomDb { db ->
        listOf("bob", "carol", "dave").forEach { contact(db, it) }
        val settings = Settings(db)
        val store = RoomOutboxStore(db)
        val exchange = PeerCapabilityExchange(settings, db, OutboxManager(store)) { setOf(newKind) }
        exchange.book.onReceived("bob", PeerCapabilities(1, listOf(newKind)), 1, CapabilityExchange.own(setOf(newKind)))
        exchange.book.onAck("carol", Ack("c1", Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name), CapabilityExchange.outboxItem(MessageBuilder("alice") { "c1" }, "carol", CapabilityExchange.own(setOf(newKind)), null, now))
        store.insert(item("waiting", newKind, DeliveryState.REJECTED_BY_PEER, RejectReason.UNKNOWN_SCHEMA.name, now, recipient = "carol"))
        assertEquals(ProtocolStatus(contacts = 3, announced = 1, legacy = 1, waitingForUpgrade = 1), PeerCapabilityExchange.status(db, settings))
    }
}
