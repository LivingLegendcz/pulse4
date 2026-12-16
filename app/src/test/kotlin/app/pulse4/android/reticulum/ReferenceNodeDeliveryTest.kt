package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.PLog
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Wire
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.Properties
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.LinkedBlockingQueue
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.junit.Assume.assumeTrue

/**
 * The real [ReticulumBridge] against real reference nodes (RNS 1.6.2 / LXMF 1.3.2): delivery between two phones,
 * deposits and inbox sync over paths that contain a hop without link-MTU discovery and over a slow path.
 *
 * Topology (two `python -I topo.py` processes of the review harness, see docs of the test run in the fix report):
 *
 *   phone --TCP--> node G ("public gateway", transport) --UDPInterface--> node N (transport + LXMF propagation node)
 *   phone --TCP--> node N
 *
 * The UDP hop stands for every interface without link-MTU discovery (UDP, I2P, RNode/LoRa, serial, KISS, pipe).
 * The tests are skipped unless the topology is running: env PULSE4_VERIFY_TOPO = path of its topo.properties
 * (keys g.port, n.port, prop.hash, n.dir, g.dir).
 */
class ReferenceNodeDeliveryTest {

    private class Topo(val gPort: Int, val nPort: Int, val prop: String, val nDir: File, val gDir: File)

    private fun topo(): Topo {
        val path = System.getenv("PULSE4_VERIFY_TOPO")
        assumeTrue("reference topology is not running (PULSE4_VERIFY_TOPO is not set)", path != null)
        val f = File(path!!)
        assumeTrue("reference topology is not running ($path)", f.isFile)
        val p = Properties().apply { f.inputStream().use { load(it) } }
        return Topo(
            gPort = p.getProperty("g.port").toInt(),
            nPort = p.getProperty("n.port").toInt(),
            prop = p.getProperty("prop.hash"),
            nDir = File(p.getProperty("n.dir")),
            gDir = File(p.getProperty("g.dir")),
        )
    }

    private fun state(dir: File, key: String): String {
        repeat(20) {
            val v = runCatching {
                Properties().apply { File(dir, "state.properties").inputStream().use { load(it) } }.getProperty(key)
            }.getOrNull()
            if (v != null) return v
            Thread.sleep(100)
        }
        return ""
    }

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

    private fun seed(b: Int) = ByteArray(32) { (b + it).toByte() }

    /** Same derivation as ReticulumBridge.ensureStartedLocked(): X25519 from SHA-256(seed), Ed25519 from the seed. */
    private fun pub64B64(seed: ByteArray): String {
        val ed = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
        return Base64.getEncoder().encodeToString(x + ed)
    }

    private fun bridge(db: AppDatabase, port: Int, pn: String?, seed: ByteArray): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-refnode").toFile().also { dirs += it }
        val settings = Settings(db)
        settings.gatewayHost = "127.0.0.1"
        settings.gatewayPort = port
        settings.propagationNode = pn ?: ""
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
        val info = b.ensureStarted()
        assertEquals(pub64B64(seed), info.publicKeyB64)
        waitUntil(15_000, "gateway online on :$port") { b.isGatewayOnline }
        return b
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(50)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    /** Ask the gateway for a path until the announce of [destHex] has been received and verified. */
    private fun awaitDiscovered(b: ReticulumBridge, destHex: String, timeoutMs: Long, what: String) {
        val deadline = System.currentTimeMillis() + timeoutMs
        var lastAsk = 0L
        while (System.currentTimeMillis() < deadline) {
            if (b.routingState.hasDiscoveredDestination(destHex)) return
            if (System.currentTimeMillis() - lastAsk > 4_000) {
                b.requestPathIfNeeded(destHex, force = true)
                lastAsk = System.currentTimeMillis()
            }
            Thread.sleep(100)
        }
        assertTrue(b.routingState.hasDiscoveredDestination(destHex), "timed out waiting for the announce of $what")
    }

    private fun mtuLogLines(): List<String> = synchronized(logLines) { logLines.filter { "mtu=" in it }.map { it.substringAfter("mtu=").trimEnd(')') } }

    /**
     * Twelve small messages wait on the propagation node. The recipient reaches the node through one hop without
     * link-MTU discovery, so RNS strips the MTU signalling and the link comes up with MTU 500 (MDU 431). The ids
     * of all twelve do not fit one `/get` request there (442 B), so the inbox has to be drained in rounds.
     */
    @Test
    fun inboxSyncThroughAHopWithoutLinkMtuDiscoveryDeliversTheTwelveWaitingMessages() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbC ->
                val t = topo()
                val seedA = seed(0x11)
                val seedB = seed(0x52)
                val a = bridge(dbA, t.nPort, t.prop, seedA)
                val destB = a.addContact(pub64B64(seedB))
                awaitDiscovered(a, t.prop, 180_000, "the propagation node (sender side)")

