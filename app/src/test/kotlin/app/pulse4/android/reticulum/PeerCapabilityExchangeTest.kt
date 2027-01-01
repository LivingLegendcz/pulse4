package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.Settings
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.Group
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
import kotlin.test.assertFalse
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

        // Bob oznámil verzi, která souhrny dne nepřijímá: ten se mu neposílá. Druh, který se zpracovává mimo obsluhy
        // příjemce (a proto ho neoznamuje žádná verze, ani naše), se podle oznámení neposuzuje a odchází jako dřív.
        store.insert(item("unsupported", Kinds.PROJECTION_UPSERT, DeliveryState.QUEUED, null, now))
        store.insert(item("outside", "kind.handled.outside.the.handlers", DeliveryState.QUEUED, null, now))
        assertEquals(1, exchange.parkUnsupported(now))
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find("unsupported")?.state)
        assertEquals(DeliveryState.QUEUED, store.find("outside")?.state, "absence from the announcement says nothing here")
        assertEquals(DeliveryState.QUEUED, store.find("refused")?.state, "a kind bob announced is sent")
    }

    @Test
    fun `the last removed contact leaves the record and a clock moved back does not lower the version`(): Unit = withJdbcRoomDb { db ->
        contact(db, "bob")
        val outbox = OutboxManager(RoomOutboxStore(db))
        val settings = Settings(db)
        val exchange = PeerCapabilityExchange(settings, db, outbox) { setOf(Kinds.PROJECTION_UPSERT, newKind) }
        assertEquals(1, exchange.advertise("alice", now))
        val first = db.outbox().all().single()
        assertEquals(now, first.objectVersion)
        val confirmed = Ack(first.eventId, Ack.Status.ACCEPTED)
        outbox.onAck("bob", confirmed, now)
        exchange.onAck("bob", confirmed)
        assertTrue("bob" in checkNotNull(settings.getRaw(PeerCapabilityExchange.KEY)))

        // Poslední kontakt je odebrán: jeho identita v evidenci nezůstane, ani když žádný jiný kontakt není.
        db.contacts().delete("bob")
        assertEquals(0, exchange.advertise("alice", now + 1))
        assertFalse("bob" in checkNotNull(settings.getRaw(PeerCapabilityExchange.KEY)))

        // Nový kontakt po opravě hodin (o den zpět): verze oznámení neklesne pod tu poslední odeslanou.
        contact(db, "carol")
        assertEquals(1, exchange.advertise("alice", now - day))
        val second = db.outbox().all().single { it.recipient == "carol" }
        assertTrue(second.objectVersion > first.objectVersion, "version ${second.objectVersion} after ${first.objectVersion}")
        assertEquals(now - day, second.createdAtMs)
    }

    private fun passedOn(settings: Settings, vararg members: String) = settings.put(
        CircleMemberKeys.KEY,
        CircleMemberKeys.encode(members.map { CircleMemberKey(identity = it, publicKeyB64 = "pk-$it", name = it, vouchedBy = "bob", circleId = "c1") }),
    )

    private fun circle(db: AppDatabase, id: String, members: Set<String>, invited: Set<String> = emptySet(), dissolved: Boolean = false) =
        db.grants().upsertGroup(groupRowWithAuthor(Group(id, id, "bob", "bob", members, 1L, invited = invited, dissolved = dissolved), "bob"))

    @Test
    fun `a circle member this phone never paired with is told what the app understands like a contact`(): Unit = withJdbcRoomDb { db ->
        // Review H2-V01 with I-09: Bob, a contact, runs a circle with Dana, whose key he passed on. What is shared
        // with the circle goes to Dana too, so a message her app does not know yet has to wait for her update too.
        contact(db, "bob")
        val settings = Settings(db)
        passedOn(settings, "dana", "erik", "filip", "gita")
        circle(db, "c1", setOf("alice", "bob", "dana", "filip"), invited = setOf("filip"))
        circle(db, "c2", setOf("bob", "erik"))
        circle(db, "c3", setOf("alice", "bob", "gita"), dissolved = true)
        val store = RoomOutboxStore(db)
        val outbox = OutboxManager(store)
        val exchange = PeerCapabilityExchange(settings, db, outbox) { setOf(Kinds.PROJECTION_UPSERT, newKind) }

        assertEquals(2, exchange.advertise("alice", now))
        val sent = db.outbox().all().associate { it.recipient to it.eventId }
        assertEquals(
            setOf("bob", "dana"),
            sent.keys,
            "not Erik (no circle with this phone), Filip (only invited) or Gita (the circle was dissolved): they would refuse it",
        )

        // Dana's app is older: what it refuses as unknown waits for her, and her announcement brings it back.
        store.insert(item("for-dana", newKind, DeliveryState.QUEUED, null, now, recipient = "dana"))
        val refused = Ack("for-dana", Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name)
        outbox.onAck("dana", refused, now + 1)
        exchange.onAck("dana", refused)
        assertEquals(listOf("for-dana"), db.outbox().awaitingPeerUpgrade().map { it.eventId })
        val caps = Wire.json.encodeToString(PeerCapabilities.serializer(), PeerCapabilities(1, listOf(Kinds.ACK, Kinds.CAPABILITIES, newKind)))
        val env = MessageBuilder("dana").build("alice", Kinds.CAPABILITIES, "capabilities", "self", now + 2, caps, now + 2).envelope
        assertEquals(HandlerResult.Applied, exchange.handler().handle(env, caps, RoomReceiverStore(db), now + 2))
        assertEquals(DeliveryState.QUEUED, store.find("for-dana")?.state)
        assertTrue("dana" in checkNotNull(settings.getRaw(PeerCapabilityExchange.KEY)))

        // A kind her announcement does not list is held back for her as it is for a contact.
        store.insert(item("day-for-dana", Kinds.PROJECTION_UPSERT, DeliveryState.QUEUED, null, now + 3, recipient = "dana"))
        assertEquals(1, exchange.parkUnsupported(now + 3))
        assertEquals(DeliveryState.REJECTED_BY_PEER, store.find("day-for-dana")?.state)
    }

    @Test
    fun `a member that left the shared circle is forgotten although its key is still kept for the clean-up`(): Unit = withJdbcRoomDb { db ->
        contact(db, "bob")
        val settings = Settings(db)
        passedOn(settings, "dana")
        circle(db, "c1", setOf("alice", "bob", "dana"))
        val outbox = OutboxManager(RoomOutboxStore(db))
        val exchange = PeerCapabilityExchange(settings, db, outbox) { setOf(Kinds.PROJECTION_UPSERT, newKind) }
        assertEquals(2, exchange.advertise("alice", now))
        db.outbox().all().forEach { row ->
            val confirmed = Ack(row.eventId, Ack.Status.ACCEPTED)
            outbox.onAck(row.recipient, confirmed, now)
            exchange.onAck(row.recipient, confirmed)
        }
        exchange.book.onReceived("dana", PeerCapabilities(1, listOf(newKind)), 1, CapabilityExchange.own(setOf(newKind)), now)
        assertTrue("dana" in checkNotNull(settings.getRaw(PeerCapabilityExchange.KEY)))

        // Dana leaves the circle. Her key stays for two weeks (removals still have to reach her), her entry does not.
        circle(db, "c1", setOf("alice", "bob"))
        assertEquals(0, exchange.advertise("alice", now + 1))
        assertFalse("dana" in checkNotNull(settings.getRaw(PeerCapabilityExchange.KEY)))
        assertEquals(listOf("dana"), CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).map { it.identity })

        // She comes back: she is told again, as somebody new would be.
        circle(db, "c1", setOf("alice", "bob", "dana"))
        assertEquals(1, exchange.advertise("alice", now + 2))
        assertEquals("dana", db.outbox().all().single { it.state == DeliveryState.QUEUED.name }.recipient)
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
        assertEquals(listOf(newKind), db.outbox().kindsAwaitingPeerUpgrade())
    }

    @Test
    fun `the status report counts contacts by what they announced`(): Unit = withJdbcRoomDb { db ->
        listOf("bob", "carol", "dave").forEach { contact(db, it) }
        val settings = Settings(db)
        val store = RoomOutboxStore(db)
        val exchange = PeerCapabilityExchange(settings, db, OutboxManager(store)) { setOf(newKind) }
        exchange.book.onReceived("bob", PeerCapabilities(1, listOf(newKind)), 1, CapabilityExchange.own(setOf(newKind)), now)
        exchange.book.onAck("carol", Ack("c1", Ack.Status.REJECTED, RejectReason.UNKNOWN_SCHEMA.name), CapabilityExchange.outboxItem(MessageBuilder("alice") { "c1" }, "carol", CapabilityExchange.own(setOf(newKind)), null, now))
        store.insert(item("waiting", newKind, DeliveryState.REJECTED_BY_PEER, RejectReason.UNKNOWN_SCHEMA.name, now, recipient = "carol"))
        assertEquals(ProtocolStatus(contacts = 3, announced = 1, legacy = 1, waitingForUpgrade = mapOf(newKind to 1)), PeerCapabilityExchange.status(db, settings))
    }
}
