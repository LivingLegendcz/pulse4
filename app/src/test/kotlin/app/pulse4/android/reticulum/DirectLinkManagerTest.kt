package app.pulse4.android.reticulum

import app.pulse4.sync.TransportReasons
import java.security.MessageDigest
import java.util.Base64
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Direct delivery between two contacts over an RNS Link: both link roles of [DirectLinkManager] are wired back to
 * back through an in-memory network that can drop packets, cap the frame size and strip the link-MTU signalling
 * the way a transport node does on a hop without MTU discovery.
 */
class DirectLinkManagerTest {

    private class Net {
        val peers = ArrayList<Peer>()
        private val queue = ArrayDeque<Pair<Peer, ByteArray>>()
        var offsetMs = 0L
        var stripSignalling = false
        var maxFrameBytes = Int.MAX_VALUE
        var drop: (from: Peer, packetType: Int, context: Byte) -> Boolean = { _, _, _ -> false }
        val sent = ArrayList<Triple<Peer, Int, Byte>>()

        fun now(): Long = System.currentTimeMillis() + offsetMs

        fun send(from: Peer, raw: ByteArray): Boolean {
            queue.addLast(from to raw)
            return true
        }

        /** Delivers queued packets (and whatever they trigger) until the network is quiet. */
        fun flush() {
            var guard = 0
            while (queue.isNotEmpty()) {
                check(++guard < 100_000) { "packet storm" }
                val (from, packet) = queue.removeFirst()
                val flags = packet[0].toInt() and 0xFF
                val packetType = flags and 0x03
                val destOffset = if (flags and 0x40 != 0) 18 else 2
                val context = packet[destOffset + 16]
                sent += Triple(from, packetType, context)
                if (packet.size > maxFrameBytes || drop(from, packetType, context)) continue
                // A transport node strips the signalling of a link request when the next hop has no MTU discovery.
                val raw = if (stripSignalling && packetType == RnsPacketType.LINKREQUEST) packet.copyOf(packet.size - 3) else packet
                val destHex = RnsCrypto.bytesToHex(raw.copyOfRange(destOffset, destOffset + 16))
                val payload = raw.copyOfRange(destOffset + 17, raw.size)
                for (to in peers) {
                    if (to !== from) to.manager.handlePacket(raw, packetType, destHex, context, payload)
                }
            }
        }

        fun count(from: Peer, packetType: Int, context: Byte? = null): Int =
            sent.count { it.first === from && it.second == packetType && (context == null || it.third == context) }
    }