                // Uzly sdílí všechny testy této třídy: počítat jen to, co přibylo.
                val entriesBefore = state(t.nDir, "entries").toIntOrNull() ?: 0
                val ids = (1..12).map { "c01-$it" }
                val contents = ids.associateWith { "{\"verify\":\"$it\"}" }
                val stampStart = System.currentTimeMillis()
                ids.forEach { a.preparePropagationDeposit(destB, contents.getValue(it), it) }
                val stampMs = System.currentTimeMillis() - stampStart
                val stored = HashSet<String>()
                val failures = ArrayList<String>()
                var round = 0
                while (round < 4 && stored.size < ids.size) {
                    ids.filter { it !in stored }.forEach { a.send(destB, contents.getValue(it), propagated = true, eventId = it) }
                    val deadline = System.currentTimeMillis() + 20_000
                    while (System.currentTimeMillis() < deadline && stored.size < ids.size) {
                        a.drainEvents().filterIsInstance<BridgeEvent.Delivery>().forEach {
                            if (it.state == "STORED") stored += it.eventId
                            if (it.state == "FAILED") failures += "${it.eventId}:${it.reason}"
                        }
                        Thread.sleep(100)
                    }
                    round++
                }
                assertEquals(ids.size, stored.size, "setup: deposits not stored on the node, failures=$failures")
                waitUntil(10_000, "node lists 12 more entries") { state(t.nDir, "entries").toIntOrNull() == entriesBefore + 12 }
                val senderMtu = mtuLogLines().lastOrNull()

                // Recipient behind the gateway G: G -> N is a UDPInterface hop.
                val b = bridge(dbB, t.gPort, t.prop, seedB)
                b.addContact(pub64B64(seedA))
                awaitDiscovered(b, t.prop, 180_000, "the propagation node (recipient via gateway G)")
                val viaHop = ArrayList<String>()
                repeat(3) {
                    b.syncInbox { m -> viaHop += m.content; true }
                    Thread.sleep(700)
                }
                val hopMtu = mtuLogLines().lastOrNull()
                // Stažené zprávy musí z uzlu také zmizet (potvrzení v dalším kole výměny).
                val purgeDeadline = System.currentTimeMillis() + 10_000
                while (System.currentTimeMillis() < purgeDeadline && state(t.nDir, "entries").toIntOrNull() != entriesBefore) Thread.sleep(200)
                val entriesAfterHop = state(t.nDir, "entries")
                b.stop()

                // Control: the same identity connected to N's own TCP server (no hop without MTU discovery).
                val c = bridge(dbC, t.nPort, t.prop, seedB)
                c.addContact(pub64B64(seedA))
                awaitDiscovered(c, t.prop, 60_000, "the propagation node (recipient direct)")
                val viaTcp = ArrayList<String>()
                repeat(2) {
                    c.syncInbox { m -> viaTcp += m.content; true }
                    Thread.sleep(700)
                }
                val tcpMtu = mtuLogLines().lastOrNull()
                Thread.sleep(600)
                val entriesAfterTcp = state(t.nDir, "entries")

