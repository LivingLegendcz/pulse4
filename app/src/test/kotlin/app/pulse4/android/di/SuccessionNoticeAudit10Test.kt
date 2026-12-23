package app.pulse4.android.di

import app.pulse4.android.notify.FamilyNoticeRequests
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.Wire
import app.pulse4.ui.RequestKind
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Audit 10, finding 26: a succession notice is kept under the child that sent it and its id. Whoever sends a notice
 * of its own under the id of a child's waiting succession gets a notice of its own; the child's notice still
 * arrives, is shown and can be refused.
 */
internal class SuccessionNoticeAudit10Test : IdentityWorld() {
    private fun forged(id: String, child: String, old: String, new: String, status: SuccessionStatus) = Wire.json.encodeToString(
        GuardianSuccession.serializer(),
        GuardianSuccession(
            id = id, childId = child, oldGuardianId = old, oldGuardianName = "x", newGuardianId = new, newGuardianName = "y",
            newLinkId = "l-$id", startedAtMs = now, vetoWindowMs = GuardianSuccessionPolicy.VETO_WINDOW_MS, status = status,
        ),
    )

    private inner class Family {
        val child = Phone("Kid", 1)
        val mum = Phone("Mum", 2)
        val dad = Phone("Dad", 3)
        val other = Phone("New", 4)

        init {
            link(child, mum)
            addGuardian(child, dad, approver = mum, at = now + 2)
            child.knows(other); other.knows(child)
        }

        /** The child replaces mum by the new phone; the new phone has its copy of the notice, dad has not yet. */
        fun started(): GuardianSuccession {
            val s = child.family.startSuccession(mum.id, other.id, now + 10).getOrThrow()
            deliver(child, other, now + 11)
            return s
        }
    }

    @Test
    fun `a notice that another sender put under the id first does not block the child's notice`() {
        val f = Family()
        val s = f.started()
        // The proposed phone knows the id. Before the child's notice reaches dad (his phone was off), it sends him one
        // of its own under that id: itself as the "child", dad as the guardian it concerns, and over already.
        val squat = forged(s.id, child = f.other.id, old = f.dad.id, new = f.dad.id, status = SuccessionStatus.COMPLETED)
        assertIs<HandlerResult.Applied>(f.dad.family.onSuccessionNotice(f.dad.id, f.other.id, squat, now + 12))

        val outcomes = deliver(f.child, f.dad, now + 13)
        assertTrue(outcomes.isNotEmpty() && outcomes.none { it is Outcome.Rejected }, "the child's real notice was refused: $outcomes")
        val real = f.dad.family.successionNotices().single { it.isOf(f.child.id, s.id) }
        assertEquals(SuccessionStatus.WAITING, real.succession.status)
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_TO_REVIEW to f.child.id), f.dad.notices, "dad is told about his child's replacement")

        // He refuses it, and the refusal reaches the child, not the other sender.
        assertTrue(f.dad.family.vetoSuccession(f.child.id, s.id, now + 14).isSuccess)
        assertTrue(f.dad.outbox.due(now + 15).none { it.kind == Kinds.GUARDIAN_SUCCESSION_VETO && it.recipient == f.other.id })
        assertTrue(deliver(f.dad, f.child, now + 15).all { it is Outcome.Applied })
        val ended = f.child.family.successions().single()
        assertEquals(SuccessionStatus.VETOED to f.dad.id, ended.status to ended.vetoedBy)
    }

    @Test
    fun `each sender's notice under one id is refused and replaced by itself`() {
        val f = Family()
        val s = f.started()
        assertTrue(deliver(f.child, f.dad, now + 12).any { it is Outcome.Applied })
        // Afterwards the other sender puts a waiting notice of its own under the same id: dad as the proposed guardian.
        f.dad.knows(f.other)
        val squat = forged(s.id, child = f.other.id, old = "0".repeat(32), new = f.dad.id, status = SuccessionStatus.WAITING)
        assertIs<HandlerResult.Applied>(f.dad.family.onSuccessionNotice(f.dad.id, f.other.id, squat, now + 13))
        assertEquals(SuccessionStatus.WAITING, f.dad.family.successionNotices().single { it.isOf(f.child.id, s.id) }.succession.status)

        // An end state under the other sender's name ends the other sender's notice only.
        val over = forged(s.id, child = f.other.id, old = "0".repeat(32), new = f.dad.id, status = SuccessionStatus.CANCELLED)
        assertIs<HandlerResult.Applied>(f.dad.family.onSuccessionNotice(f.dad.id, f.other.id, over, now + 14))
        val mine = f.dad.family.successionNotices().single { it.isOf(f.child.id, s.id) }
        assertEquals(SuccessionStatus.WAITING, mine.succession.status)

        // Dad refuses his child's replacement: that notice alone is marked, and the refusal goes to the child alone.
        assertTrue(f.dad.family.vetoSuccession(f.child.id, s.id, now + 15).isSuccess)
        assertNull(f.dad.family.successionNotices().single { it.isOf(f.other.id, s.id) }.vetoedAtMs)
        val vetoes = f.dad.outbox.due(now + 16).filter { it.kind == Kinds.GUARDIAN_SUCCESSION_VETO }
        assertEquals(listOf(f.child.id), vetoes.map { it.recipient })
        // An id that names nothing of that child is refused nothing.
        assertTrue(f.dad.family.vetoSuccession(f.mum.id, s.id, now + 17).isFailure)
    }

    @Test
    fun `two senders' waiting notices under one id are announced apart`() {
        fun notice(child: String, reminder: Int = 0) = SuccessionNotice(
            GuardianSuccession(
                id = "same", childId = child, oldGuardianId = "o", oldGuardianName = "", newGuardianId = "n", newGuardianName = "",
                newLinkId = "l", startedAtMs = now, vetoWindowMs = 1, reminder = reminder,
            ),
            now,
        )
        val names = mapOf("kid" to "Kid", "squatter" to "New")
        val alone = FamilyNoticeRequests.guardianSide("me", listOf(notice("kid")), emptyList(), names::get, now)
        assertEquals(listOf("same#0"), alone.map { it.key }, "a notice that shares its id with nobody keeps its mark")
        val both = FamilyNoticeRequests.guardianSide("me", listOf(notice("squatter"), notice("kid")), emptyList(), names::get, now)
        assertEquals(2, both.map { it.tag }.distinct().size, "one notification hides the other")
        assertEquals(setOf("Kid", "New"), both.map { it.from }.toSet())
        assertTrue(both.all { it.kind == RequestKind.GUARDIAN_SUCCESSION })
    }
}
