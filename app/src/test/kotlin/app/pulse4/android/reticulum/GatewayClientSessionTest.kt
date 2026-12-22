package app.pulse4.android.reticulum

import app.pulse4.android.data.Settings
import app.pulse4.android.security.KeyVault
import app.pulse4.android.security.OperationalStateStore
import app.pulse4.android.security.SecretSealer
import app.pulse4.android.security.SecretStore
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * The gateway client of the real [ReticulumBridge] driven over real loopback TCP sockets: switching nodes, network
 * changes and cold starts. `Settings` is backed by the JDBC Room test database, so `gatewayHost` / `gatewayPort`
 * are the production inputs.
 */
class GatewayClientSessionTest {

    /** Minimal HDLC gateway: accepts TCP clients, de-frames what they send, can push frames to the newest client. */
    private class FakeGateway(backlog: Int = 50) : AutoCloseable {
        val server = ServerSocket(0, backlog, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        val clients = CopyOnWriteArrayList<Socket>()
        val packets = CopyOnWriteArrayList<ByteArray>()
        val closedClients = CopyOnWriteArrayList<Socket>()
        @Volatile var accepting = false
        private var acceptThread: Thread? = null

        fun startAccepting() {
            if (accepting) return
            accepting = true
            acceptThread = Thread {
                while (!server.isClosed) {
                    val s = try { server.accept() } catch (_: Exception) { break }
                    clients += s
                    Thread { readLoop(s) }.apply { isDaemon = true; start() }
                }
            }.apply { isDaemon = true; start() }
        }

        private fun readLoop(s: Socket) {
            val frame = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            try {
                val input = s.getInputStream()
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    for (i in 0 until n) {
                        if (buf[i] == RnsCrypto.HDLC_FLAG) {
                            if (frame.size() > 0) packets += RnsCrypto.hdlcUnescape(frame.toByteArray())
                            frame.reset()
                        } else {
                            frame.write(buf[i].toInt())
                        }
                    }
                }
            } catch (_: Exception) {
            }
            closedClients += s
        }

        fun push(packet: ByteArray) {
            val s = clients.last()
            val framed = byteArrayOf(RnsCrypto.HDLC_FLAG) + RnsCrypto.hdlcEscape(packet) + byteArrayOf(RnsCrypto.HDLC_FLAG)
            synchronized(s) {
                s.getOutputStream().write(framed)
                s.getOutputStream().flush()
            }
        }

        override fun close() {
            runCatching { server.close() }
            clients.forEach { runCatching { it.close() } }
        }
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    private fun newBridge(settings: Settings, dir: File, secrets: SecretStore? = null): ReticulumBridge = ReticulumBridge(
        context = null,
        secrets = secrets,
        settings = settings,
        filesDirOverride = dir,
        identitySeedOverride = ByteArray(32) { (it + 1).toByte() },
        propagationNodeOverride = null,
        networkModeOverride = null,
    )

    /** Wraps the bytes like the sealed format does; the key store itself is not what these tests are about. */
    private class PlainSealer : SecretSealer {
        override fun seal(plain: ByteArray): ByteArray = ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOfRange(12, sealed.size - 16)
        override fun hasMasterKey(): Boolean = true
    }

    private class MapOperationalStore : OperationalStateStore {
        private val data = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun delete(key: String) { data.remove(key) }
    }

    /**
     * A phone that has announced before: the proof-of-work stamp of its own announce is stored.
     *
     * A bridge without it announces without a stamp, computes one in the background (about 2^25 hashes on four
     * threads, anything from a second to a minute) and then announces once more, at a moment no test controls.
     * The stamp belongs to the destination, so the one of [newBridge]'s identity is a constant
     * (`RnsStamps.generate(RnsStamps.announceMaterial(dest16, publicKey64, nameHash10), RnsStamps.DESTINATION_VALUE)`).
     */
    private fun secretsWithTheAnnounceStamp(dir: File): SecretStore =
        SecretStore(dir, KeyVault(dir, { null }, PlainSealer()), MapOperationalStore()).also {
            it.put(SecretStore.RNS_ANNOUNCE_STAMP, RnsCrypto.hexToBytes(OWN_DELIVERY_HASH) + RnsCrypto.hexToBytes(OWN_ANNOUNCE_STAMP))
        }

