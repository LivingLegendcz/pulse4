package app.pulse4.sync

import app.pulse4.sync.LedgerReconciler.Decision
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LedgerReconcilerTest {
    private val h = "a".repeat(64)
    private val other = "b".repeat(64)

    private fun decide(desired: String?, last: SentRecord?, inFlight: Boolean = false, nowMs: Long = 1_000, mayResendLost: Boolean = true) =
        LedgerReconciler.decide(desired, last, inFlight, nowMs, mayResendLost)

    @Test
    fun `an object the recipient never got is sent when wanted and ignored otherwise`() {
        assertEquals(Decision.Upsert(1), decide(h, null))
        assertEquals(Decision.Skip, decide(null, null))
    }

    @Test
    fun `the same content is skipped only when it is confirmed or still travelling`() {
        assertEquals(Decision.Skip, decide(h, SentRecord(4, h, ackedVersion = 4)))
        assertEquals(Decision.Skip, decide(h, SentRecord(4, h, ackedVersion = 2), inFlight = true))
        assertEquals(Decision.Upsert(5), decide(h, SentRecord(4, h, ackedVersion = 2)))
        assertEquals(Decision.Skip, decide(h, SentRecord(4, h, ackedVersion = 2), mayResendLost = false))
        assertEquals(Decision.Skip, decide(h, SentRecord(4, h)), "a ledger that does not track confirmations behaves as before")
    }

    @Test
    fun `changed content and every resend marker produce the next version`() {
        assertEquals(Decision.Upsert(5), decide(other, SentRecord(4, h, ackedVersion = 4)))
        for (marker in listOf(SentMarkers.REMOVED, SentMarkers.EXPIRED, SentMarkers.STALE, SentMarkers.RESET, SentMarkers.MANUAL_RESEND_PREFIX + "17")) {
            assertEquals(Decision.Upsert(8), decide(h, SentRecord(7, marker, ackedVersion = 7)), marker)
        }
    }

    @Test
    fun `whatever may be at the recipient is removed when nothing should be there`() {
        assertEquals(Decision.Remove(5), decide(null, SentRecord(4, h, ackedVersion = 4)))
        assertEquals(Decision.Remove(5), decide(null, SentRecord(4, h, ackedVersion = 0), inFlight = true), "also what is still on its way")
        assertEquals(Decision.Remove(5), decide(null, SentRecord(4, h, ackedVersion = 0), mayResendLost = false))
        for (marker in listOf(SentMarkers.EXPIRED, SentMarkers.STALE, SentMarkers.RESET, SentMarkers.MANUAL_RESEND_PREFIX + "17")) {
            assertEquals(Decision.Remove(8), decide(null, SentRecord(7, marker, ackedVersion = 7)), marker)
        }
    }

    @Test
    fun `a removal is repeated only when it was lost`() {
        assertEquals(Decision.Skip, decide(null, SentRecord(5, SentMarkers.REMOVED, ackedVersion = 5)))
        assertEquals(Decision.Skip, decide(null, SentRecord(5, SentMarkers.REMOVED, ackedVersion = 4), inFlight = true))
        assertEquals(Decision.Remove(6), decide(null, SentRecord(5, SentMarkers.REMOVED, ackedVersion = 4)))
        assertEquals(Decision.Skip, decide(null, SentRecord(5, SentMarkers.REMOVED, ackedVersion = 4), mayResendLost = false))
    }

    @Test
    fun `content the recipient rejected is not offered again until it changes or the pause ends`() {
        val rejected = SentRecord(3, SentMarkers.retryAfter(untilMs = 5_000, hash = h), ackedVersion = 2)
        assertEquals(Decision.Skip, decide(h, rejected, nowMs = 4_999))
        assertEquals(Decision.Upsert(4), decide(h, rejected, nowMs = 5_000))
        assertEquals(Decision.Upsert(4), decide(other, rejected, nowMs = 1_000))
        assertEquals(Decision.Remove(4), decide(null, rejected, nowMs = 1_000), "an earlier version may still be there")
    }

    @Test
    fun `retry markers round-trip and other hashes are not mistaken for them`() {
        assertEquals(77L to h, SentMarkers.parseRetryAfter(SentMarkers.retryAfter(77, h)))
        assertNull(SentMarkers.parseRetryAfter(h))
        assertNull(SentMarkers.parseRetryAfter("retry_after:x:$h"))
        assertNull(SentMarkers.parseRetryAfter(SentMarkers.EXPIRED))
    }

    @Test
    fun `the stored form marks an unconfirmed version and reads older rows as confirmed`() {
        assertEquals(SentRecord(4, h, ackedVersion = 3), SentMarkers.decode(4, SentMarkers.pending(h)))
        assertEquals(SentRecord(4, SentMarkers.REMOVED, ackedVersion = 3), SentMarkers.decode(4, SentMarkers.pending(SentMarkers.REMOVED)))
        assertEquals(SentRecord(4, h, ackedVersion = 4), SentMarkers.decode(4, h), "rows written before confirmations were tracked")
        assertEquals(SentRecord(4, SentMarkers.REMOVED, ackedVersion = 4), SentMarkers.decode(4, ""))
        assertEquals(Decision.Upsert(5), decide(h, SentMarkers.decode(4, SentMarkers.pending(h))))
        assertEquals(Decision.Skip, decide(h, SentMarkers.decode(4, h)))
    }

    @Test
    fun `a recipient may hold a copy unless the removal is confirmed`() {
        assertTrue(SentMarkers.mayHoldCopy(SentRecord(1, h)))
        assertTrue(SentMarkers.mayHoldCopy(SentRecord(2, SentMarkers.REMOVED, ackedVersion = 1)))
        assertFalse(SentMarkers.mayHoldCopy(SentRecord(2, SentMarkers.REMOVED, ackedVersion = 2)))
    }

    @Test
    fun `a deferral note does not change what the row says`() {
        val stored = SentMarkers.deferred(SentMarkers.pending(h))
        assertTrue(SentMarkers.isDeferred(stored))
        assertEquals(stored, SentMarkers.deferred(stored), "deferring twice keeps one prefix")
        assertEquals(SentMarkers.decode(4, SentMarkers.pending(h)), SentMarkers.decode(4, stored))
        assertEquals(SentMarkers.decode(4, h), SentMarkers.decode(4, SentMarkers.deferred(h)))
        assertFalse(SentMarkers.isSettled(SentMarkers.deferred(h)), "the planner must come back to it")
        assertTrue(SentMarkers.isSettled(h) && SentMarkers.isSettled(SentMarkers.REMOVED))
    }

    @Test
    fun `an object that was only deferred counts as never sent`() {
        val neverSent = SentMarkers.decode(0, SentMarkers.DEFERRED_PREFIX)
        assertFalse(SentMarkers.mayHoldCopy(neverSent))
        assertEquals(Decision.Upsert(1), decide(h, neverSent))
        assertEquals(Decision.Skip, decide(null, neverSent), "nothing left the phone, so there is nothing to remove")
    }
}
