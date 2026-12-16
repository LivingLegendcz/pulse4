package app.pulse4.android.reticulum

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * The connection option "Vlastní vybraný uzel" ("connect only to the node you choose") must really connect to the
 * configured node. It used to be stored as `MANUAL`, which switched the whole network off, so nothing was sent or
 * received while the settings screen showed the chosen node.
 */
class OwnNodeModeTest {

    private val bridges = ArrayList<ReticulumBridge>()
    private val nodes = ArrayList<FakeTransportNode>()
    private val dirs = ArrayList<File>()

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        nodes.forEach { runCatching { it.close() } }
        dirs.forEach { it.deleteRecursively() }
    }

    private fun bridge(settings: Settings, seed: ByteArray): ReticulumBridge {
        val dir = Files.createTempDirectory("pulse4-own-node").toFile().also { dirs += it }
        return ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = seed,
            propagationNodeOverride = null,
            networkModeOverride = null,
        ).also { bridges += it }
    }

    /** `true` when the bridge opened a TCP connection to the configured node within [waitMs]. */
    private fun connectsToTheConfiguredNode(waitMs: Int, configure: (Settings) -> Unit): Boolean = withJdbcRoomDb { db ->
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { node ->
            node.soTimeout = waitMs
            val settings = Settings(db)
            // Node form / public node picker: host and port of the node the user chose.
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = node.localPort
            configure(settings)
            val bridge = bridge(settings, ByteArray(32) { (it + 7).toByte() })
            // Connection mode card: settings.networkMode = mode; bridge.applyPropagationNode().
            bridge.ensureStarted()
            bridge.applyPropagationNode()
            val connected = runCatching { node.accept().use { true } }.getOrDefault(false)
            bridge.stop()
            connected
        }
    }

    @Test
    fun ownNodeModeConnectsToTheNodeTheUserSelected() {
        assertTrue(connectsToTheConfiguredNode(8_000) { it.networkMode = NetworkMode.OWN_NODE })
    }

    @Test
    fun automaticModeConnectsToTheConfiguredNode() {
        assertTrue(connectsToTheConfiguredNode(8_000) { it.networkMode = NetworkMode.AUTO })
    }

    @Test
    fun choiceSavedByAnOlderVersionOfTheOwnNodeOptionConnectsToTheNode() {
        // Older versions stored the option "Vlastní vybraný uzel" as MANUAL and then never opened the connection.
        assertTrue(connectsToTheConfiguredNode(8_000) { it.put("networkMode", "MANUAL") })
    }

    @Test
    fun homeWifiOnlyAndNetworkOffNeverConnectToTheNode() {
        assertFalse(connectsToTheConfiguredNode(1_500) { it.networkMode = NetworkMode.LOCAL_ONLY })
        assertFalse(connectsToTheConfiguredNode(1_500) { it.networkMode = NetworkMode.MANUAL })
    }

    @Test
    fun switchingFromHomeWifiOnlyToOwnNodeConnectsWithoutRestartingTheApp() = withJdbcRoomDb { db ->
        ServerSocket(0, 5, InetAddress.getLoopbackAddress()).use { node ->
            val settings = Settings(db)
            settings.gatewayHost = "127.0.0.1"
            settings.gatewayPort = node.localPort
            settings.networkMode = NetworkMode.LOCAL_ONLY
            val bridge = bridge(settings, ByteArray(32) { (it + 9).toByte() })
            bridge.ensureStarted()
            node.soTimeout = 1_000
            assertFalse(runCatching { node.accept().use { true } }.getOrDefault(false), "home Wi-Fi only must not connect")

            settings.networkMode = NetworkMode.OWN_NODE
            bridge.applyPropagationNode()
            node.soTimeout = 8_000
            assertTrue(runCatching { node.accept().use { true } }.getOrDefault(false), "own-node mode must connect right away")
            bridge.stop()
        }
    }

    private fun pub64B64(seed: ByteArray): String {
        val ed = Ed25519PrivateKeyParameters(seed, 0).generatePublicKey().encoded
        val x = X25519PrivateKeyParameters(MessageDigest.getInstance("SHA-256").digest(seed), 0).generatePublicKey().encoded
        return Base64.getEncoder().encodeToString(x + ed)
    }

    private fun waitUntil(timeoutMs: Long, what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (cond()) return
            Thread.sleep(20)
        }
        assertTrue(cond(), "timed out after $timeoutMs ms waiting for: $what")
    }

    @Test
    fun twoPhonesInOwnNodeModeExchangeAMessageThroughTheirNode() = withJdbcRoomDb { db ->
        val node = FakeTransportNode().also { nodes += it }
        val settings = Settings(db).apply {
            gatewayHost = "127.0.0.1"
            gatewayPort = node.port
            propagationNode = ""
            networkMode = NetworkMode.OWN_NODE
        }
        val seedA = ByteArray(32) { (0x31 + it).toByte() }
        val seedB = ByteArray(32) { (0x52 + it).toByte() }
        val hashA = ReticulumBridge.derivePrimaryDeliveryHash(pub64B64(seedA))
        val hashB = ReticulumBridge.derivePrimaryDeliveryHash(pub64B64(seedB))
        val b = bridge(settings, seedB).also { it.ensureStarted() }
        val a = bridge(settings, seedA).also { it.ensureStarted() }
        waitUntil(15_000, "both phones known to the node") { node.knowsPathTo(hashA) && node.knowsPathTo(hashB) }
        a.addContact(pub64B64(seedB))
        b.addContact(pub64B64(seedA))

        val content = "{\"d\":\"own-node\"}"
        a.send(hashB, content, propagated = false, eventId = "evt-own-node")

        val received = ArrayList<String>()
        val states = ArrayList<String>()
        waitUntil(30_000, "message at the recipient and proven to the sender") {
            b.drainEvents().filterIsInstance<BridgeEvent.Message>().forEach { received += it.content }
            a.drainEvents().filterIsInstance<BridgeEvent.Delivery>().filter { it.eventId == "evt-own-node" }.forEach { states += it.state }
            content in received && "HANDED" in states
        }
        assertEquals(listOf("HANDED"), states)
        assertTrue(a.localPeerHashes().isEmpty() && b.localPeerHashes().isEmpty(), "own-node mode uses no Wi-Fi peers")
    }
}
