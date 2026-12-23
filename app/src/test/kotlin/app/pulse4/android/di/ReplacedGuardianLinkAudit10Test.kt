package app.pulse4.android.di

import app.pulse4.android.notify.FAMILY_NOTICE_RECENT_MS
import app.pulse4.android.ui.successionNoticeShown
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.GuardianSuccession
import app.pulse4.sharing.SuccessionStatus
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Tenth security audit, follow-up to finding 4: the phone of a guardian that a completed succession replaced. The
 * child's phone retired the link, but the replaced phone kept it and went on listing the child as one it supervises.
 * The link ends there now with the child's notice of the completion, and with nothing else: the completion of a
 * succession the phone never saw waiting, somebody else's notice, a completion that replaced another guardian, and
 * one that turns up after the guardian was linked anew end no supervision.
 */
internal class ReplacedGuardianLinkAudit10Test : IdentityWorld() {
    private val day = 24L * 3600 * 1000
    private val hour = 3_600_000L

    /** Both clocks of [phone] move [ms] ahead; returns the new wall time. */
    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    /** [days] days pass on [phone], one run of the maintenance a day, nothing delivered; returns the new wall time. */
    private fun daysAlone(phone: Phone, from: Long, days: Int): Long {
        var t = from
        repeat(days) {
            t = step(phone, t, day)
            run(phone, t)
        }
        return t
    }

    /** The child starts replacing [old] by [new]; the new phone accepts the link. */
    private fun startAccepted(child: Phone, old: Phone, new: Phone, at: Long): GuardianSuccession {
        child.knows(new); new.knows(child)
        val s = child.family.startSuccession(old.id, new.id, at).getOrThrow()
        deliver(child, new, at + 1)
        assertNotNull(new.share.respondFamilyLink(s.newLinkId, true, at + 2))
        deliver(new, child, at + 3)
        return s
    }

    /** [guardian]'s phone takes the waiting notice and confirms it; the child's phone sees the confirmation. */
    private fun shown(child: Phone, guardian: Phone, at: Long) {
        assertTrue(exchange(child, guardian, at).any { it is Outcome.Applied })
        run(child, at + 1)
    }

    /** The links to [child] as [guardian]'s phone holds them. */
    private fun links(guardian: Phone, child: Phone) =
        guardian.share.familyLinks().filter { it.parentId == guardian.id && it.childId == child.id }

    /** The children the guardian's screen lists as supervised from this phone (`MyChildrenSection`). */
    private fun supervised(guardian: Phone) = guardian.share.familyLinks()
        .filter { it.parentId == guardian.id && it.status == FamilyLinkStatus.VERIFIED && it.childAgeProfile == AgeProfile.MINOR }
        .map { it.childId }

    private fun notice(guardian: Phone, child: Phone, id: String) = guardian.family.successionNotices().single { it.isOf(child.id, id) }

    /** The sharing requests of its children that [guardian] has still to decide. */
    private fun openRequests(guardian: Phone) =
        guardian.share.pendingGuardianInboxNow().filter { it.subject == ConsentSubject.SHARE_GRANT }.map { it.subjectId }

    @Test
    fun `the replaced guardian's phone shows its link as ended once the succession it saw waiting completed`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val coach = Phone("Coach", 4)
        val link = link(child, mom, now)
        // What mom decided before, and a request she has not decided yet.
        child.knows(coach)
        assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-decided", setOf(coach.id))).isFailure)
        approveAll(child, mom, now + 10)
        assertTrue(child.share.saveGrantWithPolicy(grant(child, "g-open", setOf(coach.id))).isFailure)
        deliver(child, mom, now + 20)
        assertEquals(listOf("g-open"), openRequests(mom))

        // Mom's phone shows the notice of the replacement. Then it is put away; nothing is heard from it for weeks.
        val s = startAccepted(child, mom, second, now + 100)
        shown(child, mom, now + 104)
        val t = daysAlone(child, now + 200, 29)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertEquals(setOf(second.id), child.share.verifiedGuardianIds())
        assertEquals(listOf(child.id), supervised(mom), "so far mom's phone knows nothing of the end")