    /**
     * The user switches the gateway while the first connect is still in flight (`Socket.connect` cannot be
     * cancelled). The new job connects to B and publishes its socket; then the stale connect to A completes after
     * all. The stale job publishes its socket without a generation check and its `finally` then clears the shared
     * `tcpSocket` / `tcpWriter` / `isGatewayOnline`, while the live connection to B keeps being read.
     *
     * Slow connect on loopback: A listens with backlog 1 and nobody accepts, so the kernel drops further SYNs until
     * the queue is drained; the client's SYN retransmit (1 s) then completes the handshake.
     */
    @Test
    fun staleConnectFinishingAfterAGatewaySwitchMustNotTakeTheLiveConnectionOffline() = withJdbcRoomDb { db ->
        val dir = Files.createTempDirectory("pulse4-gw-switch").toFile()
        val gatewayA = FakeGateway(backlog = 1)
        val gatewayB = FakeGateway()
        val fillers = mutableListOf<Socket>()
        var bridge: ReticulumBridge? = null
        try {
            // Fill A's accept queue so that the bridge's SYN is dropped until we start accepting.
            for (i in 0 until 16) {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), gatewayA.port), 400)
                    fillers += s
                } catch (_: SocketTimeoutException) {
                    runCatching { s.close() }
                    break
                }
            }
            assertTrue(fillers.size < 16, "could not fill the accept queue of gateway A (needs Linux SYN-drop semantics)")
            gatewayB.startAccepting()

            val settings = Settings(db)
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = gatewayA.port
            val b = newBridge(settings, dir).also { bridge = it }
            b.ensureStarted() // job 1: blocked in connect() to A
            Thread.sleep(300)
            assertEquals(false, b.isGatewayOnline, "connect to A must still be pending")

            // User picks another node: production path is Settings write + applyPropagationNode().
            settings.gatewayPort = gatewayB.port
            b.applyPropagationNode()
            waitUntil(3_000, "bridge online on gateway B") { b.isGatewayOnline && gatewayB.clients.size == 1 }
            assertEquals(gatewayB.port, b.gatewayHealth.value.port)

            // Now A becomes reachable: the stale connect completes on the SYN retransmit.
            val fillerCount = fillers.size
            gatewayA.startAccepting()
            waitUntil(8_000, "stale connect to A completes") { gatewayA.clients.size > fillerCount }
            // The stale job notices the cancellation and closes its socket again.
            waitUntil(8_000, "stale job closes its socket to A") { gatewayA.closedClients.size >= 1 }
            Thread.sleep(300)

            // The live session to B was never closed by either side ...
            assertEquals(0, gatewayB.closedClients.size, "gateway B connection must still be open")
            // ... so the bridge must still be online on B and able to write to it.
            val before = gatewayB.packets.size
            b.sendRnsAnnounce()
            Thread.sleep(300)
            val health = b.gatewayHealth.value
            assertTrue(
                b.isGatewayOnline && gatewayB.packets.size > before && health.port == gatewayB.port,
                "after the stale connect finished: isGatewayOnline=${b.isGatewayOnline}, " +
                    "framesReachedB=${gatewayB.packets.size - before}, health=${health.state} ${health.host}:${health.port} " +
                    "(B is :${gatewayB.port}, A is :${gatewayA.port}), B connection still open=${gatewayB.closedClients.isEmpty()}",
            )
        } finally {
            runCatching { bridge?.stop() }
            fillers.forEach { runCatching { it.close() } }
            gatewayA.close()
            gatewayB.close()
            dir.deleteRecursively()
        }
    }

    private val pnEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { 0x31 }, 0)
    private val pnEdPub: ByteArray = pnEdPriv.generatePublicKey().encoded
    private val pnXPub: ByteArray = X25519PrivateKeyParameters(ByteArray(32) { 0x41 }, 0).generatePublicKey().encoded
    private val pnPub64: ByteArray = pnXPub + pnEdPub

    private fun sign(priv: Ed25519PrivateKeyParameters, data: ByteArray): ByteArray = Ed25519Signer().apply {
        init(true, priv)
        update(data, 0, data.size)
    }.generateSignature()

    private fun destHash(appName: String, pub64: ByteArray): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val ident = sha.digest(pub64).copyOf(16)
        val nameHash = sha.digest(appName.toByteArray(Charsets.UTF_8)).copyOf(10)
        return sha.digest(nameHash + ident).copyOf(16)
    }

    /** Announce as a transport node re-broadcasts it: HEADER_2 / TRANSPORT with the node's transport id. */
    private fun header2Announce(
        appName: String,
        pub64: ByteArray,
        edPriv: Ed25519PrivateKeyParameters,
        transportId: ByteArray,
        appData: ByteArray,
        randomTag: Byte,
    ): ByteArray {
        val sha = MessageDigest.getInstance("SHA-256")
        val nameHash = sha.digest(appName.toByteArray(Charsets.UTF_8)).copyOf(10)
        val dest16 = destHash(appName, pub64)
        val randHash = ByteArray(5) { randomTag } + byteArrayOf(0x00, 0x69, 0x3d, 0x5c, randomTag)
        val sig = sign(edPriv, dest16 + pub64 + nameHash + randHash + appData)
        val flags = RnsCrypto.packetFlags(RnsHeaderType.HEADER_2, RnsTransportType.TRANSPORT, RnsDestType.SINGLE, RnsPacketType.ANNOUNCE)
        return byteArrayOf(flags, 0x01) + transportId + dest16 + byteArrayOf(RnsContext.NONE) + pub64 + nameHash + randHash + sig + appData
    }

    private fun isLinkRequest(p: ByteArray) = (p[0].toInt() and 0x03) == RnsPacketType.LINKREQUEST
    private fun isHeader2(p: ByteArray) = ((p[0].toInt() and 0x40) shr 6) == RnsHeaderType.HEADER_2
    private fun isPathRequestFor(p: ByteArray, dest16: ByteArray): Boolean {
        if (isHeader2(p) || p.size < 19 + 16) return false
        val pathDest = RnsCrypto.hexToBytes(RnsCrypto.PATH_REQUEST_DEST)
        return p.copyOfRange(2, 18).contentEquals(pathDest) && p.copyOfRange(19, 35).contentEquals(dest16)
    }

    /**
     * A default-network callback (a VPN coming up, Wi-Fi joining while the TCP session on cellular lives on) leaves
     * the gateway TCP session untouched, so the learned transport id must stay: without it link requests leave as
     * HEADER_1, which a transport node delivers only to its own local destinations. And if the id is ever missing,
     * a path request must go out even for a destination that is already known.
     */
    @Test
    fun networkChangeWithoutReconnectKeepsTheTransportIdAndAMissingIdIsAskedForAgain() = withJdbcRoomDb { db ->
        val dir = Files.createTempDirectory("pulse4-gw-net").toFile()
        val gateway = FakeGateway()
        var bridge: ReticulumBridge? = null
        try {
            gateway.startAccepting()
            val transportId = ByteArray(16) { (0xA0 + it).toByte() }
            val contactEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { 0x51 }, 0)
            val contactPub64 = X25519PrivateKeyParameters(ByteArray(32) { 0x61 }, 0).generatePublicKey().encoded +
                contactEdPriv.generatePublicKey().encoded

            val settings = Settings(db)
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = gateway.port
            val b = newBridge(settings, dir).also { bridge = it }
            b.ensureStarted()
            val contactDest = b.addContact(Base64.getEncoder().encodeToString(contactPub64))
            val contactDest16 = RnsCrypto.hexToBytes(contactDest)
            waitUntil(5_000, "bridge online") { b.isGatewayOnline && gateway.clients.size == 1 }

            // The gateway answers the path request with the cached announce (HEADER_2 + its transport id).
            gateway.push(header2Announce(LxmfCodec.DELIVERY_APP_NAME, contactPub64, contactEdPriv, transportId, ByteArray(0), 0x06))
            // One announce tells two things, the gateway's transport id first and the contact's key after it
            // (ReticulumBridge.handleIncomingRnsPacket). "Nothing needs to be asked" below holds once both are in.
            waitUntil(5_000, "transport id learned and the contact discovered") {
                b.gatewayTransportId?.contentEquals(transportId) == true && b.routingState.hasDiscoveredDestination(contactDest)
            }

            // Default-network callback fires (ReticulumBridge.registerDefaultNetworkCallback -> exactly this call).
            b.routingState.onNetworkChanged()
            assertEquals(1, gateway.clients.size)
            assertEquals(0, gateway.closedClients.size)
            assertTrue(b.gatewayTransportId?.contentEquals(transportId) == true, "the transport id belongs to the TCP session")

            // With the id known and the contact discovered nothing needs to be asked.
            gateway.packets.clear()
            assertEquals(false, b.requestPathIfNeeded(contactDest))

            // The id is gone (state of a new session before the first announce): ask again although the contact is known.
            b.routingState.updateGatewayTransportId(null)
            assertTrue(b.requestPathIfNeeded(contactDest), "a path request must go out while the transport id is unknown")
            waitUntil(3_000, "path request at the gateway") { gateway.packets.any { isPathRequestFor(it, contactDest16) } }
            assertTrue(gateway.packets.none { isLinkRequest(it) })
        } finally {
            runCatching { bridge?.stop() }
            gateway.close()
            dir.deleteRecursively()
        }
    }

    /**
     * Cold start (WorkManager starts the process for ShareWorker, or the first tick of PulseSyncService):
     * `pump()` calls `bridge.ensureStarted()`, which only launches the gateway connect, and a few milliseconds later
     * `probeRecipient()` reads `isGatewayOnline == false`. The pump then defers every queued item of that recipient
     * by 5 minutes and returns after its 0.5-1.5 s idle window, although the connect completes moments later.
     * Here the TCP handshake takes about 1 s (first SYN dropped, like DNS + handshake on a radio that is waking up).
     */
    @Test
    fun firstPumpAfterAColdStartMustNotDeferTheQueueWhileTheGatewayConnectIsInFlight() = withJdbcRoomDb { db ->
        val dir = Files.createTempDirectory("pulse4-gw-cold").toFile()
        val gateway = FakeGateway(backlog = 1)
        val fillers = mutableListOf<Socket>()
        var bridge: ReticulumBridge? = null
        try {
            for (i in 0 until 16) {
                val s = Socket()
                try {
                    s.connect(InetSocketAddress(InetAddress.getLoopbackAddress(), gateway.port), 400)
                    fillers += s
                } catch (_: SocketTimeoutException) {
                    runCatching { s.close() }
                    break
                }
            }
            assertTrue(fillers.size < 16, "could not fill the accept queue (needs Linux SYN-drop semantics)")

            val settings = Settings(db)
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = gateway.port
            val b = newBridge(settings, dir).also { bridge = it } // not started yet: fresh process
            val store = InMemoryOutboxStore()
            val outbox = OutboxManager(store)
            val transport = ReticulumTransport(b, settings, db, outbox, extraHandlers = { emptyMap() })
            val contactPub64 = X25519PrivateKeyParameters(ByteArray(32) { 0x61 }, 0).generatePublicKey().encoded +
                Ed25519PrivateKeyParameters(ByteArray(32) { 0x51 }, 0).generatePublicKey().encoded
            val contactDest = b.addContact(Base64.getEncoder().encodeToString(contactPub64))
            val now = System.currentTimeMillis()
            store.insert(
                OutboxItem(
                    eventId = "evt-cold", recipient = contactDest, kind = "UPSERT", objectType = "metric",
                    objectId = "o1", objectVersion = 1L, grantId = null, wire = "{\"k\":\"v\"}".toByteArray(), createdAtMs = now,
                ),
            )
            // The gateway is up; it merely answers the handshake a moment later.
            Thread { Thread.sleep(150); gateway.startAccepting() }.apply { isDaemon = true; start() }

            val t0 = System.nanoTime()
            val stats = transport.pump(now, windowMs = 45_000) // exactly ShareWorker's call
            val pumpMs = (System.nanoTime() - t0) / 1_000_000
            waitUntil(8_000, "gateway online") { b.isGatewayOnline }
            val onlineMs = (System.nanoTime() - t0) / 1_000_000
            val item = store.find("evt-cold")!!
            assertTrue(pumpMs >= 900, "the pump must wait for the connect that is in flight (returned after $pumpMs ms)")
            assertTrue(
                stats.sent == 1 || item.nextAttemptAtMs - now <= 60_000L,
                "cold-start pump (45 s window) returned after $pumpMs ms with sent=${stats.sent}; the gateway was online " +
                    "$onlineMs ms after the pump started; the queued item is ${item.state} and deferred by " +
                    "${(item.nextAttemptAtMs - now) / 1000} s",
            )
        } finally {
            runCatching { bridge?.stop() }
            fillers.forEach { runCatching { it.close() } }
            gateway.close()
            dir.deleteRecursively()
        }
    }

    private fun isAnnounce(p: ByteArray) = p.isNotEmpty() && (p[0].toInt() and 0x03) == RnsPacketType.ANNOUNCE
    private fun FakeGateway.announceCount(): Int = packets.count { isAnnounce(it) }

    /**
     * The own announce used to be sent only when the TCP session was established. On a session that lasts for hours
     * it is repeated: periodically, and earlier when a path request for a contact stayed unanswered.
     */
    @Test
    fun ownAnnounceIsRepeatedDuringALongSessionAndAfterAnUnansweredContactPathRequest() = withJdbcRoomDb { db ->
        val dir = Files.createTempDirectory("pulse4-gw-reannounce").toFile()
        val gateway = FakeGateway()
        var bridge: ReticulumBridge? = null
        try {
            gateway.startAccepting()
            val settings = Settings(db)
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = gateway.port
            val b = newBridge(settings, dir, secretsWithTheAnnounceStamp(dir)).also { bridge = it }
            b.ensureStarted()
            waitUntil(5_000, "initial announce reaches the gateway") { b.isGatewayOnline && gateway.announceCount() >= 1 }
            // The times below are made up, hours ahead. An announce the bridge sends on its own in the meantime (the
            // one that follows a stamp computed in the background) would count here and restart the schedule at the
            // real time, so the initial announce has to carry the stamp already.
            val first = RnsAnnounceParser.parse(gateway.packets.first { isAnnounce(it) })
            assertEquals(OWN_DELIVERY_HASH, first?.destinationHash, "the test identity changed: OWN_ANNOUNCE_STAMP needs computing again")
            assertNotNull(first?.stamp, "the initial announce does not carry the stored stamp, so one is being computed in the background")
            Thread.sleep(200)
            val initial = gateway.announceCount()
            val t0 = System.currentTimeMillis()

            assertEquals(false, b.reannounceIfDue(t0 + 60_000), "one minute into the session nothing is repeated")
            assertEquals(true, b.reannounceIfDue(t0 + OwnAnnounceSchedule.INTERVAL_MS + 1_000))
            waitUntil(3_000, "periodic re-announce reaches the gateway") { gateway.announceCount() == initial + 1 }

            // A contact whose path request stays unanswered: one early repeat, then quiet again for this contact.
            val other = ReticulumBridge(
                context = null, secrets = null, settings = null, filesDirOverride = Files.createTempDirectory("pulse4-gw-peer").toFile(),
                identitySeedOverride = ByteArray(32) { (it + 77).toByte() }, propagationNodeOverride = null,
                networkModeOverride = { app.pulse4.android.data.NetworkMode.MANUAL },
            )
            val contact = b.addContact(other.ensureStarted().publicKeyB64)
            other.stop()
            b.requestPathIfNeeded(contact, force = true)
            val t1 = t0 + OwnAnnounceSchedule.INTERVAL_MS + 1_000 // time of the last announce
            assertEquals(false, b.reannounceIfDue(t1 + 60_000), "too soon after the last announce")
            val t2 = t1 + OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS + 1_000
            assertEquals(true, b.reannounceIfDue(t2))
            waitUntil(3_000, "early re-announce reaches the gateway") { gateway.announceCount() == initial + 2 }
            b.requestPathIfNeeded(contact, force = true)
            assertEquals(false, b.reannounceIfDue(t2 + 2 * OwnAnnounceSchedule.UNANSWERED_MIN_GAP_MS))
        } finally {
            runCatching { bridge?.stop() }
            gateway.close()
            dir.deleteRecursively()
        }
    }

    private companion object {
        /** lxmf.delivery destination of [newBridge]'s identity (seed 1..32) and a stamp of its announce, value 25.66. */
        const val OWN_DELIVERY_HASH = "dfec0680e27410695437122468cb9116"
        const val OWN_ANNOUNCE_STAMP = "1fbf584c1641e522f0e8dcc061af"
    }
}
