package app.pulse4.android.di

import app.pulse4.android.notify.CONTACT_ROTATION_RECENT_MS
import app.pulse4.android.notify.FAMILY_NOTICE_RECENT_MS
import app.pulse4.android.notify.IncomingRequestNotifier
import app.pulse4.android.notify.RecordingPoster
import app.pulse4.android.notify.withFamilyNotices
import app.pulse4.android.ui.KEY_BIRTH_DATE
import app.pulse4.sharing.AgeState
import app.pulse4.sync.Outcome
import app.pulse4.ui.IncomingRequest
import app.pulse4.ui.RequestKind
import java.time.Instant
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Review B-05 / I-01 × H2-03 (integration of batch 2): what a guardian's and a child's phone show as system
 * notifications when a guardian is being replaced, a child's phone reports coming of age, or a contact moves to a new
 * key. The time a guardian has to refuse or object runs only while the guardian's phone has the message, so a guardian
 * who is not told loses it unheard. Real phones of [IdentityWorld]; only the Android notification is recorded.
 */
internal class FamilyNoticeNotificationsTest : IdentityWorld() {
    private val day = 24L * 3600 * 1000

    /** The notifications of one phone: the production sources over the phone's own services, and a clock of the test. */
    private inner class Notes(val phone: Phone) {
        val poster = RecordingPoster()
        var clock = now
        val notifier = IncomingRequestNotifier(phone.settings, poster)
            .withFamilyNotices({ phone.family }, { phone.identity }, phone.db, { phone.id }, { phone.share.ageState() }, nowMs = { clock })

        /** What the app does after every received message and before every exchange. */
        fun sync(at: Long): Notes = apply {
            clock = at
            notifier.reconcile()
        }

        val visible: Collection<IncomingRequest> get() = poster.visible.values
        fun visible(kind: RequestKind) = visible.filter { it.kind == kind }
    }

    private fun step(phone: Phone, from: Long, ms: Long): Long {
        phone.realtimeMs += ms
        return from + ms
    }

    private fun run(phone: Phone, at: Long) = phone.family.maintenance(phone.id, at)

    @Test
    fun `a guardian is alerted to a replacement, again with every repetition, until the guardian refuses, and the child learns of the refusal`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val other = Phone("Other", 3)
        link(child, mom, now)
        val momNotes = Notes(mom)
        val otherNotes = Notes(other)
        val childNotes = Notes(child)
        child.knows(other); other.knows(child)
        val s = child.family.startSuccession(mom.id, other.id, now + 100).getOrThrow()
        deliver(child, other, now + 101)
        assertNotNull(other.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(other, child, now + 103)
        assertTrue(momNotes.sync(now + 103).visible.isEmpty(), "nothing reached mom's phone yet")

        assertTrue(deliver(child, mom, now + 104).any { it is Outcome.Applied })
        val first = momNotes.sync(now + 104).visible.single()
        assertEquals(RequestKind.GUARDIAN_SUCCESSION to "Kid", first.kind to first.from)
        assertEquals("${s.id}#0", first.key)
        assertTrue(otherNotes.sync(now + 104).visible.isEmpty(), "the proposed phone has nothing to refuse: its request is the family link")
        momNotes.sync(now + 105)
        assertEquals(1, momNotes.poster.posted.size, "the same notice is not announced twice")

        // The child's phone repeats the notice while the replacement waits: every repetition alerts mom again.
        var t = step(child, now + 200, 2 * day)
        run(child, t)
        val reminder = child.family.successions().single().reminder
        assertTrue(reminder > 0, "precondition: the notice was repeated")
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        val again = momNotes.sync(t).visible.single()
        assertEquals("${s.id}#$reminder", again.key)
        assertEquals(listOf(first.tag, again.tag), momNotes.poster.alerted, "the repetition made a sound of its own")

        // Mom refuses: her notification goes, the child's phone says who refused.
        assertTrue(mom.family.vetoSuccession(s.childId, s.id, t + 1).isSuccess)
        assertTrue(momNotes.sync(t + 1).visible.isEmpty(), "a refused replacement asks for nothing any more")
        assertTrue(deliver(mom, child, t + 2).all { it is Outcome.Applied })
        val refused = childNotes.sync(t + 2).visible.single()
        assertEquals(RequestKind.GUARDIAN_SUCCESSION_REFUSED to "Mom", refused.kind to refused.from)
        assertEquals(s.id, refused.key)
        // The ended replacement reaches the phones: nobody is asked again.
        deliver(child, mom, t + 3)
        deliver(child, other, t + 3)
        assertTrue(momNotes.sync(t + 3).visible.isEmpty() && otherNotes.sync(t + 3).visible.isEmpty())
        // The notice lives as long as the card in Settings → Family.
        assertEquals(1, childNotes.sync(t + 2 + FAMILY_NOTICE_RECENT_MS - 1).visible.size)
        assertTrue(childNotes.sync(t + 2 + FAMILY_NOTICE_RECENT_MS + 1).visible.isEmpty())
        assertEquals(1, childNotes.poster.posted.size)
    }

    @Test
    fun `a guardian is alerted to a claim of majority and its end, and an objection is shown to the child while the supervision lasts`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        val momNotes = Notes(mom)
        val childNotes = Notes(child)
        child.settings.put(KEY_BIRTH_DATE, Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(19).toString())
        run(child, now + 1)
        assertTrue(deliver(child, mom, now + 2).all { it is Outcome.Applied })
        val claimedAt = mom.family.majorityNotices().single().claim.claimedAtMs
        val claim = momNotes.sync(now + 2).visible.single()
        assertEquals(RequestKind.MAJORITY_CLAIM to "Kid", claim.kind to claim.from)
        assertEquals("${child.id}@$claimedAt#0", claim.key)

