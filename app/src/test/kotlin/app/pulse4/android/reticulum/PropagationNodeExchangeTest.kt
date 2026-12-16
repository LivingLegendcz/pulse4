package app.pulse4.android.reticulum

import app.pulse4.android.data.NetworkMode
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.TransportResult
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * Deposits to and downloads from the mailbox (LXMF propagation node): delivery semantics and `/get` liveness of
 * [ReticulumBridge] against a fake node that behaves like LXMF 1.3.2 / RNS 1.6.2.
 */
class PropagationNodeExchangeTest {

    private lateinit var tempDir: File
    private var propNodeHex: String = "aa".repeat(16)
    private val bridges = mutableListOf<ReticulumBridge>()
    private val peerEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { 0x31 }, 0)
    private val peerEdPub: ByteArray = peerEdPriv.generatePublicKey().encoded
    private val peerXPub: ByteArray = X25519PrivateKeyParameters(ByteArray(32) { 0x41 }, 0).generatePublicKey().encoded
    private val peerPub64: ByteArray = peerXPub + peerEdPub

    @BeforeTest
    fun setUp() {
        tempDir = Files.createTempDirectory("pulse4-pn-exchange").toFile()
    }

    @AfterTest
    fun tearDown() {
        bridges.forEach { runCatching { it.stop() } }
        tempDir.deleteRecursively()
    }

    private fun newBridge(): ReticulumBridge {
        val dir = File(tempDir, "b${bridges.size}").apply { mkdirs() }
        val b = ReticulumBridge(
            context = null,
            secrets = null,
            settings = null,
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (it + 1).toByte() },
            propagationNodeOverride = { propNodeHex },
            networkModeOverride = { NetworkMode.MANUAL },
        )
        bridges += b
        b.ensureStarted()
        b.setGatewayOnlineForTest(true)
        return b
    }

    private fun announcePn(bridge: ReticulumBridge, stampCost: Int) {
        val sha = MessageDigest.getInstance("SHA-256")
        val ident = sha.digest(peerPub64).copyOf(16)
        val nameHash = sha.digest(LxmfCodec.PROPAGATION_APP_NAME.toByteArray(Charsets.UTF_8)).copyOf(10)
        val dest16 = sha.digest(nameHash + ident).copyOf(16)
        propNodeHex = RnsCrypto.bytesToHex(dest16)
        val randHash = ByteArray(10) { 0x05 }
        val appData = MsgPack.encode(
            listOf(
                false, 1700000000L, true, 256L, 10240L,
                listOf(stampCost, 0, 16), emptyMap<Any?, Any?>(), listOf(stampCost.toDouble(), 0, 16),
            ),
        )
        val signed = dest16 + peerPub64 + nameHash + randHash + appData
        val sig = sign(signed)
        val flags = RnsCrypto.packetFlags(RnsHeaderType.HEADER_1, RnsTransportType.BROADCAST, RnsDestType.SINGLE, RnsPacketType.ANNOUNCE)
        bridge.handleIncomingRnsPacketForTest(
            byteArrayOf(flags, 0x00) + dest16 + byteArrayOf(RnsContext.NONE) + peerPub64 + nameHash + randHash + sig + appData,
        )
    }

    private fun sign(data: ByteArray): ByteArray = Ed25519Signer().apply {
        init(true, peerEdPriv)
        update(data, 0, data.size)
    }.generateSignature()

    /** PN answers the link request; [signalledMtu] is what the PN puts into its LRPROOF signalling bytes. */
    private fun activateLink(bridge: ReticulumBridge, signalledMtu: Int): RnsLinkSession {
        val link = RnsLinkSession(propNodeHex, peerPub64, offeredMtu = 32768)
        val sig3 = RnsCrypto.encodeSignalling(signalledMtu, RnsLinkMode.AES256_CBC)
        assertNotNull(link.handleLinkProof(sign(link.linkIdBytes + peerXPub + peerEdPub + sig3) + peerXPub + sig3))
        bridge.setPropagationLinkForTest(link)
        return link
    }

    private fun outboxWith(eventId: String, recipient: String): Pair<InMemoryOutboxStore, OutboxManager> {
        val store = InMemoryOutboxStore()
        store.insert(
            OutboxItem(
                eventId = eventId, recipient = recipient, kind = "UPSERT", objectType = "metric",
                objectId = "o1", objectVersion = 1L, grantId = null, wire = ByteArray(16), createdAtMs = 0L,
            ),
        )
        return store to OutboxManager(store)
    }

    /** Fake PN on a link with [signalledMtu]: lists [listed], serves what is asked for, deletes what the client has. */
    private inner class FakeMailbox(val bridge: ReticulumBridge, signalledMtu: Int, stored: Int, private val servePerRequest: Int = Int.MAX_VALUE) {
        val link = activateLink(bridge, signalledMtu)
        val messages = LinkedHashMap<String, ByteArray>()
        val phase2Requests = ArrayList<Pair<Int, Int>>()
        val limitsKb = ArrayList<Int>()
        var largestRequest = 0

        init {
            repeat(stored) { i ->
                // Not decryptable by the client: it must still be purged (audit H-7), which is all this test needs.
                val body = ByteArray(96) { (i * 7 + it).toByte() }
                messages[RnsCrypto.bytesToHex(LxmfStamper.transientId(body))] = body
            }
            bridge.rawPacketSenderOverride = { pkt ->
                if (pkt[18] == RnsContext.REQUEST) answer(pkt)
                true
            }
        }

        private fun answer(pkt: ByteArray) {
            val plain = link.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))!!
            largestRequest = maxOf(largestRequest, plain.size)
            val data = (MsgPack.decode(plain).first as List<*>)[2] as List<*>
            val wants = (data[0] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val haves = (data[1] as? List<*>)?.map { RnsCrypto.bytesToHex(it as ByteArray) }
            val value: Any = if (wants == null && haves == null) {
                messages.keys.map { RnsCrypto.hexToBytes(it) }
            } else {
                phase2Requests += (wants?.size ?: 0) to (haves?.size ?: 0)
                (data.getOrNull(2) as? Number)?.let { limitsKb += it.toInt() }
                haves.orEmpty().forEach { messages.remove(it) }
                wants.orEmpty().mapNotNull { messages[it] }.take(servePerRequest)
            }
            val reqId = RnsCrypto.packetTruncatedHash(pkt)
            bridge.handleIncomingRnsPacketForTest(
                link.buildEncryptedLinkPacket(RnsContext.RESPONSE, MsgPack.encode(listOf(reqId, value)))!!,
            )
        }
    }

    private fun mailbox(signalledMtu: Int, stored: Int, servePerRequest: Int = Int.MAX_VALUE): FakeMailbox {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 8)
        return FakeMailbox(bridge, signalledMtu, stored, servePerRequest)
    }

    /**
     * On a link negotiated at MTU 500 (mailbox reached over a hop without link MTU discovery: UDP, I2P, LoRa) one
     * `/get` request carries at most 11 ids. A larger request used to be dropped silently, for good.
     */
    @Test
    fun inboxSyncOnAnMtu500LinkWorksWithMoreIdsThanFitOneRequest() {
        val pn = mailbox(signalledMtu = 500, stored = 2)
        assertEquals(431, pn.link.mdu)
        repeat(30) { i -> pn.bridge.addPendingPurgeIdForTest("%064x".format(i + 1)) }

        pn.bridge.syncInbox()

        assertTrue(pn.largestRequest <= 431, "request of ${pn.largestRequest} B does not fit the link")
        assertTrue(pn.phase2Requests.all { (w, h) -> w + h <= 11 }, "requests: ${pn.phase2Requests}")

        assertTrue(pn.messages.isEmpty(), "the new message was not downloaded: ${pn.phase2Requests}")
        assertTrue(pn.bridge.pendingPurgeIdsSnapshotForTest().isEmpty())
        assertTrue(pn.phase2Requests.first().first >= 1, "the first round must already ask for the new message")
    }

    /** One sync drains a long backlog in rounds of at most 32 and deletes downloaded messages in the same run. */
    @Test
    fun oneInboxSyncDrainsAHundredWaitingMessagesAndPurgesThemRightAway() {
        val pn = mailbox(signalledMtu = 32768, stored = 100)

        pn.bridge.syncInbox()

        assertTrue(pn.messages.isEmpty(), "node still holds ${pn.messages.size} messages")
        assertTrue(pn.bridge.pendingPurgeIdsSnapshotForTest().isEmpty())
        assertTrue(pn.phase2Requests.all { it.first <= LxmfInboxBatch.MAX_WANTS })
    }

    /** The node leaves out what does not fit its response limit; those messages are asked for again in the same run. */
    @Test
    fun messagesTheNodeLeftOutOfAResponseAreRequestedAgain() {
        val pn = mailbox(signalledMtu = 32768, stored = 20, servePerRequest = 6)

        pn.bridge.syncInbox()

        assertTrue(pn.messages.isEmpty(), "node still holds ${pn.messages.size} messages after ${pn.phase2Requests}")
    }

    @Test
    fun inboxSyncStopsAskingForMoreWhenItsTimeBudgetIsSpentButStillPurgesWhatItDownloaded() {
        val pn = mailbox(signalledMtu = 32768, stored = 100)

        pn.bridge.syncInbox(budgetMs = 0L)

        assertEquals(100, pn.messages.size, "nothing may be downloaded without a budget")
        pn.bridge.addPendingPurgeIdForTest(pn.messages.keys.first())
        pn.bridge.syncInbox(budgetMs = 0L)
        assertEquals(99, pn.messages.size)
    }

    /**
     * The download limit is the client's own (like LXMF's DELIVERY_LIMIT), not the node's per-message limit for
     * peer sync: a node with a low limit accepts large deposits, which the recipient could then never download.
     */
    @Test
    fun downloadLimitCoversTheLargestMessageOfTheAppWhateverTheNodeAnnounces() {
        val pn = mailbox(signalledMtu = 32768, stored = 3) // announcePn(): per-message limit 256 KB
        pn.bridge.syncInbox()
        assertTrue(pn.limitsKb.isNotEmpty() && pn.limitsKb.all { it == 1000 }, "limits: ${pn.limitsKb}")
    }
}
