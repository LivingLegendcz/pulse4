package app.pulse4.android.ui

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.WaitingSince
import app.pulse4.android.di.ContactServerService.Status
import app.pulse4.android.withJdbcRoomDb
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Semafor u kontaktu a zkratka jména v jeho ikoně. */
class ContactListTest {
    private val day = 24 * 60 * 60 * 1000L

    private fun alerts(verifiedAtMs: Long = 1, sends: Boolean = true, server: Status? = null, asks: Boolean = false, unresolved: Boolean = false, waitingMs: Long = 0) =
        contactAlerts(ContactRow("a", "Eva", "", "", verifiedAtMs), sends, server, asks, unresolved, waitingMs)

    @Test
    fun lightFollowsSeverity() {
        assertEquals(emptyList(), alerts())
        assertEquals(emptyList(), alerts(waitingMs = 2 * day))
        listOf(Status.OFFERED, Status.TESTING, Status.DECLINED).forEach { assertEquals(emptyList(), alerts(server = it)) }
        assertEquals(listOf(ContactAlert.REQUEST), alerts(server = Status.INCOMING))
        assertEquals(listOf(ContactAlert.SERVER), alerts(server = Status.FAILED))
        assertEquals(listOf(ContactAlert.UNCHECKED), alerts(verifiedAtMs = -1, sends = false))
        assertEquals(listOf(ContactAlert.EXPOSED), alerts(verifiedAtMs = -1))
        assertEquals(listOf(ContactAlert.LATE), alerts(waitingMs = 7 * day))
        val worst = alerts(asks = true, unresolved = true, waitingMs = 8 * day)
        assertEquals(listOf(ContactAlert.STUCK, ContactAlert.REQUEST, ContactAlert.SERVER), worst)
        assertEquals(Light.FIX, worst.maxOf { it.light })
    }

    @Test
    fun twoPartNameHasTwoLetters() {
        mapOf("eva" to "E", "Jan Novák" to "JN", " Jan  Karel Novák " to "JN", "" to "?", "😀 Eva" to "😀E").forEach { (name, icon) -> assertEquals(icon, initials(name)) }
    }

    @Test
    fun oldestUndeliveredMessagePerContact() = withJdbcRoomDb { db ->
        fun put(to: String, at: Long, state: String) =
            db.outbox().insert(OutboxRow("$to-$at-$state", to, "daily", "daily", "x", 1, null, ByteArray(1), at, state, 0, 0, null))
        put("old", 11, "QUEUED")
        put("old", 10, "STORED_IN_PROPAGATION")
        put("old", 5, "ACKED")
        put("gone", 10, "CANCELLED")
        assertEquals(listOf(WaitingSince("old", 10)), runBlocking { db.outbox().oldestWaiting().first() })
    }
}