        assertTrue(mom.family.objectToMajority(child.id, now + 3).isSuccess)
        assertTrue(momNotes.sync(now + 3).visible.isEmpty(), "mom decided: nothing waits for her")
        assertTrue(deliver(mom, child, now + 4).all { it is Outcome.Applied })
        val objected = childNotes.sync(now + 4).visible.single()
        assertEquals(RequestKind.MAJORITY_OBJECTED to "Mom", objected.kind to objected.from)
        assertEquals(1, childNotes.sync(now + 40 * day).visible.size, "the objection stands as long as the supervision")

        // The guardian's own release ends the supervision: the child's notice about the objection goes with it.
        assertTrue(mom.share.releaseAge(child.id, now + 41 * day).isSuccess)
        deliver(mom, child, now + 41 * day + 1)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(childNotes.sync(now + 41 * day + 2).visible.isEmpty())
    }

    @Test
    fun `the end of the supervision by the birth date is announced to the guardian once and replaces the claim`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        link(child, mom, now)
        val momNotes = Notes(mom)
        child.settings.put(KEY_BIRTH_DATE, Instant.ofEpochMilli(now).atZone(ZoneId.systemDefault()).toLocalDate().minusYears(18).toString())
        run(child, now + 1)
        deliver(child, mom, now + 2)
        assertEquals(listOf(RequestKind.MAJORITY_CLAIM), momNotes.sync(now + 2).visible.map { it.kind })
        run(child, now + 3)

        // The child's phone repeats the claim every week; mom is alerted each time her phone takes a repetition.
        var t = step(child, now + 3, 8 * day)
        run(child, t)
        assertTrue(deliver(child, mom, t).any { it is Outcome.Applied })
        val repeated = momNotes.sync(t).visible.single()
        assertEquals(RequestKind.MAJORITY_CLAIM, repeated.kind)
        assertTrue(repeated.key.endsWith("#${mom.family.majorityNotices().single().claim.reminder}") && !repeated.key.endsWith("#0"))
        assertEquals(2, momNotes.poster.alerted.size)

        // Audit 10 (27): the period is over and mom's phone answers the last call.
        t = heardAfterPeriod(child, mom, step(child, t, 23 * day))
        run(child, t)
        assertEquals(AgeState.ADULT, child.share.ageState())
        assertTrue(deliver(child, mom, t + 1).all { it is Outcome.Applied })
        val released = momNotes.sync(t + 1).visible.single()
        assertEquals(RequestKind.MAJORITY_RELEASED to "Kid", released.kind to released.from)
        momNotes.sync(t + 2)
        assertEquals(1, momNotes.poster.posted.count { it.startsWith("MAJORITY_RELEASED:") })
        assertTrue(momNotes.sync(t + 1 + FAMILY_NOTICE_RECENT_MS + 1).visible.isEmpty(), "an old notice does not stay for ever")
    }

    @Test
    fun `a contact's signed change of key is announced under the name the phone knows, and only for a while`() {
        val alice = Phone("Alice", 1)
        val bob = Phone("Bob", 2)
        listOf(alice, bob).forEach { assertTrue(it.share.declareAge(AgeState.ADULT, now)) }
        alice.knows(bob); bob.knows(alice)
        val bobNotes = Notes(bob)
        val aliceNotes = Notes(alice)
        assertTrue(bobNotes.sync(now).visible.isEmpty())

        val progress = alice.identity.startRotation(now + 10).getOrThrow()
        assertTrue(deliver(alice, bob, now + 11).single() is Outcome.Applied)
        assertEquals(listOf(progress.newId), bob.rotatedContacts, "the hook ran inside the receive")
        val notice = bobNotes.sync(now + 11).visible.single()
        assertEquals(RequestKind.CONTACT_KEY_CHANGED to "Alice", notice.kind to notice.from)
        assertTrue(notice.key.startsWith(progress.newId + "@"))

        // Alice's own phone made the change herself: it shows her nothing, before the switch or after it.
        assertTrue(alice.identity.requestSwitch(force = false))
        assertTrue(alice.restart(now + 20))
        assertTrue(aliceNotes.sync(now + 21).visible.isEmpty())
        assertEquals(1, bobNotes.sync(now + 11 + CONTACT_ROTATION_RECENT_MS - 1).visible.size)
        assertTrue(bobNotes.sync(now + 11 + CONTACT_ROTATION_RECENT_MS + 1).visible.isEmpty())
        assertEquals(1, bobNotes.poster.posted.size)
    }

    @Test
    fun `a change confirmed in person on this phone is not announced to its own user`() {
        val child = Phone("Kid", 1)
        val mom = Phone("Mom", 2)
        val momNew = Phone("Mom new phone", 3)
        link(child, mom, now)
        val childNotes = Notes(child)
        child.knows(momNew); momNew.knows(child)
        val s = child.family.startSuccession(mom.id, momNew.id, now + 100).getOrThrow()
        deliver(child, momNew, now + 101)
        assertNotNull(momNew.share.respondFamilyLink(s.newLinkId, true, now + 102))
        deliver(momNew, child, now + 103)
        var t = step(child, now + 200, 28 * day)
        run(child, t)
        t = step(child, t, day)
        run(child, t)
        assertNotNull(child.identity.aliases().aliasOf(mom.id), "precondition: the replacement was completed on the child's phone")
        assertTrue(childNotes.sync(t).visible.isEmpty(), "the child did it: no notification about its own action")
    }
}
