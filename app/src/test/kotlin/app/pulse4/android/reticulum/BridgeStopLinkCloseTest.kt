package app.pulse4.android.reticulum

import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.PLog
import java.io.File
import java.nio.file.Files
import java.util.Collections
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * Zastavení mostu musí propagačnímu uzlu oznámit konec linku (LINKCLOSE), dokud spojení s bránou ještě žije.
 * Dřív se socket zavřel dřív, než se LINKCLOSE poslal: uzel link držel do vypršení a další start mostu narazil
 * na starý link. Skutečný most přes loopback TCP proti [FakeTransportNode].
 */
class BridgeStopLinkCloseTest {
    private val node = FakeTransportNode()
    private val dirs = ArrayList<File>()
    private val peerEdPriv = Ed25519PrivateKeyParameters(ByteArray(32) { 0x37 }, 0)
    private val peerEdPub: ByteArray = peerEdPriv.generatePublicKey().encoded
    private val peerXPub: ByteArray = X25519PrivateKeyParameters(ByteArray(32) { 0x47 }, 0).generatePublicKey().encoded

    @AfterTest
    fun cleanUp() {
        node.close()
        dirs.forEach { it.deleteRecursively() }
    }

    private fun sign(data: ByteArray): ByteArray = Ed25519Signer().apply {
        init(true, peerEdPriv)
        update(data, 0, data.size)
    }.generateSignature()

    /** Aktivní link k propagačnímu uzlu (uzel odpověděl na link request podepsaným důkazem). */
    private fun activeLink(): RnsLinkSession {
        val link = RnsLinkSession("bb".repeat(16), peerXPub + peerEdPub, offeredMtu = 500)
        val signalling = RnsCrypto.encodeSignalling(500, RnsLinkMode.AES256_CBC)
        assertNotNull(link.handleLinkProof(sign(link.linkIdBytes + peerXPub + peerEdPub + signalling) + peerXPub + signalling))
        return link
    }

    @Test
    fun stoppingTheBridgeTellsThePropagationNodeThatTheLinkIsClosed() = withJdbcRoomDb { db ->
        val settings = Settings(db).apply {
            gatewayHost = "127.0.0.1"
            gatewayPort = node.port
            propagationNode = ""
        }
        val dir = Files.createTempDirectory("pulse4-stop").toFile().also { dirs += it }
        val bridge = ReticulumBridge(
            context = null,
            secrets = null,
            settings = settings,
            filesDirOverride = dir,
            identitySeedOverride = ByteArray(32) { (0x19 + it).toByte() },
            propagationNodeOverride = null,
            networkModeOverride = null,
        )
        bridge.ensureStarted()
        waitUntil(15_000, "gateway online") { bridge.isGatewayOnline }
        val link = activeLink()
        bridge.setPropagationLinkForTest(link)

        val log = Collections.synchronizedList(ArrayList<String>())
        val oldSink = PLog.sink
        val oldDebug = PLog.isDebug
        PLog.sink = PLog.Sink { _, _, message, _ -> log += message }
        PLog.isDebug = true
        try {
            bridge.stop()
            // The app closed the connection itself: the log must not call that a failure of the server.
            waitUntil(5_000, "the end of the connection is logged") { log.toList().any { "ukončila aplikace" in it } }
            assertTrue(log.toList().none { "Chyba Reticulum gateway" in it })
        } finally {
            PLog.sink = oldSink
            PLog.isDebug = oldDebug
        }

        waitUntil(5_000, "LINKCLOSE for the propagation link reached the node") {
            node.received.any { it.destType == RnsDestType.LINK && it.context == RnsContext.LINKCLOSE && it.destHex == link.linkIdHex }
        }
    }
}
