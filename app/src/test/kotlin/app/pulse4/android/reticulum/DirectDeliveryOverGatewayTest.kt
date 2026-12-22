package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.TransportReasons
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Delivery between two phones that share only an internet node (no Wi-Fi, mostly no mailbox): two real
 * [ReticulumBridge] instances over loopback TCP through [FakeTransportNode], which drops oversize frames silently
 * the way a reference node does. The message must travel over an RNS Link (one link packet or a Resource), never as
 * a raw packet above the frame limit, and "handed over" may be reported only once the recipient proved the receipt.
 */
class DirectDeliveryOverGatewayTest {

    private val node = FakeTransportNode()
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val seedA = ByteArray(32) { (0x21 + it).toByte() }
    private val seedB = ByteArray(32) { (0x62 + it).toByte() }

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        node.close()
        dirs.forEach { it.deleteRecursively() }
    }

    /** Same derivation as ReticulumBridge.ensureStartedLocked(): X25519 from SHA-256(seed), Ed25519 from the seed. */
    private fun pub64B64(seed: ByteArray): String {
        val ed = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
        return Base64.getEncoder().encodeToString(x + ed)
    }

    private fun hashOf(seed: ByteArray): String = ReticulumBridge.derivePrimaryDeliveryHash(pub64B64(seed))

    private fun settings(db: AppDatabase): Settings = Settings(db).apply {
        gatewayHost = "127.0.0.1"
        gatewayPort = node.port
        propagationNode = ""
    }

    private fun bridge(settings: Settings, seed: ByteArray): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-direct").toFile().also { dirs += it }
        val b = ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = seed,
            propagationNodeOverride = null,
            networkModeOverride = null,
        )
        bridges += b
        assertEquals(hashOf(seed), b.ensureStarted().deliveryHash)
        waitUntil(15_000, "gateway online") { b.isGatewayOnline }
        waitUntil(15_000, "node has the announce") { node.knowsPathTo(hashOf(seed)) }
        return b
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    /** Events of one bridge, collected from its queue (no listener is attached in these tests). */
    private class Inbox(private val bridge: ReticulumBridge) {
        val messages = CopyOnWriteArrayList<BridgeEvent.Message>()
        val deliveries = CopyOnWriteArrayList<BridgeEvent.Delivery>()

        fun poll() {
            for (ev in bridge.drainEvents()) {
                when (ev) {
                    is BridgeEvent.Message -> messages += ev
                    is BridgeEvent.Delivery -> deliveries += ev
                }
            }
        }

        fun states(eventId: String): List<String> {
            poll()
            return deliveries.filter { it.eventId == eventId }.map { it.state }
        }

        fun reasons(eventId: String): List<String?> {
            poll()
            return deliveries.filter { it.eventId == eventId }.map { it.reason }
        }

        fun contents(): List<String> {
            poll()
            return messages.map { it.content }
        }
    }

    private fun text(chars: Int, seed: Int): String {
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rnd = Random(seed)
        return "{\"d\":\"" + String(CharArray(chars) { alphabet[rnd.nextInt(alphabet.length)] }) + "\"}"
    }

    private fun pairUp(a: ReticulumBridge, b: ReticulumBridge) {
        a.addContact(pub64B64(seedB))
        b.addContact(pub64B64(seedA))
    }

    @Test
    fun eventFarAboveTheFrameLimitOfTheNodeArrivesOverALinkAndIsHandedOnceTheRecipientProvedIt() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val b = bridge(settings, seedB)
        val a = bridge(settings, seedA)
        pairUp(a, b)
        val inboxA = Inbox(a)
        val inboxB = Inbox(b)

        val small = text(300, 1)
        val large = text(90_000, 2)
        a.send(hashOf(seedB), small, propagated = false, eventId = "evt-small")
        a.send(hashOf(seedB), large, propagated = false, eventId = "evt-large")

        waitUntil(30_000, "both messages at the recipient") { inboxB.contents().containsAll(listOf(small, large)) }
        waitUntil(10_000, "both proven") { "HANDED" in inboxA.states("evt-small") && "HANDED" in inboxA.states("evt-large") }
        assertEquals(hashOf(seedA), inboxB.messages.first().source)
        assertTrue(inboxB.messages.all { it.validated })
        assertTrue(node.droppedOversize.isEmpty(), "frames above the node limit: ${node.droppedOversize.map { it.size }}")
        assertEquals(0, node.count(RnsPacketType.DATA, RnsDestType.SINGLE), "no raw non-link packet may leave the phone")
        assertEquals(1, node.count(RnsPacketType.LINKREQUEST), "one link carries both messages")
        assertEquals(listOf("HANDED"), inboxA.states("evt-large"))
    }

    @Test
    fun pathWithAHopWithoutLinkMtuDiscoveryDeliversWithoutAnyFrameAboveFiveHundredBytes() = withJdbcRoomDb { db ->
        node.stripLinkSignalling = true
        node.maxFrameBytes = 500
        val settings = settings(db)
        val b = bridge(settings, seedB)
        val a = bridge(settings, seedA)
        pairUp(a, b)
        val inboxA = Inbox(a)
        val inboxB = Inbox(b)

        val content = text(6_000, 3)
        a.send(hashOf(seedB), content, propagated = false, eventId = "evt-hop")

        waitUntil(30_000, "message at the recipient") { content in inboxB.contents() }
        waitUntil(10_000, "proven") { "HANDED" in inboxA.states("evt-hop") }
        assertTrue(node.droppedOversize.isEmpty(), "frames above 500 B: ${node.droppedOversize.map { it.size }}")
        assertTrue(node.count(RnsPacketType.DATA, RnsDestType.LINK) > 15, "a 6 KB event needs many 431 B parts")
    }

    /** A mailbox stamp costs the phone real work; a contact that is linked right now gets the message without it. */
    @Test
    fun noMailboxStampIsComputedWhileTheContactIsLinked() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val b = bridge(settings, seedB)
        val a = bridge(settings, seedA)
        pairUp(a, b)
        val inboxA = Inbox(a)
        a.send(hashOf(seedB), text(50, 4), propagated = false, eventId = "evt-link")
        waitUntil(30_000, "proven over the link") { "HANDED" in inboxA.states("evt-link") }

        a.setContactMailboxes(hashOf(seedB), listOf("ab".repeat(16)))
        a.preparePropagationDeposit(hashOf(seedB), text(50, 5), "evt-next")
        val prepared = dirs.flatMap { File(it, "rns_deposit_cache").listFiles().orEmpty().toList() }
        assertEquals(emptyList(), prepared)
    }

    @Test
    fun answerUsesTheLinkTheSenderOpened() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val b = bridge(settings, seedB)
        val a = bridge(settings, seedA)
        pairUp(a, b)
        val inboxA = Inbox(a)
        val inboxB = Inbox(b)

        a.send(hashOf(seedB), "{\"q\":1}", propagated = false, eventId = "evt-q")
        waitUntil(20_000, "question delivered") { "{\"q\":1}" in inboxB.contents() }
        assertEquals(setOf(hashOf(seedA)), b.directlyLinkedPeers())

        b.send(hashOf(seedA), "{\"a\":1}", propagated = false, eventId = "evt-a")
        waitUntil(20_000, "answer delivered") { "{\"a\":1}" in inboxA.contents() }
        waitUntil(10_000, "answer proven") { "HANDED" in inboxB.states("evt-a") }
        assertEquals(1, node.count(RnsPacketType.LINKREQUEST), "the answer travels back over the same link")
    }

    @Test
    fun recipientWhoIsNotOnlineIsNeverReportedAsHandedAndNothingIsSentIntoTheVoid() = withJdbcRoomDb { db ->
        val a = bridge(settings(db), seedA)
        a.addContact(pub64B64(seedB))
        val inboxA = Inbox(a)

        a.send(hashOf(seedB), text(300, 4), propagated = false, eventId = "evt-offline")

        waitUntil(10_000, "result reported") { inboxA.states("evt-offline").isNotEmpty() }
        assertEquals(listOf("FAILED"), inboxA.states("evt-offline"))
        assertEquals(listOf<String?>(TransportReasons.RECIPIENT_OFFLINE), inboxA.reasons("evt-offline"))
        assertEquals(0, node.count(RnsPacketType.DATA, RnsDestType.SINGLE))
        assertEquals(0, node.count(RnsPacketType.LINKREQUEST), "no path, no link request")
    }

    @Test
    fun peerWithoutLinkSupportGetsASmallUnconfirmedPacketAndALargeEventIsReportedAsTooLarge() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val b = bridge(settings, seedB)
        val a = bridge(settings, seedA)
        pairUp(a, b)
        node.ignoreLinkRequestsTo = setOf(hashOf(seedB)) // the app on B behaves like a version without links
        var skewMs = 0L
        a.directLinkClockForTest = { System.currentTimeMillis() + skewMs }
        val inboxA = Inbox(a)
        val inboxB = Inbox(b)

        waitUntil(10_000, "route known") { a.gatewayTransportId != null }
        waitUntil(10_000, "link request sent") {
            a.warmUpDirectLinks(listOf(hashOf(seedB)))
            node.count(RnsPacketType.LINKREQUEST) > 0
        }
        // While the link request is unanswered nothing is assumed about the peer: no raw packet yet.
        assertEquals(0, node.count(RnsPacketType.DATA, RnsDestType.SINGLE))
        skewMs = DirectLinkManager.establishmentTimeoutMs(1) + 1_000
        waitUntil(10_000, "link request timed out") {
            a.probeRecipientDetailed(hashOf(seedB), usePropagation = false).reachable
        }

        val small = text(2_000, 5)
        a.send(hashOf(seedB), small, propagated = false, eventId = "evt-legacy")
        waitUntil(10_000, "legacy packet at the recipient") { small in inboxB.contents() }
        assertEquals(listOf("FAILED"), inboxA.states("evt-legacy"), "an unconfirmed packet is never reported as handed over")
        assertEquals(listOf<String?>(TransportReasons.DIRECT_UNCONFIRMED), inboxA.reasons("evt-legacy"))

        a.send(hashOf(seedB), text(40_000, 6), propagated = false, eventId = "evt-legacy-large")
        assertEquals(listOf("FAILED"), inboxA.states("evt-legacy-large"))
        assertEquals(listOf<String?>(TransportReasons.DIRECT_TOO_LARGE), inboxA.reasons("evt-legacy-large"))
        val raw = node.received.filter { it.packetType == RnsPacketType.DATA && it.destType == RnsDestType.SINGLE }
        assertEquals(1, raw.size, "the large event is not written at all")
        assertTrue(raw.all { it.header2 && it.size <= ReticulumBridge.LEGACY_DIRECT_MAX_BYTES })
        assertTrue(node.droppedOversize.isEmpty())
    }

    @Test
    fun queueForAnOfflineRecipientStaysDueAndLeavesAsSoonAsTheRecipientAnnouncesItself() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val a = bridge(settings, seedA)
        val destB = a.addContact(pub64B64(seedB))
        val reachable = CopyOnWriteArrayList<String>()
        a.onContactReachable = { reachable += it }
        val store = InMemoryOutboxStore()
        val outbox = OutboxManager(store)
        val transport = ReticulumTransport(a, settings, db, outbox, extraHandlers = { emptyMap() })
        val wire = text(20_000, 7)
        val now = System.currentTimeMillis()
        store.insert(
            OutboxItem(
                eventId = "evt-wait", recipient = destB, kind = "UPSERT", objectType = "metric", objectId = "o1",
                objectVersion = 1L, grantId = null, wire = wire.toByteArray(), createdAtMs = now,
            ),
        )

        val first = transport.pump(now, windowMs = 1_000)
        assertEquals(0, first.sent)
        val waiting = store.find("evt-wait")!!
        assertEquals(DeliveryState.QUEUED, waiting.state)
        assertEquals(0, waiting.attempts, "nothing was attempted, so nothing is counted")
        assertNull(waiting.lastError)
        assertTrue(waiting.nextAttemptAtMs <= now, "the queue of an offline recipient is not pushed 5 minutes away")
        assertEquals(0, node.count(RnsPacketType.DATA, RnsDestType.SINGLE))

        val b = bridge(settings, seedB) // the recipient comes online and announces itself
        b.addContact(pub64B64(seedA))
        val inboxB = Inbox(b)
        waitUntil(10_000, "sender notices the recipient") { destB in reachable }

        val second = transport.pump(System.currentTimeMillis(), windowMs = 3_000)
        assertEquals(1, second.sent)
        waitUntil(20_000, "message at the recipient") { wire in inboxB.contents() }
        waitUntil(10_000, "proof processed") {
            transport.pump(System.currentTimeMillis(), windowMs = 600)
            store.find("evt-wait")!!.state == DeliveryState.HANDED_TO_TRANSPORT
        }
        assertFalse(node.received.any { it.size > node.maxFrameBytes })
    }
}
