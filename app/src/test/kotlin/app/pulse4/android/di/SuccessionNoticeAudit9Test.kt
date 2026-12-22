package app.pulse4.android.di

import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Ninth audit, findings 3 and 30: a guardian's waiting succession notice is not replaced or pushed out by other senders. */
internal class SuccessionNoticeAudit9Test : IdentityWorld() {
    private fun forged(id: String, child: String, old: String, new: String, status: SuccessionStatus) = Wire.json.encodeToString(
        GuardianSuccession.serializer(),
        GuardianSuccession(
            id = id, childId = child, oldGuardianId = old, oldGuardianName = "x", newGuardianId = new, newGuardianName = "y",
            newLinkId = "l-$id", startedAtMs = now, vetoWindowMs = GuardianSuccessionPolicy.VETO_WINDOW_MS, status = status,
        ),
    )

    /** The child replaces [old] by [new]; [old]'s phone has the waiting notice. Returns the succession id. */
    private fun waitingAt(child: Phone, old: Phone, new: Phone): String {
        link(child, old)
        child.knows(new); new.knows(child)
        val s = child.family.startSuccession(old.id, new.id, now + 10).getOrThrow()
        deliver(child, old, now + 11)
        assertEquals(SuccessionStatus.WAITING, old.family.successionNotices().single { it.succession.id == s.id }.succession.status)
        return s.id
    }

    @Test
    fun `a notice of another sender with the same id does not replace the child's waiting notice`() {
        val child = Phone("Kid", 1); val mum = Phone("Mum", 2); val other = Phone("New", 3)
        val id = waitingAt(child, mum, other)
        // the proposed phone knows the id. It sends a notice of its own under it: itself as the "child", over already
        val fake = forged(id, child = other.id, old = mum.id, new = mum.id, status = SuccessionStatus.COMPLETED)
        val result = mum.family.onSuccessionNotice(mum.id, other.id, fake, now + 20)
        assertEquals(RejectReason.NOT_PERMITTED, assertIs<HandlerResult.Rejected>(result).reason)
        val kept = mum.family.successionNotices().single { it.succession.id == id }
        assertEquals(child.id, kept.succession.childId)
        assertEquals(SuccessionStatus.WAITING, kept.succession.status, "the child's notice still waits")
        assertTrue(mum.family.vetoSuccession(id, now + 30).isSuccess, "and the guardian can still refuse")
    }

    @Test
    fun `notices of other senders do not push a child's waiting notice out of the list`() {
        val child = Phone("Kid", 1); val mum = Phone("Mum", 2); val other = Phone("New", 3)
        val id = waitingAt(child, mum, other)
        // twelve senders, each with ten waiting notices that name this phone as the proposed guardian
        for (sender in 0 until 12) for (n in 0 until 10) {
            val author = "%032x".format(1000 + sender)
            val notice = forged("s-$sender-$n", child = author, old = "0".repeat(32), new = mum.id, status = SuccessionStatus.WAITING)
            mum.family.onSuccessionNotice(mum.id, author, notice, now + 100 + sender * 10 + n)
        }
        val all = mum.family.successionNotices()
        assertTrue(all.size <= SuccessionNoticeShelf.MAX_TOTAL, "the list stays bounded: ${all.size}")
        assertNotNull(all.firstOrNull { it.succession.id == id }, "the notice of the guardian's own child is still there")
        assertTrue(all.groupBy { it.succession.childId }.values.all { it.size <= SuccessionNoticeShelf.MAX_PER_CHILD })
        assertTrue(mum.family.vetoSuccession(id, now + 500).isSuccess)
    }

    @Test
    fun `when the list is full what is over goes first and a waiting notice of an own child last`() {
        fun notice(id: String, child: String, status: SuccessionStatus, at: Long) = SuccessionNotice(
            GuardianSuccession(
                id = id, childId = child, oldGuardianId = "o", oldGuardianName = "", newGuardianId = "n", newGuardianName = "",
                newLinkId = "l", startedAtMs = at, vetoWindowMs = 1, status = status,
            ),
            at,
        )
        val own = notice("own", "kid", SuccessionStatus.WAITING, 0)
        val ended = (1..10).map { notice("e$it", "c$it", SuccessionStatus.COMPLETED, it.toLong()) }
        val strangers = (1..35).map { notice("w$it", "s$it", SuccessionStatus.WAITING, 100L + it) }
        val kept = SuccessionNoticeShelf.kept(listOf(own) + ended + strangers, linkedChildren = setOf("kid"))
        assertEquals(SuccessionNoticeShelf.MAX_TOTAL, kept.size)
        assertTrue(own in kept)
        assertTrue(kept.none { it.succession.status != SuccessionStatus.WAITING }, "the ended ones went first")
        assertEquals(listOf("own", "w5", "w6"), kept.take(3).map { it.succession.id }, "then the oldest of strangers; the order is kept")
    }
}