                println(
                    "REFNODE-INBOX senderLinkMtu=$senderMtu hopLinkMtu=$hopMtu tcpLinkMtu=$tcpMtu nodeLinkMtus=${state(t.nDir, "link_mtus")} " +
                        "viaHop=${viaHop.size} entriesAfterHop=$entriesAfterHop viaTcp=${viaTcp.size} entriesAfterTcp=$entriesAfterTcp " +
                        "stampMsFor12Deposits=$stampMs",
                )
                assertEquals(
                    contents.values.toSet(),
                    viaHop.toSet(),
                    "recipient behind a UDP hop (link mtu=$hopMtu): ${viaHop.size} of 12 waiting messages arrived in 3 syncInbox() runs, " +
                        "node still holds $entriesAfterHop; control with the same identity on a TCP-only path (link mtu=$tcpMtu): " +
                        "${viaTcp.size} of 12 arrived, node holds $entriesAfterTcp afterwards; sender link mtu=$senderMtu; " +
                        "12 deposit stamps took $stampMs ms",
                )
                assertEquals(entriesBefore.toString(), entriesAfterHop, "downloaded messages were not purged from the node (link mtu=$hopMtu)")
            }
        }
    }

    private class Obs(val label: String, val packetBytes: Int?, val routed: String?, val delivered: Boolean, val states: List<String>) {
        override fun toString() = "$label: packet=${packetBytes}B routed=$routed delivered=$delivered senderEvents=$states"
    }

    private val sentRegex = Regex("""Odeslán RNS paket (\d+)B pro ([0-9a-f]+) .*routed=(true|false)""")

    private fun sendAndObserve(from: ReticulumBridge, to: ReticulumBridge, destHex: String, label: String, content: String): Obs {
        val id = "direct-$label"
        to.drainEvents()
        val logStart = logLines.size
        from.send(destHex, content, propagated = false, eventId = id)
        var delivered = false
        val deadline = System.currentTimeMillis() + 15_000
        while (System.currentTimeMillis() < deadline && !delivered) {
            delivered = to.drainEvents().filterIsInstance<BridgeEvent.Message>().any { it.content == content }
            if (!delivered) Thread.sleep(50)
        }
        val states = from.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == id }.map { it.state }
        val m = synchronized(logLines) { logLines.drop(logStart).mapNotNull { sentRegex.find(it) }.lastOrNull() }
        return Obs(label, m?.groupValues?.get(1)?.toInt(), m?.groupValues?.get(3), delivered, states).also { println("REFNODE-DIRECT $it") }
    }

    private fun realAck(selfHex: String, recipientHex: String): String {
        val ref = Wire.newEventId()
        val msg = MessageBuilder(selfHex).build(
            recipient = recipientHex, kind = Kinds.ACK, objectType = "ack", objectId = ref, objectVersion = 0,
            payload = "{\"refEventId\":\"$ref\",\"status\":\"ACCEPTED\"}", nowMs = System.currentTimeMillis(),
        )
        return Wire.encode(msg).toString(Charsets.UTF_8)
    }

    private fun realEvent(selfHex: String, recipientHex: String, payloadChars: Int): String {
        val payload = "{\"d\":\"" + "x".repeat(payloadChars) + "\"}"
        val msg = MessageBuilder(selfHex).build(
            recipient = recipientHex, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = "2026-12-13",
            objectVersion = 1, payload = payload, nowMs = System.currentTimeMillis(),
        )
        return Wire.encode(msg).toString(Charsets.UTF_8)
    }

    private fun awaitTransportId(b: ReticulumBridge, destHex: String, what: String) {
        val deadline = System.currentTimeMillis() + 90_000
        var lastAsk = 0L
        while (System.currentTimeMillis() < deadline && b.gatewayTransportId == null) {
            if (System.currentTimeMillis() - lastAsk > 4_000) {
                b.requestPathIfNeeded(destHex, force = true)
                lastAsk = System.currentTimeMillis()
            }
            Thread.sleep(100)
        }
        assertTrue(b.gatewayTransportId != null, "timed out waiting for a routed (HEADER_2) announce: $what")
    }

    /**
     * Direct path (no propagation node configured, "jen přímá výměna"). Reference nodes drop every frame above the
     * receiving interface's HW_MTU (TCP 16384 at the default bitrate guess, UDP/I2P 1064, AutoInterface 1196,
     * RNode 508) without any signal to the sender, so events of every size have to travel over an RNS Link, and
     * `send()` may report HANDED only for what arrived. Also covers a default-network callback in the middle of a
     * session (the learned transport id is gone): nothing may be reported HANDED without a route.
     */
    @Test
    fun directDeliveryThroughReferenceNodesReportsHandedOnlyForWhatArrived() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbA2 ->
                val t = topo()
                val seedA = seed(0x21)
                val seedB = seed(0x62)
                val seedA2 = seed(0x33)
                val b = bridge(dbB, t.nPort, null, seedB)
                val destB = b.ensureStarted().deliveryHash
                val stampStart = System.currentTimeMillis()
                // The recipient is reachable only after RNS 1.6.2 accepted its stamped announce (value 25).
                waitUntil(600_000, "node N has a path to the recipient (announce stamp computed and accepted)") {
                    destB in state(t.nDir, "paths")
                }
                val announceMs = System.currentTimeMillis() - stampStart
                // Let the announce travel N -> (UDP) -> G before anybody asks N for the path (a path request that hits
                // the pending rebroadcast makes RNS 1.6.2 answer the requester only).
                waitUntil(90_000, "gateway G has a path to the recipient") { destB in state(t.gDir, "paths") }

                val a = bridge(dbA, t.nPort, null, seedA)
                val selfA = a.ensureStarted().deliveryHash
                a.addContact(pub64B64(seedB))
                b.addContact(pub64B64(seedA))
                awaitTransportId(a, destB, "sender on node N")

                val obs = ArrayList<Obs>()
                val ack = realAck(selfA, destB)
                obs += sendAndObserve(a, b, destB, "tcp-only/ack(${ack.length} chars)", ack)
                for (n in listOf(4_000, 8_000, 12_000, 64_000)) {
                    obs += sendAndObserve(a, b, destB, "tcp-only/event-payload-$n", realEvent(selfA, destB, n))
                }
                // Default-network callback, TCP session untouched.
                a.routingState.onConnectionChanged()
                obs += sendAndObserve(a, b, destB, "tcp-only/ack-after-network-callback", realAck(selfA, destB))

                // Sender behind gateway G: G -> N is a UDPInterface hop (HW_MTU 1064).
                val a2 = bridge(dbA2, t.gPort, null, seedA2)
                val selfA2 = a2.ensureStarted().deliveryHash
                a2.addContact(pub64B64(seedB))
                b.addContact(pub64B64(seedA2))
                awaitTransportId(a2, destB, "sender on gateway G")
                obs += sendAndObserve(a2, b, destB, "udp-hop/ack", realAck(selfA2, destB))
                for (n in listOf(300, 1_000, 4_000)) {
                    obs += sendAndObserve(a2, b, destB, "udp-hop/event-payload-$n", realEvent(selfA2, destB, n))
                }

                println("REFNODE-DIRECT announceStampAndAcceptMs=$announceMs")
                val lost = obs.filter { !it.delivered && "HANDED" in it.states }
                assertTrue(
                    lost.isEmpty(),
                    "${lost.size} of ${obs.size} direct sends were reported HANDED but never reached the recipient:\n" +
                        obs.joinToString("\n") + "\n(recipient announce stamp + acceptance took $announceMs ms)",
                )
                val missing = obs.filter { !it.delivered }
                assertTrue(
                    missing.isEmpty(),
                    "both phones are online, so every event has to arrive over the link, also behind the UDP hop:\n" +
                        obs.joinToString("\n"),
                )
            }
        }
    }

    /** TCP relay to the node that delivers everything coming FROM the node [downstreamDelayMs] late (a slow path). */
    private class DelayProxy(private val targetPort: Int, private val downstreamDelayMs: Long) : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
        val port: Int get() = server.localPort
        private val sockets = CopyOnWriteArrayList<Socket>()

        init {
            Thread {
                while (!server.isClosed) {
                    val client = try { server.accept() } catch (_: Exception) { break }
                    val upstream = Socket(InetAddress.getLoopbackAddress(), targetPort)
                    sockets += client
                    sockets += upstream
                    pipe(client, upstream, 0L)
                    pipe(upstream, client, downstreamDelayMs)
                }
            }.apply { isDaemon = true; start() }
        }

        private fun pipe(from: Socket, to: Socket, delayMs: Long) {
            val queue = LinkedBlockingQueue<Pair<Long, ByteArray>>()
            Thread {
                val buf = ByteArray(16 * 1024)
                try {
                    while (true) {
                        val n = from.getInputStream().read(buf)
                        if (n < 0) break
                        queue.put(System.currentTimeMillis() + delayMs to buf.copyOf(n))
                    }
                } catch (_: Exception) {
                }
                queue.put(0L to ByteArray(0))
            }.apply { isDaemon = true; start() }
            Thread {
                try {
                    while (true) {
                        val (at, data) = queue.take()
                        if (data.isEmpty()) break
                        val wait = at - System.currentTimeMillis()
                        if (wait > 0) Thread.sleep(wait)
                        to.getOutputStream().write(data)
                        to.getOutputStream().flush()
                    }
                } catch (_: Exception) {
                }
                runCatching { to.close() }
            }.apply { isDaemon = true; start() }
        }

        override fun close() {
            runCatching { server.close() }
            sockets.forEach { runCatching { it.close() } }
        }
    }

    private fun depositAll(a: ReticulumBridge, destHex: String, contents: Map<String, String>) {
        val stored = HashSet<String>()
        val failures = ArrayList<String>()
        var round = 0
        while (round < 4 && stored.size < contents.size) {
            contents.filterKeys { it !in stored }.forEach { (id, c) -> a.send(destHex, c, propagated = true, eventId = id) }
            val deadline = System.currentTimeMillis() + 20_000
            while (System.currentTimeMillis() < deadline && stored.size < contents.size) {
                a.drainEvents().filterIsInstance<BridgeEvent.Delivery>().forEach {
                    if (it.state == "STORED") stored += it.eventId
                    if (it.state == "FAILED") failures += "${it.eventId}:${it.reason}"
                }
                Thread.sleep(100)
            }
            round++
        }
        assertEquals(contents.size, stored.size, "setup: deposits not stored on the node, failures=$failures")
    }

    /**
     * The node answers 3 s late (I2P, LoRa, satellite or congested multi-hop paths). RNS itself waits
     * `first_hop_timeout + 6 s * hops` (at least 12 s) for the link proof, so the bridge must not give up earlier
     * and must use a proof that arrives late.
     */
    @Test
    fun propagationNodeAnsweringThreeSecondsLateIsStillUsable() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            withJdbcRoomDb { dbC ->
                val t = topo()
                val seedA = seed(0x71)
                val seedB = seed(0x92)
                val a = bridge(dbA, t.nPort, t.prop, seedA)
                val destB = a.addContact(pub64B64(seedB))
                awaitDiscovered(a, t.prop, 180_000, "the propagation node (sender side)")
                val contents = (1..2).associate { "c06-$it" to "{\"verify\":\"c06-$it\"}" }
                depositAll(a, destB, contents)

                val viaSlow = ArrayList<String>()
                var slowMs = 0L
                var slowLinks = 0
                DelayProxy(t.nPort, 3_000).use { slow ->
                    val b = bridge(dbB, slow.port, t.prop, seedB)
                    b.addContact(pub64B64(seedA))
                    awaitDiscovered(b, t.prop, 60_000, "the propagation node (slow path)")
                    val linksBefore = mtuLogLines().size
                    val t0 = System.currentTimeMillis()
                    repeat(4) { b.syncInbox { m -> viaSlow += m.content; true } }
                    slowMs = System.currentTimeMillis() - t0
                    Thread.sleep(3_500)
                    slowLinks = mtuLogLines().size - linksBefore
                    b.stop()
                }
                val viaOk = ArrayList<String>()
                DelayProxy(t.nPort, 1_000).use { ok ->
                    val c = bridge(dbC, ok.port, t.prop, seedB)
                    c.addContact(pub64B64(seedA))
                    awaitDiscovered(c, t.prop, 60_000, "the propagation node (1 s path)")
                    repeat(2) { c.syncInbox { m -> viaOk += m.content; true } }
                    c.stop()
                }
                println("REFNODE-SLOW viaSlow=${viaSlow.size} slowMs=$slowMs slowLinksActivated=$slowLinks viaOk=${viaOk.size}")
                assertEquals(
                    contents.values.toSet(),
                    viaSlow.toSet(),
                    "node answering 3 s late: ${viaSlow.size} of 2 waiting messages arrived in 4 syncInbox() runs ($slowMs ms), " +
                        "links activated=$slowLinks; control with a 1 s delay: ${viaOk.size} of 2",
                )
            }
        }
    }

    /**
     * The outbox re-sends a STORED_IN_PROPAGATION item every 6 h until the application ACK arrives. The retry has
     * to deposit the same bytes (same transient id), otherwise the node cannot recognise the message it already
     * holds and stores one more copy per retry, each with a new proof-of-work stamp.
     */
    @Test
    fun retryOfAnEventTheNodeAlreadyStoredDoesNotAddAnotherCopyOnTheNode() = withJdbcRoomDb { dbA ->
        val t = topo()
        val seedA = seed(0x41)
        val seedB = seed(0xA2)
        val a = bridge(dbA, t.nPort, t.prop, seedA)
        val destB = a.addContact(pub64B64(seedB))
        awaitDiscovered(a, t.prop, 180_000, "the propagation node")
        val before = state(t.nDir, "entries").toIntOrNull() ?: 0
        val content = "{\"verify\":\"same-event\"}"
        val stampMs = ArrayList<Long>()
        repeat(3) {
            val t0 = System.currentTimeMillis()
            a.preparePropagationDeposit(destB, content, "evt-same")
            stampMs += System.currentTimeMillis() - t0
            depositAll(a, destB, mapOf("evt-same" to content))
            Thread.sleep(600)
        }
        val after = state(t.nDir, "entries").toIntOrNull() ?: -1
        println("REFNODE-REDEPOSIT copies=${after - before} prepareMs=$stampMs")
        assertEquals(
            1,
            after - before,
            "the same outbox event deposited 3 times (first send + two 6 h retries): the node now holds ${after - before} copies; " +
                "encrypt + stamp per attempt took $stampMs ms on this JVM",
        )
    }
}
