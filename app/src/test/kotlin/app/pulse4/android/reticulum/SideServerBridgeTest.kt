package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RelayServer
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** A phone on two relay servers at once: its main one and one agreed only with some contacts. */
class SideServerBridgeTest {
    private val bridges = TestBridges()
    private val main = FakeTransportNode()
    private val other = FakeTransportNode()
    private val seeds = "abc".associateWith { c -> ByteArray(32) { (c.code + it).toByte() } }

    @AfterTest
    fun cleanUp() {
        bridges.close()
        main.close()
        other.close()
    }

    private fun pub(who: Char) = testPub64B64(seeds.getValue(who))
    private fun hash(who: Char) = ReticulumBridge.derivePrimaryDeliveryHash(pub(who))
    private fun at(node: FakeTransportNode) = RelayServer("127.0.0.1", node.port)

    private fun phone(db: AppDatabase, who: Char, node: FakeTransportNode, vararg contacts: Char): Pair<ReticulumBridge, MutableList<BridgeEvent>> {
        val bridge = bridges.create(Settings(db).apply { updateRelayServers { listOf(at(node)) }; updateMailboxes { emptyList() } }, seeds.getValue(who))
        val events = CopyOnWriteArrayList<BridgeEvent>()
        bridge.onEventReceived = { events += it }
        contacts.forEach { bridge.addContact(pub(it)) }
        bridge.ensureStarted()
        waitUntil(WAIT_MS, "$who online") { bridge.isGatewayOnline && node.knowsPathTo(hash(who)) }
        return bridge to events
    }

    private fun List<BridgeEvent>.texts() = filterIsInstance<BridgeEvent.Message>().map { it.content }
    private fun ReticulumBridge.write(to: Char, text: String) = send(hash(to), """{"t":"$text"}""", propagated = false, eventId = text)
    private fun ReticulumBridge.agree(node: FakeTransportNode, who: Char, routed: Boolean = true) =
        sides.apply(listOf(SideServer(at(node), mapOf(hash(who) to pub(who)), if (routed) setOf(hash(who)) else emptySet()))) { emptyList() }

    @Test
    fun `each contact is reached over the server agreed with them and the other server learns nothing of the rest`() =
        withJdbcRoomDb { dbA -> withJdbcRoomDb { dbB -> withJdbcRoomDb { dbC ->
            val (b, atB) = phone(dbB, 'b', other, 'a')
            val (_, atC) = phone(dbC, 'c', main, 'a')
            val (a, atA) = phone(dbA, 'a', main, 'b', 'c')
            a.agree(other, 'b')
            waitUntil(WAIT_MS, "a online on both") { a.sides.all().all { it.isGatewayOnline } && other.knowsPathTo(hash('a')) }

            waitUntil(WAIT_MS, "link over the other server") { a.probeRecipientDetailed(hash('b'), usePropagation = false).reachable }
            a.write('b', "to-b")
            a.write('c', "to-c")
            waitUntil(WAIT_MS, "both arrived") { atB.texts().any { "to-b" in it } && atC.texts().any { "to-c" in it } }
            b.write('a', "back")
            waitUntil(WAIT_MS, "the answer from the other server reaches the main phone") { atA.texts().any { "back" in it } }
            assertFalse(other.received.any { it.packetType == RnsPacketType.LINKREQUEST && it.destHex == hash('c') })
            assertEquals(emptyList(), atA.filterIsInstance<BridgeEvent.Delivery>().filter { it.state == "FAILED" })
        } } }

    @Test
    fun `a test goes only over the new server while data still use the main one`() = withJdbcRoomDb { dbA -> withJdbcRoomDb { dbB ->
        val (_, atB) = phone(dbB, 'b', other, 'a')
        val (a, _) = phone(dbA, 'a', main, 'b')
        val key = at(other).key
        assertFalse(a.sendVia(key, hash('b'), "{}", "x"), "not connected there")
        a.agree(other, 'b', routed = false)
        waitUntil(WAIT_MS, "a online on both") { a.isAnyServerOnline && a.sides[key]?.isGatewayOnline == true }
        assertFalse(a.probeRecipientDetailed(hash('b'), usePropagation = false).reachable, "b is not on the main server")
        waitUntil(WAIT_MS, "test delivered") { a.sendVia(key, hash('b'), """{"t":"test"}""", "test") }
        waitUntil(WAIT_MS, "test arrived") { atB.texts().any { "test" in it } }
    } }

    @Test
    fun `side connections start and stop with the main one and unchanged ones are kept`() = withJdbcRoomDb { db ->
        val (a, _) = phone(db, 'a', main, 'b')
        a.agree(other, 'b')
        val side = a.sides.all().single()
        waitUntil(WAIT_MS, "side online") { side.isGatewayOnline }
        a.agree(other, 'b')
        assertSame(side, a.sides.all().single())
        a.stop()
        waitUntil(WAIT_MS, "both closed") { main.clientCount == 0 && other.clientCount == 0 }
        a.ensureStarted()
        waitUntil(WAIT_MS, "both back") { a.isGatewayOnline && side.isGatewayOnline }
        a.sides.apply(emptyList()) { emptyList() }
        waitUntil(WAIT_MS, "side closed") { other.clientCount == 0 }
        a.agree(other, 'b')
        assertNotSame(side, a.sides.all().single())
        a.removeContact(hash('b'))
        assertEquals(null, a.sides.routeOf(hash('b')))
    }

    private companion object {
        const val WAIT_MS = 30_000L
    }
}
