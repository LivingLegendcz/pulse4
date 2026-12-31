package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CurrentTransport
import app.pulse4.android.data.NetworkRestriction
import app.pulse4.android.data.RelayServer
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Switching between the relay servers in the user's order, over real TCP connections on loopback. */
class RelayFailoverTest {
    private val nodes = ArrayList<FakeTransportNode>()
    private val bridges = TestBridges()

    @AfterTest
    fun cleanUp() {
        bridges.close()
        nodes.forEach { it.close() }
    }

    private fun node() = FakeTransportNode().also { nodes += it }

    /** A port on which nobody listens. */
    private fun deadPort(): Int = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

    private fun relay(port: Int, network: NetworkRestriction = NetworkRestriction.ANY) = RelayServer("127.0.0.1", port, network = network)

    private fun bridge(db: AppDatabase, relays: List<RelayServer>, setUp: ReticulumBridge.() -> Unit = {}): ReticulumBridge {
        val settings = Settings(db).apply { updateRelayServers { relays } }
        return bridges.create(settings, ByteArray(32) { (it + 1).toByte() }).also {
                it.setUp()
            it.ensureStarted()
        }
    }

    private fun ReticulumBridge.onlineAt(port: Int) = isGatewayOnline && gatewayHealth.value.port == port

    @Test
    fun deadFirstServerIsSkippedAtOnceAndReportedAsFailed() = withJdbcRoomDb { db ->
        val dead = deadPort()
        val backup = node()
        val b = bridge(db, listOf(relay(dead), relay(backup.port)))

        waitUntil(3_000, "backup server is used") { b.onlineAt(backup.port) }
        assertEquals("127.0.0.1:${backup.port}", b.relayUse().activeKey)
        assertEquals(setOf("127.0.0.1:$dead"), b.relayUse().failedKeys)
    }

    @Test
    fun serverThatGoesDownIsReplacedByTheNextOne() = withJdbcRoomDb { db ->
        val first = node()
        val backup = node()
        val b = bridge(db, listOf(relay(first.port), relay(backup.port)))
        waitUntil(BUSY_MACHINE_MS, "first server is used") { b.onlineAt(first.port) }

        first.close()
        waitUntil(BUSY_MACHINE_MS, "backup server is used") { b.onlineAt(backup.port) }
    }

    @Test
    fun phoneReturnsToThePreferredServerOnceItAnswersAgain() = withJdbcRoomDb { db ->
        val first = node()
        val backup = node()
        var transport = CurrentTransport.CELLULAR
        val b = bridge(db, listOf(relay(first.port, NetworkRestriction.WIFI_ONLY), relay(backup.port))) {
            relayReturnCheckMs = 100L
            transportOverride = { transport }
        }
        waitUntil(BUSY_MACHINE_MS, "backup server is used on mobile data") { b.onlineAt(backup.port) }
        Thread.sleep(400)
        assertEquals(0, first.clientCount, "a Wi-Fi only server must not be contacted on mobile data")

        transport = CurrentTransport.WIFI_LIKE
        b.startGatewayClient()
        waitUntil(BUSY_MACHINE_MS, "preferred server is used on Wi-Fi") { b.onlineAt(first.port) }

        transport = CurrentTransport.CELLULAR
        b.onDefaultNetworkChanged()
        waitUntil(BUSY_MACHINE_MS, "back to the server allowed on mobile data") { b.onlineAt(backup.port) }
    }

    @Test
    fun liveBackupConnectionMovesToThePreferredServerByItself() = withJdbcRoomDb { db ->
        val first = node()
        val backup = node()
        var transport = CurrentTransport.CELLULAR
        val b = bridge(db, listOf(relay(first.port, NetworkRestriction.WIFI_ONLY), relay(backup.port), relay(deadPort()))) {
            relayReturnCheckMs = 100L
            transportOverride = { transport }
        }
        waitUntil(BUSY_MACHINE_MS, "backup server is used") { b.onlineAt(backup.port) }
        Thread.sleep(300) // the session settles; on mobile data there is nothing better to return to
        transport = CurrentTransport.WIFI_LIKE
        b.onDefaultNetworkChanged()
        waitUntil(BUSY_MACHINE_MS, "moved to the preferred server") { b.onlineAt(first.port) }
        waitUntil(BUSY_MACHINE_MS, "backup connection is closed") { backup.clientCount == 0 }
        assertTrue(b.relayUse().failedKeys.isEmpty(), "a server the phone left on purpose has not failed")
    }

    /** The owner's screen of 2026-12-31: "does not respond" beside "responds (34 ms)" and no connection for minutes. */
    @Test
    fun serverThatAnswersTheTestIsNoLongerFailedAndIsConnectedAtOnce() = withJdbcRoomDb { db ->
        val port = deadPort()
        val b = bridge(db, listOf(relay(port)))
        // Three failures: the state is UNREACHABLE and the next planned attempt is 45 s away.
        waitUntil(BUSY_MACHINE_MS, "server is reported unreachable") { b.gatewayHealth.value.state == GatewayHealthState.UNREACHABLE }
        assertFalse(b.checkServer("127.0.0.1", port).reachable)
        assertEquals(setOf("127.0.0.1:$port"), b.relayUse().failedKeys)

        FakeTransportNode(port).also { nodes += it }
        assertTrue(b.checkServer("127.0.0.1", port).reachable)
        assertTrue(b.relayUse().failedKeys.isEmpty(), "the test result and the state must agree")
        assertTrue(b.awaitGatewayReady(5_000), "waits for the attempt it asked for")
        assertEquals("127.0.0.1:$port", b.relayUse().activeKey)
    }

    @Test
    fun successfulConnectionForgetsTheEarlierFailure() = withJdbcRoomDb { db ->
        val port = deadPort()
        val b = bridge(db, listOf(relay(port)))
        waitUntil(BUSY_MACHINE_MS, "first attempt failed") { b.relayUse().failedKeys.isNotEmpty() }
        FakeTransportNode(port).also { nodes += it }
        waitUntil(BUSY_MACHINE_MS, "connected") { b.awaitGatewayReady(1_000) }
        b.stop()
        assertTrue(b.relayUse().failedKeys.isEmpty(), "the app closed the network itself, the server has not failed")
    }

    @Test
    fun nothingIsContactedWhenNoServerIsAllowedOnThisNetwork() = withJdbcRoomDb { db ->
        val wifiOnly = node()
        val off = node()
        val b = bridge(db, listOf(relay(wifiOnly.port, NetworkRestriction.WIFI_ONLY), relay(off.port).copy(enabled = false))) {
            transportOverride = { CurrentTransport.CELLULAR }
        }
        Thread.sleep(700)
        assertFalse(b.isGatewayOnline)
        assertEquals(0, wifiOnly.clientCount + off.clientCount)
    }

    private companion object {
        /** The wait ends as soon as the state is reached; the limit only has to hold while other builds run beside the tests. */
        const val BUSY_MACHINE_MS = 30_000L
    }
}
