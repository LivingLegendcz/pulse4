package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.X25519PrivateKeyParameters

/**
 * Úspora baterie: síť mostu se bez uživatele zastaví a další pumpa (worker na pozadí) ji spustí znovu. Zprávy a
 * sdílená data se musí doručovat dál, jen až při dalším běhu pumpy. Dva skutečné mosty přes [FakeTransportNode].
 */
class BridgeIdleStopDeliveryTest {

    private val node = FakeTransportNode()
    private val bridges = ArrayList<ReticulumBridge>()
    private val dirs = ArrayList<File>()
    private val seedA = ByteArray(32) { (0x31 + it).toByte() }
    private val seedB = ByteArray(32) { (0x72 + it).toByte() }
    private val seedC = ByteArray(32) { (0x05 + it).toByte() }

    @AfterTest
    fun cleanUp() {
        bridges.forEach { runCatching { it.stop() } }
        node.close()
        dirs.forEach { it.deleteRecursively() }
    }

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
        val dir = Files.createTempDirectory("pulse4-idle").toFile().also { dirs += it }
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

    private fun contents(b: ReticulumBridge, into: MutableList<String>): List<String> {
        for (ev in b.drainEvents()) if (ev is BridgeEvent.Message) into += ev.content
        return into
    }

    private fun isStopped(b: ReticulumBridge) =
        !b.isGatewayOnline && b.gatewayHealth.value.state == GatewayHealthState.UNCONFIGURED

    private fun item(id: String, recipient: String, wire: String) = OutboxItem(
        eventId = id, recipient = recipient, kind = "UPSERT", objectType = "metric", objectId = id,
        objectVersion = 1L, grantId = null, wire = wire.toByteArray(), createdAtMs = System.currentTimeMillis(),
    )

    @Test
    fun networkStopsWhenIdleAndTheNextPumpStartsItAndDeliversAgain() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val b = bridge(settings, seedB) // příjemce online po celou dobu
        val a = bridge(settings, seedA)
        b.addContact(pub64B64(seedA))
        val destB = a.addContact(pub64B64(seedB))
        val received = CopyOnWriteArrayList<String>()

        val usage = BridgeNetworkUsage(GRACE_MS, BridgeNetworkUsage.executorScheduler()) { a.stop() }
        a.afterStart = { usage.onStarted() }
        val store = InMemoryOutboxStore()
        val transport = ReticulumTransport(a, settings, db, OutboxManager(store), extraHandlers = { emptyMap() })
        transport.networkUsage = usage

        // Most běžel bez uživatele (start procesu): po lhůtě se zastaví.
        usage.onStarted()
        waitUntil(5_000, "idle network stopped") { isStopped(a) }

        // Worker na pozadí: pumpa síť spustí, doručí a po lhůtě se síť zase zastaví.
        for ((round, wire) in listOf("{\"n\":1}", "{\"n\":2}").withIndex()) {
            val id = "evt-$round"
            store.insert(item(id, destB, wire))
            waitUntil(40_000, "message $round at the recipient and proven") {
                transport.pump(System.currentTimeMillis(), windowMs = 3_000)
                wire in contents(b, received) && store.find(id)!!.state == DeliveryState.HANDED_TO_TRANSPORT
            }
            assertEquals(hashOf(seedA), a.ensureStarted().deliveryHash, "restart keeps the identity")
            waitUntil(5_000, "network stopped again after round $round") { isStopped(a) }
        }
    }

    @Test
    fun announcesOfStrangersAreDroppedWithoutVerificationButContactsStillCount() = withJdbcRoomDb { db ->
        val settings = settings(db)
        val a = bridge(settings, seedA)
        val destB = a.addContact(pub64B64(seedB))
        val reachable = CopyOnWriteArrayList<String>()
        a.onContactReachable = { reachable += it }

        bridge(settings, seedC) // cizí cíl, který a nezná
        waitUntil(10_000, "stranger's announce ignored") { a.ignoredAnnounces >= 1 }

        bridge(settings, seedB) // kontakt se ohlásí
        waitUntil(10_000, "contact's announce processed") { destB in reachable }
    }

    private companion object {
        const val GRACE_MS = 300L
    }
}
