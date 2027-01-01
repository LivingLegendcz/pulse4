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
import java.util.Properties
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue

/**
 * Two people with different mailboxes against real RNS 1.6.2 / LXMF 1.3.2 nodes that do not peer with each other.
 * Runs only under `tools/rns-interop/run_two_mailboxes.sh` (env PULSE4_TWO_MAILBOXES), otherwise it is skipped.
 */
class TwoMailboxesReferenceTest {
    private class Node(val port: Int, val mailbox: String, private val dir: File) {
        fun entries(): Int = File(dir, "entries").readText().trim().toInt()
    }

    private val bridges = TestBridges()

    @AfterTest
    fun cleanUp() {
        bridges.close()
    }

    private fun nodes(): Pair<Node, Node> = node("sender") to node("recipient")

    private fun node(name: String): Node {
        val path = System.getenv("PULSE4_TWO_MAILBOXES")
        assumeTrue("reference nodes are not running (PULSE4_TWO_MAILBOXES is not set)", path != null)
        val p = Properties().apply { File(path!!).inputStream().use { load(it) } }
        return Node(p.getProperty("$name.port").toInt(), p.getProperty("$name.mailbox"), File(p.getProperty("$name.dir")))
    }

    private fun phone(db: AppDatabase, seed: ByteArray, ports: List<Int>, ownMailboxes: List<String>, settings: Settings = Settings(db)): ReticulumBridge {
        settings.apply {
            updateRelayServers { ports.map { RelayServer("127.0.0.1", it) } }
            updateMailboxes { ownMailboxes.map { Mailbox(it) } }
        }
        val bridge = bridges.create(settings, seed)
        bridge.ensureStarted()
        waitUntil(15_000, "phone online") { bridge.isGatewayOnline }
        return bridge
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
            val destB = a.addContact(testPub64B64(seedB))
            a.setContactMailboxes(destB, listOf(recipientNode.mailbox))
            waitUntil(STAMP_WAIT_MS, "announces of both mailboxes") {
                listOf(senderNode, recipientNode).all { a.routingState.hasDiscoveredDestination(it.mailbox) }
            }

            val small = """{"size":"small"}"""
            // The largest event the app can create; the node announces a 256 KB message limit (LXMF default).
            val large = """{"size":"${"x".repeat(ProtocolLimits().maxEventBytes - 11)}"}"""
            assertEquals(ProtocolLimits().maxEventBytes, large.length)
            deposit(a, destB, "small", small)
            deposit(a, destB, "large", large)
            waitUntil(10_000, "both messages on the recipient's node") { recipientNode.entries() == 2 }
            val stored = File(bridges.dirs.first(), "rns_deposit_cache").listFiles().orEmpty().maxOf { it.length() }
            val limit = a.maxPropagationEnvelopeBytes()
            println("largest message in the mailbox: $stored B, limits: $limit B per transfer")
            assertTrue(stored < 256_000, "the node passes only messages up to 256 KB on to other mailboxes, this one has $stored B")
            assertEquals(0, senderNode.entries(), "the sender's mailbox is not needed")
            a.stop()

            // The recipient comes online only now and connects to its own server.
            val b = phone(dbB, seedB, listOf(recipientNode.port), listOf(recipientNode.mailbox))
            b.addContact(testPub64B64(seedA))
            assertEquals(setOf(small, large), b.download(setOf(small, large)))
            waitUntil(10_000, "downloaded messages deleted from the node") {
                b.syncInbox { true }
                recipientNode.entries() == 0
            }
        }
    }

    /** The third node is linked to none of the others: only a connection of the phone itself gets there. */
    @Test
    fun contactOnAnUnlinkedServerIsReachedThroughItAndItsMailboxWhileTheMainServerStays() = withJdbcRoomDb { dbA ->
        withJdbcRoomDb { dbB ->
            val (mainNode, apart) = node("sender") to node("apart")
            val seedA = ByteArray(32) { (0x35 + it).toByte() }
            val seedB = ByteArray(32) { (0x76 + it).toByte() }
            val before = mainNode.entries()

            val a = phone(dbA, seedA, listOf(mainNode.port), listOf(mainNode.mailbox))
            val destB = a.addContact(testPub64B64(seedB))
            a.setContactMailboxes(destB, listOf(apart.mailbox))
            a.sides.apply(listOf(SideServer(RelayServer("127.0.0.1", apart.port), mapOf(destB to testPub64B64(seedB)), setOf(destB)))) { listOf(apart.mailbox) }
            waitUntil(30_000, "both servers online") { a.isGatewayOnline && a.sides.all().single().isGatewayOnline }
            waitUntil(STAMP_WAIT_MS, "announce of the mailbox on the agreed server") { a.sides.all().single().routingState.hasDiscoveredDestination(apart.mailbox) }

            // B is offline: the message waits in the mailbox on the agreed server and never touches the main one.
            val text = """{"via":"side"}"""
            deposit(a, destB, "side", text)
            waitUntil(10_000, "message on the unlinked node") { apart.entries() == 1 }
            assertTrue(mainNode.entries() <= before, "nothing new on the main server")

            val settingsB = Settings(dbB)
            val b = phone(dbB, seedB, listOf(apart.port), listOf(apart.mailbox), settingsB)
            val destA = b.addContact(testPub64B64(seedA))
            assertEquals(setOf(text), b.download(setOf(text)))
            waitUntil(STAMP_WAIT_MS, "A reached directly over the agreed server") { b.probeRecipientDetailed(destA, usePropagation = false).reachable }

            // Without its own mailbox a phone learns of the one its server announces and can check that it answers.
            settingsB.updateMailboxes { emptyList() }
            b.applyPropagationNode()
            waitUntil(STAMP_WAIT_MS, "mailbox heard") { b.heardMailboxes.found.value.any { it.hash == apart.mailbox } }
            assertEquals("127.0.0.1:${apart.port}", b.heardMailboxes.found.value.single().server, "recognized as running on that server")
            b.heardMailboxes.clear()
            assertEquals(listOf(apart.mailbox), b.reachableMailboxes(listOf(apart.mailbox), 8_000), "asked for by a remembered address")
            settingsB.addMailbox(apart.mailbox)
            val stored = apart.entries()
            assertEquals(MailboxCheck.WORKS, b.checkMailbox(apart.mailbox), "a message to oneself goes there and back")
            waitUntil(10_000, "nothing of it stays in the mailbox") { apart.entries() == stored }
            settingsB.updateMailboxes { emptyList() }
            b.setContactMailboxes(destA, listOf(apart.mailbox))
            assertEquals(listOf(apart.mailbox), b.reachableMailboxes(listOf(apart.mailbox), 20_000))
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
            val destB = a.addContact(testPub64B64(seedB))
            a.setContactMailboxes(destB, listOf("cd".repeat(16)))
            waitUntil(STAMP_WAIT_MS, "announce of the own mailbox") { a.routingState.hasDiscoveredDestination(senderNode.mailbox) }
            val text = """{"via":"backup"}"""
            deposit(a, destB, "backup", text)
            waitUntil(10_000, "message on the sender's node") { senderNode.entries() == before + 1 }

            val b = phone(dbB, seedB, listOf(recipientNode.port), listOf(recipientNode.mailbox, senderNode.mailbox))
            b.addContact(testPub64B64(seedA))
            waitUntil(STAMP_WAIT_MS, "announces of both mailboxes") {
                listOf(senderNode, recipientNode).all { b.routingState.hasDiscoveredDestination(it.mailbox) }
            }
            assertEquals(setOf(text), b.download(setOf(text)))
        }
    }

    private companion object {
        /** Every new identity, the nodes' as well as the phones', first computes the stamp of its announce: random work of tens of seconds. */
        const val STAMP_WAIT_MS = 180_000L
    }
}
