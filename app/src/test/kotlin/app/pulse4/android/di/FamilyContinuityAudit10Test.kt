package app.pulse4.android.di

import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianSuccessionPolicy
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.Outcome
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth security audit, the waiting periods on a child's phone (guardian succession and the end of minority by the
 * birth date): whose word starts a period, and what has to be known before a period may end.
 */
internal class FamilyContinuityAudit10Test : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** Both clocks of [phone] move [ms] ahead; returns the new wall time. */
    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    /** A VERIFIED guardian link that no guardian approved, as both phones hold it: [parent] is no guardian of [child]. */
    private fun unapprovedLink(child: Phone, parent: Phone, at: Long) {
        child.knows(parent); parent.knows(child)
        val link = FamilyLink(
            id = "fl-unapproved-${parent.name}", parentId = parent.id, childId = child.id, status = FamilyLinkStatus.VERIFIED,
            childAgeProfile = AgeProfile.MINOR, createdAtMs = at, verifiedAtMs = at, version = 2L, initiatorId = child.id,
        )
        child.share.consent.putLink(link)
        parent.share.consent.putLink(link)
    }

    @Test
    fun `the confirmation of a linked phone that is no guardian does not start the veto period`() {
        // Audit 10 (33): the child's accomplice holds a VERIFIED link but is no guardian (nobody approved it). Its
        // phone confirmed the notice, and that started the one-week veto period in place of four weeks of silence.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val accomplice = Phone("Accomplice", 3)
        val second = Phone("Second phone", 4)
        link(child, mom, now)
        unapprovedLink(child, accomplice, now + 50)
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds(), "the accomplice is no guardian")
        child.knows(second); second.knows(child)
        val s = child.family.startSuccession(mom.id, second.id, now + 100).getOrThrow()
        deliver(child, second, now + 101)
        assertNotNull(second.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(second, child, now + 103)

        // The accomplice's phone shows the notice and says so. Mom's phone is out of reach.
        assertTrue(deliver(child, accomplice, now + 104).any { it is Outcome.Applied })
        assertEquals(SuccessionStatus.WAITING, accomplice.family.successionNotices().single().succession.status)
        var t = step(child, now + 200, day)
        run(child, t)
        val waiting = child.family.successions().single()
        assertNull(waiting.delivery?.informedAtMs, "no guardian's phone confirmed anything")
        assertEquals(27 * day, GuardianSuccessionPolicy.remainingMs(waiting), "silence has to last four weeks")

        t = step(child, t, 8 * day)
        run(child, t)
        assertEquals(SuccessionStatus.WAITING, child.family.successions().single().status, "a week is not enough")
        assertEquals(setOf(mom.id), child.share.verifiedGuardianIds())
    }
}
