package app.pulse4.ui

import app.pulse4.sync.RelayAddress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** When pairing asks about the relay server, and what Circles says to someone who has none. */
class RelayChoiceTest {
    private val mine = assertNotNull(RelayAddress.of("mine.example.org", 4242))
    private val theirs = assertNotNull(RelayAddress.of("theirs.example.org", 4242))
    private val undecided = RelayState(RelayReach.INTERNET, current = null)
    private val now = 1_800_000_000_000L

    @Test fun `the first contact brings the question and a chosen server ends it`() {
        assertEquals(RelayQuestion.WHERE, RelayChoice.afterPairing(undecided, offered = null))
        assertEquals(RelayQuestion.NONE, RelayChoice.afterPairing(undecided.copy(current = mine), offered = null))
        assertEquals(RelayQuestion.NONE, RelayChoice.afterPairing(undecided.copy(current = mine), offered = mine))
    }

    @Test fun `a server in the contact's code is offered, never taken over silently`() {
        assertEquals(RelayQuestion.USE_SAME, RelayChoice.afterPairing(undecided, theirs))
        assertEquals(RelayQuestion.USE_SAME, RelayChoice.afterPairing(undecided.copy(postponed = true), theirs))
        assertEquals(RelayQuestion.DIFFERENT, RelayChoice.afterPairing(undecided.copy(current = mine), theirs))
    }

    @Test fun `who postponed or wants only Wi-Fi is not asked with every contact`() {
        assertEquals(RelayQuestion.NONE, RelayChoice.afterPairing(undecided.copy(postponed = true), offered = null))
        for (reach in listOf(RelayReach.WIFI_ONLY, RelayReach.OFF)) for (offer in listOf(null, theirs)) {
            assertEquals(RelayQuestion.NONE, RelayChoice.afterPairing(undecided.copy(reach = reach), offer))
        }
    }

    @Test fun `a child waiting for a parent uses the parent's server or is sent to the parent`() {
        val child = undecided.copy(waitingForParent = true)
        assertEquals(RelayQuestion.USE_SAME, RelayChoice.afterPairing(child, theirs))
        assertEquals(RelayQuestion.ASK_PARENT, RelayChoice.afterPairing(child, offered = null))
    }

    @Test fun `circles say how data travels only when there is someone to share with and no server`() {
        assertEquals(RelayLine.UNDECIDED, RelayChoice.line(undecided, hasContacts = true))
        assertEquals(RelayLine.UNDECIDED, RelayChoice.line(undecided.copy(postponed = true), hasContacts = true))
        assertEquals(RelayLine.WIFI_CHOSEN, RelayChoice.line(undecided.copy(reach = RelayReach.WIFI_ONLY), hasContacts = true))
        assertEquals(RelayLine.NONE, RelayChoice.line(undecided, hasContacts = false))
        assertEquals(RelayLine.NONE, RelayChoice.line(undecided.copy(current = mine), hasContacts = true))
        assertEquals(RelayLine.NONE, RelayChoice.line(undecided.copy(reach = RelayReach.OFF), hasContacts = true))
    }

    @Test fun `waiting data are mentioned once, after a day, and only to the undecided`() {
        val dayAgo = now - RelayChoice.REMIND_AFTER_MS
        assertTrue(RelayChoice.remind(RelayLine.UNDECIDED, dayAgo, alreadyShown = false, nowMs = now))
        assertFalse(RelayChoice.remind(RelayLine.UNDECIDED, dayAgo + 1, alreadyShown = false, nowMs = now))
        assertFalse(RelayChoice.remind(RelayLine.UNDECIDED, dayAgo, alreadyShown = true, nowMs = now))
        assertFalse(RelayChoice.remind(RelayLine.UNDECIDED, null, alreadyShown = false, nowMs = now))
        assertFalse(RelayChoice.remind(RelayLine.WIFI_CHOSEN, dayAgo, alreadyShown = false, nowMs = now))
    }

    @Test fun `the connection page names one state, the first thing that stands in the way`() {
        val chosen = undecided.copy(current = mine)
        fun health(state: RelayState = chosen, connected: Boolean = true, waiting: Boolean = false, failed: Boolean = false, mailbox: Boolean? = true) =
            RemoteHealth.of(state, connected, waiting, failed, mailbox)
        assertEquals(RemoteHealth.WORKS, health())
        assertEquals(RemoteHealth.WORKS, health(failed = true), "a backup server took over")
        assertEquals(RemoteHealth.NO_MAILBOX, health(mailbox = null))
        assertEquals(RemoteHealth.MAILBOX_DOWN, health(mailbox = false))
        assertEquals(RemoteHealth.SERVER_DOWN, health(connected = false, failed = true, mailbox = null))
        assertEquals(RemoteHealth.WAITING_FOR_NETWORK, health(connected = false, waiting = true, failed = true))
        assertEquals(RemoteHealth.CONNECTING, health(connected = false))
        assertEquals(RemoteHealth.NO_SERVER, health(undecided))
        assertEquals(RemoteHealth.WIFI_ONLY, health(chosen.copy(reach = RelayReach.WIFI_ONLY)))
        assertEquals(RemoteHealth.OFF, health(chosen.copy(reach = RelayReach.OFF)))
    }
}