        // The old phone is switched on again: the child's notice of the end reaches it at the old address.
        assertTrue(exchange(child, mom, t + 1).any { it is Outcome.Applied })
        val n = notice(mom, child, s.id)
        assertEquals(SuccessionStatus.COMPLETED to false, n.succession.status to n.unexpected)
        assertEquals(t + 1, n.linkEndedAtMs, "the notice says that the supervision from this phone is over")
        assertEquals(emptyList(), supervised(mom), "the child was still listed as supervised from this phone")
        val ended = links(mom, child).single()
        assertEquals(link.id to FamilyLinkStatus.REVOKED, ended.id to ended.status, "the link stays on record, as an ended one")
        // What she approved stays as it was; what she never decided is void (the child's request, and the ordinary
        // request to add the new phone as a guardian); the notice stays on the screen.
        val rows = mom.share.consent.items(ConsentRole.GUARDIAN_IN).associate { it.subjectId to it.status }
        val expected = mapOf("g-decided" to ConsentStatus.APPROVED, "g-open" to ConsentStatus.REVOKED, second.id to ConsentStatus.REVOKED)
        assertEquals(expected, rows)
        assertTrue(mom.share.pendingGuardianInboxNow().isEmpty())
        assertTrue(successionNoticeShown(n, t + 2))
        // Nothing goes back to the child about it (its phone ended the link itself), and nobody is alarmed.
        assertTrue(mom.outbox.due(t + 2).none { it.kind == Kinds.FAMILY_LINK_REVOKE })
        assertTrue(mom.notices.none { it.first == FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED })
        // The same notice once more changes nothing.
        assertTrue(exchange(child, mom, t + 3).none { it is Outcome.Applied })
        assertEquals(n, notice(mom, child, s.id))
    }

    @Test
    fun `a guardian replaced over her refusal sees the link ended and the completion marked as against the rule`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        link(child, mom, now)
        val s = startAccepted(child, mom, second, now + 100)
        shown(child, mom, now + 104)
        assertTrue(mom.family.vetoSuccession(child.id, s.id, now + day).isSuccess)
        // Her refusal never arrives (the child's phone stays out of her reach), and after four weeks of silence the
        // replacement completes. The notice of the end reaches her phone another way.
        val t = daysAlone(child, now + 200, 29)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        mom.notices.clear()
        assertTrue(deliver(child, mom, t + 1).any { it is Outcome.Applied })

        val n = notice(mom, child, s.id)
        assertTrue(n.unexpected, "the mark of a completion over her refusal stays")
        assertNotNull(n.vetoedAtMs)
        assertEquals(t + 1, n.linkEndedAtMs)
        assertEquals(emptyList(), supervised(mom))
        assertEquals(FamilyLinkStatus.REVOKED, links(mom, child).single().status)
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED to child.id), mom.notices)
    }

    @Test
    fun `the completion of a succession the phone never saw waiting ends nothing`() {
        // Mom's phone was off for the whole succession. It never held the waiting notice, so there was nothing its
        // person could refuse, and what arrives now is one message from the child's phone. One message does not end a
        // supervision: she is told what happened, and the link stays until she ends it herself.
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val link = link(child, mom, now)
        val s = startAccepted(child, mom, second, now + 100)
        val t = daysAlone(child, now + 200, 29)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        assertTrue(deliver(child, mom, t + 1).any { it is Outcome.Applied })

        val n = notice(mom, child, s.id)
        assertEquals(SuccessionStatus.COMPLETED to true, n.succession.status to n.unexpected)
        assertNull(n.linkEndedAtMs)
        assertEquals(listOf(child.id), supervised(mom))
        assertEquals(link.id to FamilyLinkStatus.VERIFIED, links(mom, child).single().let { it.id to it.status })
        assertEquals(listOf(FamilyNoticeKind.SUCCESSION_COMPLETED_UNEXPECTED to child.id), mom.notices)
        // She can end it herself, the ordinary way.
        assertTrue(mom.share.consent.revokeFamilyLink(link.id, t + 2).isSuccess)
        assertEquals(emptyList(), supervised(mom))
    }

    @Test
    fun `only the child's own notice ends the link - a forged one, another sender's and another child's end nothing`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val sibling = Phone("Sibling", 5)
        val stranger = Phone("Stranger", 6)
        link(child, mom, now)
        link(sibling, mom, now + 5)
        mom.knows(stranger); stranger.knows(mom)
        val s = startAccepted(child, mom, second, now + 100)
        shown(child, mom, now + 104)
        val waiting = notice(mom, child, s.id).succession
        fun completedBy(sender: Phone) = Wire.json.encodeToString(
            GuardianSuccession.serializer(),
            waiting.copy(childId = sender.id, status = SuccessionStatus.COMPLETED, finishedAtMs = now + 200),
        )

        // Forged: the child's notice, as completed, sent by somebody else. The proposed phone knows every field of it.
        val forged = completedBy(child)
        assertEquals(HandlerResult.Rejected(RejectReason.NOT_PERMITTED), mom.family.onSuccessionNotice(mom.id, second.id, forged, now + 201))
        assertEquals(HandlerResult.Rejected(RejectReason.NOT_PERMITTED), mom.family.onSuccessionNotice(mom.id, stranger.id, forged, now + 202))
        // Another sender's own notice under the same id: it is that sender's notice, about nobody's link.
        assertIs<HandlerResult.Applied>(mom.family.onSuccessionNotice(mom.id, stranger.id, completedBy(stranger), now + 203))
        // Another child of the same guardian, under the same id: its word is about its own supervision only, and its
        // phone never showed a succession waiting.
        assertIs<HandlerResult.Applied>(mom.family.onSuccessionNotice(mom.id, sibling.id, completedBy(sibling), now + 204))

        assertEquals(setOf(child.id, sibling.id), supervised(mom).toSet())
        assertTrue(mom.family.successionNotices().all { it.linkEndedAtMs == null })
        assertEquals(SuccessionStatus.WAITING, notice(mom, child, s.id).succession.status, "the child's notice still waits")
        assertTrue(mom.family.vetoSuccession(child.id, s.id, now + 205).isSuccess, "and can still be refused")
    }

    @Test
    fun `the completion that replaced another guardian leaves a co-guardian's link alone`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val dad = Phone("Dad", 3)
        val momNew = Phone("Mom new phone", 4)
        link(child, mom, now)
        addGuardian(child, dad, approver = mom, at = now + 10)
        val s = startAccepted(child, mom, momNew, now + 100)
        // Dad's phone shows the notice, and he approves the new phone the ordinary way after the week.
        assertTrue(deliver(child, dad, now + 104).any { it is Outcome.Applied })
        run(child, now + 104)
        var t = step(child, now + 104, 8 * day)
        run(child, t)
        child.share.consent.maintenance(child.id, t)
        approveAll(child, dad, t + 1)
        t = step(child, t, hour)
        run(child, t)
        t = step(child, t, 2 * hour)
        run(child, t)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)

        assertTrue(deliver(child, dad, t + 1).any { it is Outcome.Applied })
        val n = notice(dad, child, s.id)
        assertEquals(SuccessionStatus.COMPLETED, n.succession.status)
        assertNull(n.linkEndedAtMs)
        assertEquals(listOf(child.id), supervised(dad), "dad saw the succession waiting, but it was not he who was replaced")
        assertEquals(setOf(dad.id, momNew.id), child.share.verifiedGuardianIds())
    }

    @Test
    fun `a completion that arrives after the guardian was linked anew does not end the new supervision`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        val coach = Phone("Coach", 4)
        val old = link(child, mom, now)
        val s = startAccepted(child, mom, second, now + 100)
        shown(child, mom, now + 104)
        val t = daysAlone(child, now + 200, 29)
        assertEquals(SuccessionStatus.COMPLETED, child.family.successions().single().status)
        // The notice of the end leaves the child's phone and stays somewhere on the way (a mailbox, a relay).
        val forMom = child.outbox.due(t + 1).filter { it.recipient == mom.id }
        val late = forMom.single { it.kind == Kinds.GUARDIAN_SUCCESSION_NOTICE }.wire
        forMom.forEach { item ->
            child.db.outbox().find(item.eventId)?.let { child.db.outbox().update(it.copy(state = DeliveryState.CANCELLED.name)) }
        }

        // Mom's phone is found, and the family makes her a guardian again the ordinary way: a new link, approved by
        // the guardian the child has now. The child asks her for a decision under it.
        child.knows(mom)
        val anew = addGuardian(child, mom, approver = second, at = t + 10)
        assertEquals(setOf(second.id, mom.id), child.share.verifiedGuardianIds())
        child.knows(coach)
        assertTrue(child.share.consent.requestGuardianConsent(grant(child, "g-open", setOf(coach.id)), t + 20).isSuccess)
        deliver(child, mom, t + 21)
        assertEquals(listOf("g-open"), openRequests(mom))

        // Now the old completion arrives: delivered late, or sent again by whoever held it. It is the child's own,
        // authentic notice, and the phone did see that succession waiting.
        assertIs<Outcome.Applied>(mom.receiver.receive(child.id, late, t + 30))
        assertEquals(listOf(child.id), supervised(mom), "the new supervision goes on")
        assertEquals(
            mapOf(old.id to FamilyLinkStatus.REVOKED, anew.id to FamilyLinkStatus.VERIFIED),
            links(mom, child).associate { it.id to it.status },
            "only the link that the succession replaced ended",
        )
        assertNull(notice(mom, child, s.id).linkEndedAtMs, "the phone still supervises the child and does not say otherwise")
        assertEquals(listOf("g-open"), openRequests(mom), "what the child asked since is still hers to decide")
    }

    @Test
    fun `the notice of the end stays on the screen for a month from when this phone learnt of it`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val second = Phone("Second phone", 3)
        link(child, mom, now)
        val s = startAccepted(child, mom, second, now + 100)
        shown(child, mom, now + 104)
        val t = daysAlone(child, now + 200, 29)
        // The child's phone wrote the date of the end. Mom's phone takes the notice six weeks later (it lay in a
        // mailbox): by the child's date it would never have been shown, and the child just vanished from her list.
        val learnt = t + 42 * day
        assertTrue(deliver(child, mom, learnt).any { it is Outcome.Applied })
        val n = notice(mom, child, s.id)
        assertEquals(learnt, n.linkEndedAtMs)
        assertTrue(learnt - assertNotNull(n.succession.finishedAtMs) > FAMILY_NOTICE_RECENT_MS)
        assertTrue(successionNoticeShown(n, learnt + day))
        assertTrue(successionNoticeShown(n, learnt + FAMILY_NOTICE_RECENT_MS - 1))
        assertFalse(successionNoticeShown(n, learnt + FAMILY_NOTICE_RECENT_MS))
        // A notice from before this phone noted when it learnt of the end counts by the child's date, as it did.
        assertFalse(successionNoticeShown(n.copy(completedSeenAtMs = null), learnt + day))
        assertTrue(successionNoticeShown(n.copy(completedSeenAtMs = null), assertNotNull(n.succession.finishedAtMs) + day))
    }
}
