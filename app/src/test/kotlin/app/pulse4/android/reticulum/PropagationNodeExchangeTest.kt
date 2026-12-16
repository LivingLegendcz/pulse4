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

    /**
     * A single-packet deposit can be proven by the node before send() reaches emitEvent(HANDED). A late HANDED
     * would put the outbox item back to HANDED_TO_TRANSPORT (retry in ~1 min instead of 6 h).
     */
    @Test
    fun depositProofThatOvertakesHandedMustLeaveItemStoredInPropagation() {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 1)
        val link = activateLink(bridge, signalledMtu = 32768)
        val contactDest = bridge.addContact(Base64.getEncoder().encodeToString(peerPub64))
        bridge.rawPacketSenderOverride = { pkt ->
            val isDeposit = (pkt[0].toInt() and 0x03) == RnsPacketType.DATA &&
                pkt.copyOfRange(2, 18).contentEquals(link.linkIdBytes) && pkt[18] == RnsContext.NONE
            if (isDeposit) {
                // The PN proves the packet (LXMRouter propagation_packet -> packet.prove()); the TCP reader
                // thread handles the proof while the sending thread is still inside send().
                val h = RnsCrypto.packetHash(pkt)
                bridge.handleIncomingRnsPacketForTest(
                    link.buildUnencryptedLinkPacket(RnsPacketType.PROOF, RnsContext.NONE, h + sign(h))!!,
                )
            }
            true
        }

        bridge.send(contactDest, "{\"k\":\"v\"}", propagated = true, eventId = "evt-race")

        val states = bridge.drainEvents().filterIsInstance<BridgeEvent.Delivery>()
            .filter { it.eventId == "evt-race" }.map { it.state }
        val (store, outbox) = outboxWith("evt-race", contactDest)
        val now = 1_000_000_000L
        states.forEach { outbox.onTransportResult("evt-race", TransportResult.fromBridge(it, null), now) }
        val item = store.find("evt-race")!!
        assertEquals(
            DeliveryState.STORED_IN_PROPAGATION,
            item.state,
            "events=$states -> state=${item.state}, attempts=${item.attempts}, next retry in ${(item.nextAttemptAtMs - now) / 1000}s",
        )
    }

    /**
     * The node-side receiver cancels a stalled deposit Resource with RESOURCE_RCL (Resource.py cancel(), receiver
     * branch; also on CORRUPT). That is a transient failure (LXMF's own client retries), not a refusal.
     */
    @Test
    fun pnSideTransferTimeoutIsNotAPermanentRejection() {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 1)
        val link = activateLink(bridge, signalledMtu = 32768)
        val contactDest = bridge.addContact(Base64.getEncoder().encodeToString(peerPub64))
        val advs = mutableListOf<ByteArray>()
        bridge.rawPacketSenderOverride = { pkt ->
            if (pkt[18] == RnsContext.RESOURCE_ADV) advs += link.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))!!
            true // every other packet (the parts) is lost on the way
        }
        assertTrue(bridge.sendViaLxmfPropagationForTest(contactDest, Random(7).nextBytes(40_000), "evt-stall"))

        // PN accepts the advertisement, then its watchdog gives up waiting for parts.
        val (receiver, _) = RnsResourceReceiver.accept(link, advs.single())!!
        var now = System.currentTimeMillis()
        var cancelPkt: ByteArray? = null
        for (i in 0 until 64) {
            now += 10 * 60_000L
            val out = receiver.checkTimeout(now)
            if (receiver.status == RnsResourceStatus.FAILED) {
                cancelPkt = out.single()
                break
            }
        }
        val rcl = assertNotNull(cancelPkt)
        assertEquals(RnsContext.RESOURCE_RCL, rcl[18])
        bridge.handleIncomingRnsPacketForTest(rcl)

        val failed = bridge.drainEvents().filterIsInstance<BridgeEvent.Delivery>()
            .first { it.eventId == "evt-stall" && it.state == "FAILED" }
        val (store, outbox) = outboxWith("evt-stall", contactDest)
        outbox.onTransportResult("evt-stall", TransportResult.fromBridge(failed.state, failed.reason), now)
        assertNotEquals(
            DeliveryState.FAILED_PERMANENT,
            store.find("evt-stall")!!.state,
            "receiver-side timeout reported as reason=${failed.reason}",
        )
    }

    /** Sends [payload] as a Resource deposit and lets the node cancel it (RESOURCE_RCL); returns the reported reason. */
    private fun depositCancelledByTheNode(bridge: ReticulumBridge, link: RnsLinkSession, contactDest: String, payload: ByteArray): String? {
        val advs = mutableListOf<ByteArray>()
        bridge.rawPacketSenderOverride = { pkt ->
            if (pkt[18] == RnsContext.RESOURCE_ADV) advs += link.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))!!
            true
        }
        assertTrue(bridge.sendViaLxmfPropagationForTest(contactDest, payload, "evt-refused"))
        bridge.handleIncomingRnsPacketForTest(RnsResourceReceiver.buildRejectPacket(link, advs.single())!!)
        return bridge.drainEvents().filterIsInstance<BridgeEvent.Delivery>()
            .first { it.eventId == "evt-refused" && it.state == "FAILED" }.reason
    }

    /** A node whose real limit is lower than announced cancels every attempt: that must not loop for ever. */
    @Test
    fun nodeThatCancelsTheSameDepositThreeTimesInARowIsTreatedAsRefusingIt() {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 1)
        val link = activateLink(bridge, signalledMtu = 32768)
        val contactDest = bridge.addContact(Base64.getEncoder().encodeToString(peerPub64))
        val payload = Random(9).nextBytes(40_000)

        val reasons = List(3) { depositCancelledByTheNode(bridge, link, contactDest, payload) }

        assertEquals(listOf("TRANSFER_CANCELLED_BY_RECEIVER", "TRANSFER_CANCELLED_BY_RECEIVER", TransportResult.REJECTED_BY_NODE), reasons)
        assertTrue(TransportResult.isPermanentFailure(reasons.last()))
        assertEquals(false, TransportResult.isPermanentFailure(reasons.first()))
    }

    /** Captures single-packet deposits and proves them like a node that stored the message. */
    private fun provingNode(bridge: ReticulumBridge, link: RnsLinkSession, deposits: MutableList<ByteArray>) {
        bridge.rawPacketSenderOverride = { pkt ->
            val isDeposit = (pkt[0].toInt() and 0x03) == RnsPacketType.DATA &&
                pkt.copyOfRange(2, 18).contentEquals(link.linkIdBytes) && pkt[18] == RnsContext.NONE
            if (isDeposit) {
                // Deposit envelope = [timestamp, [stored message bytes]]; the node keys its store by those bytes.
                val envelope = MsgPack.decode(link.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))!!).first as List<*>
                deposits += (envelope[1] as List<*>).single() as ByteArray
                val h = RnsCrypto.packetHash(pkt)
                bridge.handleIncomingRnsPacketForTest(
                    link.buildUnencryptedLinkPacket(RnsPacketType.PROOF, RnsContext.NONE, h + sign(h))!!,
                )
            }
            true
        }
    }

    /**
     * The 6 h retry of a message the node already stored must deposit the very same bytes (same transient id), so
     * the node recognises a duplicate instead of keeping one more copy, and no new proof-of-work stamp is computed.
     */
    @Test
    fun retryOfAStoredMessageDepositsTheSameBytesUntilTheRecipientAcknowledges() {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 1)
        val link = activateLink(bridge, signalledMtu = 32768)
        val contactDest = bridge.addContact(Base64.getEncoder().encodeToString(peerPub64))
        val deposits = mutableListOf<ByteArray>()
        provingNode(bridge, link, deposits)

        repeat(3) { bridge.send(contactDest, "{\"k\":\"v\"}", propagated = true, eventId = "evt-retry") }

        assertEquals(3, deposits.size)
        assertTrue(deposits.all { it.contentEquals(deposits.first()) }, "every retry must carry identical bytes")
        val states = bridge.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == "evt-retry" }.map { it.state }
        assertEquals(listOf("STORED", "STORED", "STORED"), states)

        // After the application ACK (or a terminal outbox state) the cached deposit goes away.
        bridge.purgeDepositCache("evt-retry", contactDest)
        bridge.send(contactDest, "{\"k\":\"v\"}", propagated = true, eventId = "evt-retry")
        assertEquals(false, deposits.last().contentEquals(deposits.first()))
    }

    /**
     * RNS gives the initiator the first-hop timeout plus 6 s per hop to get the link proof. The app used to give up
     * after 2.5 s and threw the late proof away, so a mailbox on a slow path never connected.
     */
    @Test
    fun mailboxWhoseLinkProofComesThreeSecondsLateIsStillUsed() {
        val bridge = newBridge()
        announcePn(bridge, stampCost = 8)
        var linkRequests = 0
        var listRequests = 0
        var node: RnsLinkSession? = null
        bridge.rawPacketSenderOverride = { pkt ->
            val type = pkt[0].toInt() and 0x03
            val responder = node
            when {
                type == RnsPacketType.LINKREQUEST -> {
                    linkRequests++
                    val accepted = RnsLinkSession.accept(pkt, propNodeHex, peerEdPriv)!!
                    node = accepted.session
                    Thread {
                        Thread.sleep(3_000)
                        bridge.handleIncomingRnsPacketForTest(accepted.proofPacket)
                    }.start()
                }
                responder == null || type != RnsPacketType.DATA -> Unit
                pkt[18] == RnsContext.LRRTT -> responder.handleLinkRtt(pkt.copyOfRange(19, pkt.size))
                pkt[18] == RnsContext.REQUEST -> {
                    listRequests++
                    responder.decryptLinkPayload(pkt.copyOfRange(19, pkt.size))
                    val reqId = RnsCrypto.packetTruncatedHash(pkt)
                    bridge.handleIncomingRnsPacketForTest(
                        responder.buildEncryptedLinkPacket(RnsContext.RESPONSE, MsgPack.encode(listOf(reqId, emptyList<ByteArray>())))!!,
                    )
                }
            }
            true
        }

        val started = System.currentTimeMillis()
        bridge.syncInbox()
        val tookMs = System.currentTimeMillis() - started

        assertEquals(1, linkRequests, "the pending link must be kept, not replaced")
        assertEquals(1, listRequests, "inbox sync must go on once the late proof arrived (took $tookMs ms)")
        assertTrue(tookMs in 2_500..10_000, "took $tookMs ms")
    }
}
