package app.pulse4.android.data

import app.pulse4.android.reticulum.EndpointCooldown
import app.pulse4.android.withJdbcRoomDb
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectionListsTest {
    private val a = RelayServer("a.example")
    private val b = RelayServer("b.example", 4965)
    private val c = RelayServer("c.example")

    private fun pick(items: List<RelayServer>, transport: CurrentTransport, cooling: Map<String, Long> = emptyMap()) =
        PreferredOrder.pick(items, transport) { cooling[it] }

    @Test fun `first enabled item allowed on the current network wins`() {
        val list = listOf(a.copy(enabled = false), b.copy(network = NetworkRestriction.WIFI_ONLY), c)
        assertEquals("b.example", pick(list, CurrentTransport.WIFI_LIKE)?.host)
        assertEquals("c.example", pick(list, CurrentTransport.CELLULAR)?.host)
        assertNull(pick(list.take(2), CurrentTransport.CELLULAR), "nothing outside the user's choice may be used")
        assertNull(pick(emptyList(), CurrentTransport.WIFI_LIKE))
    }

    @Test fun `recently failed items are skipped and when all failed the earliest to recover is tried`() {
        val list = listOf(a, b, c)
        assertEquals(b, pick(list, CurrentTransport.WIFI_LIKE, mapOf(a.key to 50L)))
        assertEquals(c, pick(list, CurrentTransport.WIFI_LIKE, mapOf(a.key to 50L, b.key to 60L, c.key to 40L)))
    }

    @Test fun `cooldown ends by itself or after a success`() {
        var now = 1_000L
        val cooldown = EndpointCooldown(cooldownMs = 100L) { now }
        cooldown.markFailed("x")
        assertTrue(cooldown.isCooling("x"))
        now += 100L
        assertFalse(cooldown.isCooling("x"))
        cooldown.markFailed("x")
        cooldown.markOk("x")
        assertFalse(cooldown.isCooling("x"))
    }

    @Test fun `editing keeps the choices of an item that is already stored`() {
        val list = listOf(a, b.copy(name = "Doma", network = NetworkRestriction.WIFI_ONLY, enabled = false))
        val added = ConnectionLists.add(list, RelayServer("B.example", 4965), first = true) { it.copy(enabled = true) }
        assertEquals(listOf(b.copy(name = "Doma", network = NetworkRestriction.WIFI_ONLY), a), added)
        assertEquals(listOf(b, a, c), ConnectionLists.move(listOf(a, b, c), b.key, -1))
        assertEquals(listOf(a, b, c), ConnectionLists.move(listOf(a, b, c), a.key, -1))
    }

    @Test fun `list never grows over its limit and a new item is not lost`() {
        val full = (1..ConnectionLists.MAX_ITEMS).map { RelayServer("s$it") }
        val added = ConnectionLists.add(full, a, first = false) { it }
        assertEquals(ConnectionLists.MAX_ITEMS, added.size)
        assertEquals(a, added.last())
    }

    @Test fun `earlier settings are taken over and saved servers do not switch themselves on`(): Unit = withJdbcRoomDb { db ->
        db.settings().put(SettingRow("gatewayHost", "b.example"))
        db.settings().put(SettingRow("gatewayPort", "4965"))
        db.settings().put(SettingRow("savedGatewayNodes", "a.example:4242,b.example:4965"))
        db.settings().put(SettingRow("propagationNode", "AB".repeat(16)))
        val settings = Settings(db)
        assertEquals(listOf(b, a.copy(enabled = false)), settings.relayServers)
        assertEquals("b.example" to 4965, settings.gatewayHost to settings.gatewayPort)
        assertEquals(listOf(Mailbox("ab".repeat(16))), settings.mailboxes)
    }

    @Test fun `new installation has no server and no mailbox`(): Unit = withJdbcRoomDb { db ->
        assertEquals(emptyList(), Settings(db).relayServers)
        assertEquals(emptyList(), Settings(db).mailboxes)
    }

    @Test fun `removing everything does not bring the earlier setting back`(): Unit = withJdbcRoomDb { db ->
        db.settings().put(SettingRow("gatewayHost", "b.example"))
        db.settings().put(SettingRow("propagationNode", "ab".repeat(16)))
        Settings(db).apply {
            updateRelayServers { emptyList() }
            updateMailboxes { emptyList() }
        }
        val restarted = Settings(db)
        assertEquals(emptyList(), restarted.relayServers)
        assertEquals("", restarted.gatewayHost)
        assertEquals(emptyList(), restarted.mailboxes)
    }

    @Test fun `screens see changes including those loaded from the database`(): Unit = withJdbcRoomDb { db ->
        val settings = Settings(db)
        settings.addRelayServer(a.host, a.port)
        assertEquals(listOf(a), settings.relayServersFlow.value)
        db.settings().put(SettingRow("connection.relayServers", ConnectionLists.encodeRelays(listOf(c))))
        settings.reloadFromDb()
        assertEquals(listOf(c), settings.relayServersFlow.value)
    }
}
