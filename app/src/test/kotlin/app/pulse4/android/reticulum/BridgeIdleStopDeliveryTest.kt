package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.InMemoryOutboxStore
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * Úspora baterie: síť mostu se bez uživatele zastaví a další pumpa (worker na pozadí) ji spustí znovu. Zprávy a
 * sdílená data se musí doručovat dál, jen až při dalším běhu pumpy. Dva skutečné mosty přes [FakeTransportNode].
 */
class BridgeIdleStopDeliveryTest {

    private val node = FakeTransportNode()
    private val bridges = TestBridges()
    private val seedA = ByteArray(32) { (0x31 + it).toByte() }
    private val seedB = ByteArray(32) { (0x72 + it).toByte() }
    private val seedC = ByteArray(32) { (0x05 + it).toByte() }

    @AfterTest
    fun cleanUp() {
        bridges.close()
        node.close()
    }

    private fun hashOf(seed: ByteArray): String = ReticulumBridge.derivePrimaryDeliveryHash(testPub64B64(seed))

    private fun settings(db: AppDatabase): Settings = Settings(db).apply {
        gatewayHost = "127.0.0.1"
        gatewayPort = node.port
        propagationNode = ""
    }

    private fun bridge(settings: Settings, seed: ByteArray): ReticulumBridge {
        val b = bridges.create(settings, seed)
        assertEquals(hashOf(seed), b.ensureStarted().deliveryHash)
        waitUntil(15_000, "gateway online") { b.isGatewayOnline }
        waitUntil(15_000, "node has the announce") { node.knowsPathTo(hashOf(seed)) }
        return b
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
        b.addContact(testPub64B64(seedA))
        val destB = a.addContact(testPub64B64(seedB))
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
        val destB = a.addContact(testPub64B64(seedB))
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