    private class Peer(seed: Int, private val net: Net) : DirectLinkManager.Env {
        private val seedBytes = ByteArray(32) { (seed + it).toByte() }
        val edPriv = Ed25519PrivateKeyParameters(seedBytes, 0)
        val pub64: ByteArray = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seedBytes), 0)
            .generatePublicKey().encoded + edPriv.generatePublicKey().encoded
        val hash: String = ReticulumBridge.derivePrimaryDeliveryHash(Base64.getEncoder().encodeToString(pub64))
        val contacts = HashMap<String, ByteArray>()
        val payloads = ArrayList<Pair<String, ByteArray>>()
        val linked = ArrayList<Pair<String, Boolean>>()
        val unanswered = ArrayList<String>()
        val pathRequests = ArrayList<String>()
        var transportId: ByteArray? = ByteArray(16) { 0x7A }
        val manager = DirectLinkManager(this, net::now)

        init {
            net.peers += this
        }

        fun knows(other: Peer) {
            contacts[other.hash] = other.pub64
        }

        override fun sendPacket(raw: ByteArray): Boolean = net.send(this, raw)
        override fun ownDeliveryHash(): String = hash
        override fun ownPublicKey64(): ByteArray = pub64
        override fun ownSigningKey(): Ed25519PrivateKeyParameters = edPriv
        override fun contactPublicKey(peerHash: String): ByteArray? = contacts[peerHash]
        override fun contactHashOf(pub64: ByteArray): String? = contacts.entries.firstOrNull { it.value.contentEquals(pub64) }?.key
        override fun gatewayTransportId(): ByteArray? = transportId
        override fun linkCostFor(peerHash: String): Double = 0.0

        override fun requestPath(peerHash: String) {
            pathRequests += peerHash
        }

        override fun onPayload(peerHash: String, data: ByteArray) {
            payloads += peerHash to data
        }

        override fun onPeerLinked(peerHash: String, inbound: Boolean) {
            linked += peerHash to inbound
        }

        override fun onLinkUnanswered(peerHash: String) {
            unanswered += peerHash
        }

        override fun onLinksChanged() = Unit
    }

    private class Result {
        val calls = ArrayList<Pair<Boolean, String?>>()
        val callback: (Boolean, String?) -> Unit = { delivered, reason -> calls += delivered to reason }
    }

    private val net = Net()
    private val alice = Peer(0x11, net)
    private val bob = Peer(0x52, net)

    private fun pair() {
        alice.knows(bob)
        bob.knows(alice)
    }

    /** Alice has heard Bob's announce in this gateway session and brings the link up. */
    private fun link() {
        pair()
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        assertFalse(alice.manager.warmUp(bob.hash), "the link needs a round trip")
        net.flush()
        assertTrue(alice.manager.hasUsableLink(bob.hash))
        assertTrue(bob.manager.hasUsableLink(alice.hash), "the responder can use the link once the initiator identified")
    }

    @Test
    fun smallMessageTravelsAsOneLinkPacketAndIsReportedOnlyAfterTheRecipientProvedIt() {
        link()
        assertEquals(listOf(bob.hash to false), alice.linked)
        assertEquals(listOf(alice.hash to true), bob.linked)

        val message = Random(1).nextBytes(300)
        val result = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-1", message, result.callback))
        assertTrue(result.calls.isEmpty(), "written to the socket is not delivered")
        net.flush()

        assertEquals(1, bob.payloads.size)
        assertEquals(alice.hash, bob.payloads[0].first)
        assertContentEquals(message, bob.payloads[0].second)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), result.calls)
        assertEquals(0, net.count(alice, RnsPacketType.DATA, RnsContext.RESOURCE_ADV), "300 B fits one link packet")
    }

    @Test
    fun largeMessageTravelsAsResourceAlsoOverALinkWhoseMtuSignallingWasStripped() {
        net.stripSignalling = true
        link()
        val message = Random(2).nextBytes(40_000)
        val result = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-big", message, result.callback))
        net.flush()

        assertEquals(1, bob.payloads.size)
        assertContentEquals(message, bob.payloads[0].second)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), result.calls)
        assertTrue(net.count(alice, RnsPacketType.DATA, RnsContext.RESOURCE) > 80, "MDU 431 B means many parts")
    }

    @Test
    fun noFrameOfADeliveryExceedsTheMtuTheLinkNegotiated() {
        net.stripSignalling = true
        net.maxFrameBytes = 500
        link()
        val result = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-mtu", Random(3).nextBytes(6_000), result.callback))
        net.flush()
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), result.calls, "a 500 B path must still deliver")
        assertEquals(1, bob.payloads.size)
    }

    @Test
    fun recipientAnswersOverTheSameLink() {
        link()
        val reply = Random(4).nextBytes(80_000)
        val result = Result()
        assertTrue(bob.manager.deliver(alice.hash, "ack-1", reply, result.callback))
        net.flush()
        assertEquals(1, alice.payloads.size)
        assertEquals(bob.hash, alice.payloads[0].first)
        assertContentEquals(reply, alice.payloads[0].second)
        assertEquals(listOf<Pair<Boolean, String?>>(true to null), result.calls)
        assertEquals(0, net.count(bob, RnsPacketType.LINKREQUEST), "no second link is opened for the answer")
    }

    @Test
    fun withoutAKnownPathTheGatewayIsAskedAndTheLinkOpensWhenTheAnnounceArrives() {
        pair()
        assertFalse(alice.manager.warmUp(bob.hash))
        net.flush()
        assertEquals(listOf(bob.hash), alice.pathRequests)
        assertEquals(0, net.count(alice, RnsPacketType.LINKREQUEST))
        assertFalse(alice.manager.warmUp(bob.hash))
        assertEquals(1, alice.pathRequests.size, "path requests are rate limited")

        alice.manager.onContactAnnounced(bob.hash, hops = 2, live = false)
        net.flush()
        assertTrue(alice.manager.hasUsableLink(bob.hash))
    }

    @Test
    fun linkRequestIsNotSentWithoutTheTransportIdOfTheGateway() {
        pair()
        alice.transportId = null
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        assertFalse(alice.manager.warmUp(bob.hash))
        net.flush()
        assertEquals(0, net.count(alice, RnsPacketType.LINKREQUEST), "a node forwards only HEADER_2 packets")
        assertEquals(listOf(bob.hash), alice.pathRequests, "the answer to a path request carries the transport id")
    }

    @Test
    fun initiatorWhoIsNotAContactGetsNoDataThroughAndTheLinkIsClosed() {
        alice.knows(bob) // Bob does not know Alice
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertFalse(bob.manager.hasLinks(), "identified, but not a contact: the responder closes the link")
        assertTrue(bob.linked.isEmpty())
        assertFalse(alice.manager.hasUsableLink(bob.hash), "the initiator saw the LINKCLOSE")
    }

    @Test
    fun dataOnALinkWhoseInitiatorHasNotIdentifiedIsIgnoredAndTheLinkExpires() {
        pair()
        net.drop = { from, _, context -> from === alice && context == RnsContext.LINKIDENTIFY }
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertTrue(alice.manager.hasUsableLink(bob.hash))
        val result = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-anon", Random(5).nextBytes(200), result.callback))
        net.flush()
        assertTrue(bob.payloads.isEmpty(), "nothing is accepted from an unidentified initiator")
        assertTrue(result.calls.isEmpty(), "and nothing is proven")

        net.offsetMs += DirectLinkManager.IDENTIFY_GRACE_MS + 1_000
        bob.manager.tick()
        net.flush()
        assertFalse(bob.manager.hasLinks())
        assertEquals(listOf<Pair<Boolean, String?>>(false to TransportReasons.DIRECT_LINK_CLOSED), result.calls)
    }

    @Test
    fun unansweredLinkRequestIsNotRepeatedForAMinuteAndOnlyThenAllowsTheUnconfirmedLegacyPacket() {
        pair()
        net.drop = { from, packetType, _ -> from === alice && packetType == RnsPacketType.LINKREQUEST }
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertTrue(alice.manager.isConnecting(bob.hash))
        assertFalse(alice.manager.legacyFallbackAllowed(bob.hash), "an attempt in flight says nothing yet")

        net.offsetMs += DirectLinkManager.establishmentTimeoutMs(1) + 100
        assertFalse(alice.manager.tick(), "the pending link is gone")
        assertEquals(listOf(bob.hash), alice.unanswered)
        assertTrue(alice.manager.legacyFallbackAllowed(bob.hash))
        val started = System.nanoTime()
        assertFalse(alice.manager.awaitLink(bob.hash, 5_000))
        assertTrue((System.nanoTime() - started) / 1_000_000 < 1_000, "no waiting while the retry pause lasts")
        assertEquals(1, net.count(alice, RnsPacketType.LINKREQUEST))

        net.offsetMs += DirectLinkManager.RETRY_AFTER_FAILURE_MS + 100
        net.drop = { _, _, _ -> false }
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertTrue(alice.manager.hasUsableLink(bob.hash))
        assertFalse(alice.manager.legacyFallbackAllowed(bob.hash), "a peer that linked once never gets raw packets again")
        alice.manager.closeAll(sendClose = false)
        assertFalse(alice.manager.legacyFallbackAllowed(bob.hash))
    }

    @Test
    fun liveAnnounceEndsTheRetryPause() {
        pair()
        net.drop = { from, packetType, _ -> from === alice && packetType == RnsPacketType.LINKREQUEST }
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        alice.manager.warmUp(bob.hash)
        net.flush()
        net.offsetMs += DirectLinkManager.establishmentTimeoutMs(1) + 100
        alice.manager.tick()
        net.drop = { _, _, _ -> false }

        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        assertFalse(alice.manager.warmUp(bob.hash))
        net.flush()
        assertFalse(alice.manager.hasUsableLink(bob.hash), "an answer to our own path request proves nothing new")

        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = true)
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertTrue(alice.manager.hasUsableLink(bob.hash))
    }

    @Test
    fun missingProofFailsTheDeliveryAndDropsTheLink() {
        link()
        net.drop = { from, packetType, _ -> from === bob && packetType == RnsPacketType.PROOF }
        val result = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-lost", Random(6).nextBytes(100), result.callback))
        net.flush()
        assertTrue(result.calls.isEmpty())

        net.offsetMs += DirectLinkManager.MIN_PROOF_TIMEOUT_MS + 1_000
        alice.manager.tick()
        assertEquals(listOf<Pair<Boolean, String?>>(false to TransportReasons.DIRECT_PROOF_TIMEOUT), result.calls)
        assertFalse(alice.manager.hasUsableLink(bob.hash))
    }

    @Test
    fun endOfTheGatewaySessionFailsWhatWasInFlightExactlyOnce() {
        link()
        net.drop = { from, _, _ -> from === bob }
        val small = Result()
        val big = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-a", Random(7).nextBytes(100), small.callback))
        assertTrue(alice.manager.deliver(bob.hash, "evt-b", Random(8).nextBytes(100_000), big.callback))
        net.flush()
        alice.manager.closeAll(sendClose = false)
        alice.manager.closeAll(sendClose = false)
        assertEquals(listOf<Pair<Boolean, String?>>(false to TransportReasons.DIRECT_LINK_CLOSED), small.calls)
        assertEquals(listOf<Pair<Boolean, String?>>(false to TransportReasons.DIRECT_LINK_CLOSED), big.calls)
        assertFalse(alice.manager.hasLinks())
        assertFalse(alice.manager.deliver(bob.hash, "evt-c", ByteArray(10), Result().callback), "no link, no delivery")
    }

    @Test
    fun sameEventIsNotSentTwiceWhileItsTransferIsStillRunning() {
        link()
        net.drop = { from, _, context -> from === bob && context == RnsContext.RESOURCE_REQ }
        val first = Result()
        val second = Result()
        assertTrue(alice.manager.deliver(bob.hash, "evt-dup", Random(9).nextBytes(100_000), first.callback))
        net.flush()
        assertTrue(alice.manager.deliver(bob.hash, "evt-dup", Random(9).nextBytes(100_000), second.callback))
        net.flush()
        assertEquals(1, net.count(alice, RnsPacketType.DATA, RnsContext.RESOURCE_ADV))
        assertTrue(second.calls.isEmpty(), "the running transfer reports the result")
    }

    @Test
    fun linkRequestFloodIsRateLimitedAndUnidentifiedLinksAreCapped() {
        pair()
        val ownHash = bob.hash
        repeat(DirectLinkManager.MAX_LINK_REQUESTS_PER_WINDOW + 20) {
            val request = RnsLinkSession(ownHash, bob.pub64).buildLinkRequestPacket(ByteArray(16) { 1 })
            bob.manager.handlePacket(request, RnsPacketType.LINKREQUEST, ownHash, RnsContext.NONE, request.copyOfRange(35, request.size))
        }
        net.flush()
        assertEquals(DirectLinkManager.MAX_LINK_REQUESTS_PER_WINDOW, net.count(bob, RnsPacketType.PROOF, RnsContext.LRPROOF))

        // A real contact still gets through: the oldest unidentified links make room.
        net.offsetMs += DirectLinkManager.LINK_REQUEST_WINDOW_MS + 1
        alice.manager.onContactAnnounced(bob.hash, hops = 1, live = false)
        alice.manager.warmUp(bob.hash)
        net.flush()
        assertTrue(bob.manager.hasUsableLink(alice.hash))
    }

    @Test
    fun unusedLinkStaysAliveByKeepaliveAndIsClosedByItsInitiatorWhenIdle() {
        link()
        var elapsed = 0L
        while (elapsed < DirectLinkManager.OUTBOUND_IDLE_MS - 4_000) {
            net.offsetMs += 2_000
            elapsed += 2_000
            alice.manager.tick()
            bob.manager.tick()
            net.flush()
        }
        assertTrue(alice.manager.hasUsableLink(bob.hash), "keepalive in both directions keeps the link up")
        assertTrue(net.count(alice, RnsPacketType.DATA, RnsContext.KEEPALIVE) >= 10)
        assertEquals(net.count(alice, RnsPacketType.DATA, RnsContext.KEEPALIVE), net.count(bob, RnsPacketType.DATA, RnsContext.KEEPALIVE))

        net.offsetMs += 6_000
        alice.manager.tick()
        net.flush()
        assertFalse(alice.manager.hasLinks())
        assertFalse(bob.manager.hasLinks(), "LINKCLOSE reached the recipient")
        assertNull(bob.payloads.firstOrNull())
    }

    @Test
    fun linkWhosePeerWentSilentIsDropped() {
        link()
        net.drop = { from, _, _ -> from === bob }
        var elapsed = 0L
        while (elapsed < 40_000) {
            net.offsetMs += 2_000
            elapsed += 2_000
            alice.manager.tick()
            net.flush()
        }
        assertFalse(alice.manager.hasLinks(), "no answer to keepalive for twice the interval plus grace")
    }

    @Test
    fun removedContactLosesItsLinks() {
        link()
        bob.contacts.clear()
        bob.manager.closePeer(alice.hash)
        net.flush()
        assertFalse(bob.manager.hasLinks())
        assertFalse(alice.manager.hasUsableLink(bob.hash))
    }

    @Test
    fun establishmentTimeoutFollowsTheReferenceFormula() {
        // RNS.Link: first hop timeout (6 s) + 6 s per hop; the announce byte counts the hops up to the gateway.
        assertEquals(18_000L, DirectLinkManager.establishmentTimeoutMs(1))
        assertEquals(30_000L, DirectLinkManager.establishmentTimeoutMs(3))
        assertEquals(12_000L, DirectLinkManager.establishmentTimeoutMs(0))
    }
}
