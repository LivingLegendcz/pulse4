package app.pulse4.android.ui

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.di.ContactServerService.Status
import app.pulse4.android.withJdbcRoomDb
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertEquals

/** Co je u kontaktu poznat i na zavřeném řádku. */
class ContactListTest {
    private fun alerts(verifiedAtMs: Long = 1, server: Status? = null, asks: Boolean = false, unresolved: Boolean = false, stuck: Boolean = false) =
        contactAlerts(ContactRow("a", "Eva", "", "", verifiedAtMs), server, asks, unresolved, stuck)

    @Test
    fun closedRowNamesOnlyWhatNeedsAttention() {
        assertEquals(emptyList(), alerts())
        listOf(Status.OFFERED, Status.TESTING, Status.DECLINED).forEach { assertEquals(emptyList(), alerts(server = it)) }
        assertEquals(listOf(ContactAlert.REQUEST), alerts(server = Status.INCOMING))
        assertEquals(listOf(ContactAlert.SERVER), alerts(server = Status.FAILED))
        assertEquals(ContactAlert.entries.toList(), alerts(verifiedAtMs = -1, asks = true, unresolved = true, stuck = true))
    }

    @Test
    fun onlyOldUndeliveredMessagesCount() = withJdbcRoomDb { db ->
        fun put(to: String, at: Long, state: String) =
            db.outbox().insert(OutboxRow("$to-$at-$state", to, "daily", "daily", "x", 1, null, ByteArray(1), at, state, 0, 0, null))
        put("old", 10, "QUEUED")
        put("old", 11, "STORED_IN_PROPAGATION")
        put("fresh", 200, "QUEUED")
        put("done", 10, "ACKED")
        put("gone", 10, "CANCELLED")
        assertEquals(listOf("old"), runBlocking { db.outbox().waitingSince(100).first() })
    }
}
