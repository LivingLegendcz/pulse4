package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.RelayServer
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.ProtocolLimits
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.junit.Assume.assumeTrue

/**
 * Two people with different mailboxes against real RNS 1.6.2 / LXMF 1.3.2 nodes that do not peer with each other.
 * Runs only under `tools/rns-interop/run_two_mailboxes.sh` (env PULSE4_TWO_MAILBOXES), otherwise it is skipped.
 */
class TwoMailboxesReferenceTest {
    private class Node(val port: Int, val mailbox: String, private val dir: File) {
        fun entries(): Int = File(dir, "entries").readText().trim().toInt()
    }

    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun nodes(): Pair<Node, Node> {
        val path = System.getenv("PULSE4_TWO_MAILBOXES")
        assumeTrue("reference nodes are not running (PULSE4_TWO_MAILBOXES is not set)", path != null)
        val p = Properties().apply { File(path!!).inputStream().use { load(it) } }
        fun node(name: String) = Node(p.getProperty("$name.port").toInt(), p.getProperty("$name.mailbox"), File(p.getProperty("$name.dir")))
        return node("sender") to node("recipient")
    }

    private fun pub64B64(seed: ByteArray): String {
        val ed = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
        return Base64.getEncoder().encodeToString(x + ed)
    }

    private fun phone(db: AppDatabase, seed: ByteArray, ports: List<Int>, ownMailboxes: List<String>): ReticulumBridge {
        val settings = Settings(db).apply {
            updateRelayServers { ports.map { RelayServer("127.0.0.1", it) } }
            updateMailboxes { ownMailboxes.map { Mailbox(it) } }
        }
        val dir = Files.createTempDirectory("pulse4-two-mailboxes").toFile().also { dirs += it }
        val bridge = ReticulumBridge(
            context = null, secrets = null, settings = settings, filesDirOverride = dir,
            identitySeedOverride = seed, propagationNodeOverride = null, networkModeOverride = null,
        ).also { bridges += it }
        bridge.ensureStarted()
        waitUntil(15_000, "phone online") { bridge.isGatewayOnline }
        return bridge
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(50)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    private fun deposit(from: ReticulumBridge, dest: String, eventId: String, content: String) {
        val states = ArrayList<String>()
        waitUntil(60_000, "$eventId stored, states=$states") {
            if ("STORED" !in states) from.send(dest, content, propagated = true, eventId = eventId)
            Thread.sleep(1_500)
            states += from.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == eventId }.map { it.state }
            "STORED" in states
        }
    }

    private fun ReticulumBridge.download(expected: Set<String>): Set<String> {
        val got = HashSet<String>()
        waitUntil(40_000, "messages in the mailbox") {
            syncInbox { got += it.content; true }
            got.containsAll(expected).also { if (!it) Thread.sleep(500) }
        }
        return got
    }

    @Test
    fun messageWaitsInTheRecipientsMailboxAndGetsThereAlsoWithADeadFirstServer() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (senderNode, recipientNode) = nodes()
            val seedA = ByteArray(32) { (0x11 + it).toByte() }
            val seedB = ByteArray(32) { (0x52 + it).toByte() }
            val deadPort = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

            val a = phone(dbA, seedA, listOf(deadPort, senderNode.port), listOf(senderNode.mailbox))
            assertEquals(senderNode.port, a.gatewayHealth.value.port)
            val destB = a.addContact(pub64B64(seedB))
            a.setContactMailboxes(destB, listOf(recipientNode.mailbox))
            waitUntil(60_000, "announces of both mailboxes") {
                listOf(senderNode, recipientNode).all { a.routingState.hasDiscoveredDestination(it.mailbox) }
            }

            val small = """{"size":"small"}"""
            // The largest event the app can create; the node announces a 256 KB message limit (LXMF default).
            val large = """{"size":"${"x".repeat(ProtocolLimits().maxEventBytes - 11)}"}"""
            assertEquals(ProtocolLimits().maxEventBytes, large.length)
            deposit(a, destB, "small", small)
            deposit(a, destB, "large", large)
            waitUntil(10_000, "both messages on the recipient's node") { recipientNode.entries() == 2 }
            val stored = File(dirs.first(), "rns_deposit_cache").listFiles().orEmpty().maxOf { it.length() }
            val limit = a.maxPropagationEnvelopeBytes()
            println("largest message in the mailbox: $stored B, limits: $limit B per transfer")
            assertTrue(stored < 256_000, "the node passes only messages up to 256 KB on to other mailboxes, this one has $stored B")
            assertEquals(0, senderNode.entries(), "the sender's mailbox is not needed")
            a.stop()

            // The recipient comes online only now and connects to its own server.
            val b = phone(dbB, seedB, listOf(recipientNode.port), listOf(recipientNode.mailbox))
            b.addContact(pub64B64(seedA))
            assertEquals(setOf(small, large), b.download(setOf(small, large)))
            waitUntil(10_000, "downloaded messages deleted from the node") {
                b.syncInbox { true }
                recipientNode.entries() == 0
            }
        }
    }

    @Test
    fun ownMailboxServesAsABackupAndTheRecipientReadsBoth() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (senderNode, recipientNode) = nodes()
            val seedA = ByteArray(32) { (0x23 + it).toByte() }
            val seedB = ByteArray(32) { (0x64 + it).toByte() }
            val before = senderNode.entries()

            val a = phone(dbA, seedA, listOf(senderNode.port), listOf(senderNode.mailbox))
            val destB = a.addContact(pub64B64(seedB))
            a.setContactMailboxes(destB, listOf("cd".repeat(16)))
            waitUntil(60_000, "announce of the own mailbox") { a.routingState.hasDiscoveredDestination(senderNode.mailbox) }
            val text = """{"via":"backup"}"""
            deposit(a, destB, "backup", text)
            waitUntil(10_000, "message on the sender's node") { senderNode.entries() == before + 1 }

            val b = phone(dbB, seedB, listOf(recipientNode.port), listOf(recipientNode.mailbox, senderNode.mailbox))
            b.addContact(pub64B64(seedA))
            waitUntil(60_000, "announces of both mailboxes") {
                listOf(senderNode, recipientNode).all { b.routingState.hasDiscoveredDestination(it.mailbox) }
            }
            assertEquals(setOf(text), b.download(setOf(text)))
        }
    }
}
