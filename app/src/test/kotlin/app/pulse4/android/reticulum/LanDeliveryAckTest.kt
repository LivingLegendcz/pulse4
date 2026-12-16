package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.PLog
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import java.io.File
import java.nio.file.Files
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Doručení po místní Wi-Fi: two real [ReticulumBridge] instances talk over their real local HTTP
 * micro-servers on loopback (the server accepts loopback, `registerLocalPeer` is the production hook for a manual
 * endpoint). The receiver runs the real [ReticulumTransport] on its own Room database, exactly like the app.
 */
class LanDeliveryAckTest {

    private val logLines: MutableList<String> = Collections.synchronizedList(ArrayList())
    private var oldSink: PLog.Sink? = null
    private var oldDebug = false
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()

    @BeforeTest
    fun captureLog() {
        oldSink = PLog.sink
        oldDebug = PLog.isDebug
        PLog.sink = PLog.Sink { _, _, message, _ -> logLines += message }
        PLog.isDebug = true
    }

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
        oldSink?.let { PLog.sink = it }
        PLog.isDebug = oldDebug
    }

    private fun lanBridge(
        db: AppDatabase,
        seedByte: Int,
        mode: NetworkMode = NetworkMode.LOCAL_ONLY,
    ): Pair<ReticulumBridge, Settings> {
        val dir = Files.createTempDirectory("pulse4-lan-ack").toFile().also { dirs += it }
        val settings = Settings(db)
        val b = ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (seedByte + it).toByte() },
            propagationNodeOverride = null,
            networkModeOverride = { mode },
        )
        bridges += b
        b.ensureStarted()
        return b to settings
    }

    private fun event(selfHex: String, recipientHex: String, payloadChars: Int, n: Int): String {
        val payload = "{\"n\":$n,\"d\":\"" + "x".repeat(payloadChars) + "\"}"
        val msg = MessageBuilder(selfHex).build(
            recipient = recipientHex, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = "2026-12-13",
            objectVersion = n.toLong(), payload = payload, nowMs = System.currentTimeMillis(),
        )
        return Wire.encode(msg).toString(Charsets.UTF_8)
    }

    /**
     * `addContact()` runs for every contact on every pump and on every received message
     * (`ReticulumTransport.ensureContactsRegistered`) and does `lanPairKeys.remove(dest)?.fill(0)`.
     * The LAN server thread that has just accepted a message from that contact is at that moment computing the
     * `X-Pulse4-Ack` tag with the very array it got from (or put into) that cache: `ackTag()` first hashes the whole
     * body and only then copies the key. When the wipe lands in between, the tag is an HMAC under an all-zero key,
     * the sender sees an invalid ACK for a message that WAS delivered, drops the LAN endpoint and (LOCAL_ONLY)
     * reports "no transport path"; the endpoint only comes back with the next NSD burst (Wi-Fi reconnect / restart).
     */
    @Test
    fun everyLanDeliveryThatTheReceiverAcceptedIsAcknowledgedWithAValidAckTag() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (a, _) = lanBridge(dbA, 0x11)
            val (b, settingsB) = lanBridge(dbB, 0x52)
            val infoA = a.ensureStarted()
            val infoB = b.ensureStarted()
            a.addContact(infoB.publicKeyB64)
            // Receiver side as in the app: contact row in Room, ReticulumTransport wired to the bridge events.
            dbB.contacts().upsert(ContactRow(infoA.deliveryHash, "A", infoA.publicKeyB64, "fp", 0L))
            val transportB = ReticulumTransport(b, settingsB, dbB, OutboxManager(InMemoryOutboxStore()), extraHandlers = { emptyMap() })
            transportB.ensureContactsRegistered()
            val receivedByB = AtomicInteger()
            b.onEventReceived = { ev ->
                if (ev is BridgeEvent.Message) receivedByB.incrementAndGet()
                transportB.processEvent(ev)
            }
            val endpointB = "http://127.0.0.1:${infoB.localPort}"

            fun run(label: String, count: Int, payloadChars: Int): String {
                var handed = 0
                var failed = 0
                val before = receivedByB.get()
                for (i in 0 until count) {
                    a.registerLocalPeer(infoB.deliveryHash, endpointB)
                    val id = "lan-$label-$i"
                    a.send(infoB.deliveryHash, event(infoA.deliveryHash, infoB.deliveryHash, payloadChars, i), propagated = false, eventId = id)
                    val states = a.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == id }.map { it.state }
                    if ("HANDED" in states) handed++ else failed++
                }
                // The receiver processes events on its own dispatcher thread; let it drain before counting.
                val deadline = System.currentTimeMillis() + 20_000
                while (System.currentTimeMillis() < deadline && receivedByB.get() - before < count) Thread.sleep(50)
                return "$label: sent=$count ackedOverLan=$handed reportedFailed=$failed receiverProcessed=${receivedByB.get() - before}"
            }

            val small = run("small-event", 400, 300)
            val large = run("100KB-event", 150, 100_000)
            val invalidAcks = synchronized(logLines) { logLines.count { "nepotvrdil doručení platným ACK" in it } }
            assertEquals(
                0,
                invalidAcks,
                "LAN sends answered with an invalid X-Pulse4-Ack although the receiver accepted the message: $small | $large",
            )
        }
    }

    /** C-V04: další kolo hledání na Wi-Fi jde spustit i mimo start a připojení k síti, ale ne častěji než po 2 minutách. */
    @Test
    fun lanDiscoveryCanBeRestartedOnDemandButIsRateLimited() = withJdbcRoomDb { db ->
        val (bridge, _) = lanBridge(db, 0x21)
        val t0 = 1_000_000L
        assertTrue(bridge.requestLanDiscoveryBurst(t0))
        assertFalse(bridge.requestLanDiscoveryBurst(t0 + 1_000))
        assertFalse(bridge.requestLanDiscoveryBurst(t0 + ReticulumBridge.LAN_DISCOVERY_MIN_INTERVAL_MS - 1))
        assertTrue(bridge.requestLanDiscoveryBurst(t0 + ReticulumBridge.LAN_DISCOVERY_MIN_INTERVAL_MS))
    }

    @Test
    fun lanDiscoveryIsNotStartedWhenTheModeDoesNotUseTheLocalNetwork() = withJdbcRoomDb { db ->
        val (bridge, _) = lanBridge(db, 0x31, NetworkMode.MANUAL)
        assertFalse(bridge.requestLanDiscoveryBurst(1_000_000L))
        assertFalse(bridge.discoverLocalPeersFor(listOf(bridge.addContact(bridge.ensureStarted().publicKeyB64))))
    }

    /** C-V04: v režimu jen Wi-Fi hledá pump kontakt, na který čeká fronta a jehož adresu nezná. */
    @Test
    fun queuedRecipientWithoutKnownLanAddressTriggersDiscoveryInLocalOnlyMode() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (a, _) = lanBridge(dbA, 0x41)
            val (b, _) = lanBridge(dbB, 0x62)
            val infoB = b.ensureStarted()
            val dest = a.addContact(infoB.publicKeyB64)
            a.registerLocalPeer(dest, "http://127.0.0.1:${infoB.localPort}")
            assertFalse(a.discoverLocalPeersFor(listOf(dest)), "known address: nothing to look for")
            assertFalse(a.discoverLocalPeersFor(listOf("00".repeat(16))), "unknown recipient is not a contact")
            val (c, _) = lanBridge(dbB, 0x33)
            val unseen = a.addContact(c.ensureStarted().publicKeyB64)
            assertTrue(a.discoverLocalPeersFor(listOf(dest, unseen)))
            assertFalse(a.discoverLocalPeersFor(listOf(unseen)), "rate limited")
        }
    }
}
