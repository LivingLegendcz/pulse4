package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.Settings
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sync.RelayAddress
import app.pulse4.ui.RelayReach
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The user's answer to "where do you want to send data", and that nothing answers it for them. */
class RelaySelectionTest {
    private val relay = assertNotNull(RelayAddress.of("relay.example.org", 4965))
    private var applied = 0

    private fun check(block: (Settings, RelaySelection, AppDatabase) -> Unit): Unit = withJdbcRoomDb { db ->
        applied = 0
        val settings = Settings(db)
        block(settings, RelaySelection(settings) { applied++ }, db)
    }

    @Test fun `a new installation has no relay`() = check { settings, selection, _ ->
        assertEquals("", settings.gatewayHost)
        assertEquals(RelayReach.INTERNET, selection.state().reach)
        assertNull(selection.state().current)
        assertFalse(selection.state().postponed || settings.rnsOnboardingCompleted)
    }

    @Test fun `a chosen relay is used at once and keeps the mailbox unless the code brings one`() = check { settings, selection, _ ->
        settings.propagationNode = "cd".repeat(16)
        selection.later()
        selection.use(relay)
        assertEquals(relay, selection.state().current)
        assertFalse(selection.state().postponed)
        assertTrue(settings.rnsOnboardingCompleted)
        assertEquals("cd".repeat(16), settings.propagationNode)
        assertEquals(1, applied)
        selection.use(relay, "ab".repeat(16))
        assertEquals("ab".repeat(16), settings.propagationNode)
    }

    @Test fun `a relay already chosen, whichever it is, stays`() = check { settings, selection, _ ->
        settings.gatewayHost = "old-choice.example.org"
        settings.gatewayPort = 4242
        assertEquals("old-choice.example.org:4242", selection.state().current.toString())
        assertTrue(settings.rnsOnboardingCompleted)
        assertEquals(0, applied)
    }

    @Test fun `a newly chosen relay goes first and the previous ones stay as backups`() = check { settings, selection, _ ->
        settings.addRelayServer("first.example.org", 4242)
        settings.propagationNode = "cd".repeat(16)
        selection.use(relay, "ab".repeat(16), "Relay of Petr")
        assertEquals(listOf("relay.example.org:4965", "first.example.org:4242"), settings.relayServers.map { it.key })
        assertEquals("Relay of Petr", settings.relayServers.first().name)
        assertEquals(listOf("ab".repeat(16), "cd".repeat(16)), settings.mailboxes.map { it.hash })
        selection.wifiOnly()
        assertEquals("Wi-Fi only keeps the list", 2, settings.relayServers.size)
    }

    @Test fun `only Wi-Fi is a decision, later is not, and a relay chosen afterwards works`() = check { settings, selection, _ ->
        selection.later()
        assertTrue(selection.state().postponed)
        assertEquals(NetworkMode.AUTO, settings.networkMode)
        assertEquals("nothing changed, nothing reconnects", 0, applied)
        selection.wifiOnly()
        assertEquals(RelayReach.WIFI_ONLY, selection.state().reach)
        assertNull(selection.state().current)
        selection.use(relay)
        assertEquals(NetworkMode.AUTO, settings.networkMode)
        assertEquals(relay, selection.state().current)
    }

    @Test fun `own node mode stays own node and a switched off network is told apart`() = check { settings, selection, _ ->
        settings.networkMode = NetworkMode.OWN_NODE
        selection.use(relay)
        assertEquals(NetworkMode.OWN_NODE, settings.networkMode)
        settings.networkMode = NetworkMode.MANUAL
        assertEquals(RelayReach.OFF, selection.state().reach)
    }

    @Test fun `the reminder is remembered and looks only at what never left the phone`() = check { _, selection, db ->
        assertFalse(selection.reminded)
        selection.markReminded()
        assertTrue(selection.reminded)
        fun row(id: String, state: String, at: Long) = OutboxRow(id, "r", "k", "t", id, 1, null, ByteArray(1), at, state, 0, 0, null)
        assertNull(db.outbox().oldestWaitingInPhone())
        db.outbox().insert(row("sent", "ACKED", 1))
        db.outbox().insert(row("stored", "STORED_IN_PROPAGATION", 2))
        db.outbox().insert(row("new", "QUEUED", 9))
        db.outbox().insert(row("old", "QUEUED", 5))
        assertEquals(5L, db.outbox().oldestWaitingInPhone())
    }

    private fun assertEquals(message: String, expected: Int, actual: Int) = assertEquals(expected, actual, message)
}
