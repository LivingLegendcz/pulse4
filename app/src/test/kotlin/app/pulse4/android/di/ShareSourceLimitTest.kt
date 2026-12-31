package app.pulse4.android.di

import app.pulse4.domain.Provider
import app.pulse4.sharing.Field
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.ui.ContactSharing
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ShareSourceLimitTest {
    private val now = System.currentTimeMillis()
    private val today = LocalDate.now()

    @Test
    fun `an older limit to one source is lifted and one contact can be dropped from a shared grant`() = SharePhones().use { phones ->
        val alice = phones.phone("alice", "bob", "eva")
        val bob = phones.phone("bob", "alice")
        alice.putActivity("garmin-1", now - 3_600_000)
        val limited = ShareGrant(
            id = "g", ownerId = "alice", recipients = setOf("bob", "eva"), fields = setOf(Field.ACT_SUMMARY),
            scope = TimeScope.continuousFrom(today.minusDays(7)), createdAtMs = now, sources = setOf(Provider.WITHINGS_API),
        )
        alice.share.saveGrantWithPolicy(limited).getOrThrow()
        alice.share.planAndEnqueue(now)
        assertNull(alice.share.grants().single().sources)
        assertTrue(exchange(alice, bob, now).all { it is Outcome.Applied })
        assertEquals(listOf("garmin-1"), bob.receivedFrom("alice"), "the activity comes from another source than the old limit allowed")

        alice.share.saveGrantWithPolicy(ContactSharing.without(alice.share.grants().single(), "bob")!!).getOrThrow()
        alice.share.planAndEnqueue(now + 1_000)
        exchange(alice, bob, now + 1_000)
        assertEquals(emptyList(), bob.receivedFrom("alice"))
        assertTrue(alice.rowsTo("eva").none { it.kind == Kinds.PROJECTION_REMOVE }, "eva keeps getting it")
    }
}
