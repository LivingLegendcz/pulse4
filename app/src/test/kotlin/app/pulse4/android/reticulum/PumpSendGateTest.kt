package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.GrantRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Šestý bezpečnostní audit (2026-12-16), nález 11: odvolání sdílení a odebrání kontaktu nečekají na odesílací fázi
 * synchronizace. Položku, kterou si fáze už vybrala ([OutboxManager.due]), dřív odeslala i po zrušení.
 *
 * Two real [ReticulumBridge] instances on loopback, the sender with the real [ReticulumTransport] over Room: the
 * test takes the same snapshot the pump takes, changes the state the way the UI or a received guardian message
 * does, and then runs the pump's own per-item step ([ReticulumTransport.handOver]).
 */
class PumpSendGateTest {
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private class Phones(
        val senderDb: AppDatabase,
        val outbox: OutboxManager,
        val transport: ReticulumTransport,
        val self: String,
        val recipient: String,
        private val received: MutableList<String>,
    ) {
        private var seq = 0L

        /** Souhrn dne ve frontě odesílatele; vrací id události. */
        fun queue(objectId: String, grantId: String?): String {
            val msg = MessageBuilder(self).build(
                recipient = recipient, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = objectId,
                objectVersion = ++seq, payload = "{\"n\":$seq}", nowMs = System.currentTimeMillis(),
            )
            val e = msg.envelope
            outbox.enqueue(OutboxItem(e.eventId, e.recipient, e.kind, e.objectType, e.objectId, e.objectVersion, grantId, Wire.encode(msg), 0L))
            return e.eventId
        }

        /** Id událostí, které příjemce opravdu dostal; čeká, až jich je [count]. */
        fun receivedAfterWaitingFor(count: Int): List<String> {
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline && synchronized(received) { received.size } < count) Thread.sleep(25)
            // Chvíli navíc: co by odešlo neprávem, mělo čas dorazit.
            Thread.sleep(300)
            return synchronized(received) { received.toList() }
        }
    }

    private fun lanBridge(db: AppDatabase, seedByte: Int): Pair<ReticulumBridge, Settings> {
        val dir = Files.createTempDirectory("pulse4-send-gate").toFile().also { dirs += it }
        val settings = Settings(db)
        val bridge = ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (seedByte + it).toByte() },
            propagationNodeOverride = null,
            networkModeOverride = { NetworkMode.LOCAL_ONLY },
        )
        bridges += bridge
        bridge.ensureStarted()
        return bridge to settings
    }

    private fun twoPhones(block: (Phones) -> Unit) = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (a, settingsA) = lanBridge(dbA, 0x17)
            val (b, settingsB) = lanBridge(dbB, 0x58)
            val infoA = a.ensureStarted()
            val infoB = b.ensureStarted()
            dbA.contacts().upsert(ContactRow(infoB.deliveryHash, "B", infoB.publicKeyB64, "fp", 0L))
            dbB.contacts().upsert(ContactRow(infoA.deliveryHash, "A", infoA.publicKeyB64, "fp", 0L))
            val received = Collections.synchronizedList(ArrayList<String>())
            val transportB = ReticulumTransport(b, settingsB, dbB, OutboxManager(InMemoryOutboxStore()), extraHandlers = { emptyMap() })
            transportB.ensureContactsRegistered()
            b.onEventReceived = { ev ->
                if (ev is BridgeEvent.Message) Wire.decode(ev.content.toByteArray(Charsets.UTF_8))?.let { received += it.envelope.eventId }
                transportB.processEvent(ev)
            }
            val outbox = OutboxManager(RoomOutboxStore(dbA))
            val transportA = ReticulumTransport(a, settingsA, dbA, outbox, extraHandlers = { emptyMap() })
            transportA.ensureContactsRegistered()
            a.registerLocalPeer(infoB.deliveryHash, "http://127.0.0.1:${infoB.localPort}")
            block(Phones(dbA, outbox, transportA, infoA.deliveryHash, infoB.deliveryHash, received))
        }
    }

    @Test
    fun `an item cancelled after the pump selected it never leaves the phone`() = twoPhones { p ->
        val revoked = p.queue("2026-12-13", grantId = "g-revoked")
        val kept = p.queue("2026-12-14", grantId = "g-kept")
        val now = System.currentTimeMillis()
        // Odesílací fáze si pořídila snímek fronty ...
        val selected = p.outbox.due(now).associateBy { it.eventId }
        assertEquals(setOf(revoked, kept), selected.keys)
        // ... a uživatel mezitím sdílení odvolal (odvolání na odesílací fázi nečeká).
        p.outbox.cancelForGrant("g-revoked")

        assertFalse(p.transport.handOver(selected.getValue(revoked), now, usePropagation = false))
        assertTrue(p.transport.handOver(selected.getValue(kept), now, usePropagation = false))

        assertEquals(listOf(kept), p.receivedAfterWaitingFor(1), "only the item of the grant that still holds arrives")
        assertEquals(DeliveryState.CANCELLED, p.outbox.find(revoked)?.state)
    }

    @Test
    fun `an item of a contact removed after the pump selected it never leaves the phone`() = twoPhones { p ->
        val queued = p.queue("2026-12-13", grantId = "g1")
        val now = System.currentTimeMillis()
        val selected = p.outbox.due(now).single()
        p.outbox.cancelForRecipient(p.recipient)

        assertFalse(p.transport.handOver(selected, now, usePropagation = false))
        assertEquals(emptyList(), p.receivedAfterWaitingFor(0))
        assertEquals(DeliveryState.CANCELLED, p.outbox.find(queued)?.state)
    }

    @Test
    fun `an item whose grant a received message has just revoked waits for the revocation to finish`() = twoPhones { p ->
        p.senderDb.grants().upsert(GrantRow("g-child", revoked = false, json = "{}"))
        p.senderDb.grants().upsert(GrantRow("g-other", revoked = false, json = "{}"))
        val ofRevoked = p.queue("2026-12-13", grantId = "g-child")
        val ofActive = p.queue("2026-12-14", grantId = "g-other")
        val withoutRow = p.queue("2026-12-15", grantId = "g-unknown")
        val control = p.queue("2026-12-16", grantId = null)
        val now = System.currentTimeMillis()
        val selected = p.outbox.due(now).associateBy { it.eventId }
        // Zpráva zástupce sdílení odvolala uvnitř příjmové transakce: grant je už odvolaný, jeho položky ve frontě
        // ale zruší až dokončení odvolání po commitu.
        p.senderDb.grants().upsert(GrantRow("g-child", revoked = true, json = "{}"))

        assertFalse(p.transport.handOver(selected.getValue(ofRevoked), now, usePropagation = false))
        for (id in listOf(ofActive, withoutRow, control)) {
            assertTrue(p.transport.handOver(selected.getValue(id), now, usePropagation = false), "item $id is free to go")
        }

        assertEquals(setOf(ofActive, withoutRow, control), p.receivedAfterWaitingFor(3).toSet())
        val waiting = checkNotNull(p.outbox.find(ofRevoked))
        assertEquals(DeliveryState.QUEUED, waiting.state, "left for the revocation, which also issues the removal requests")
        assertEquals(0L, waiting.nextAttemptAtMs, "and not marked as an attempt")
    }
}
