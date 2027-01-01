package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.ui.consentBundles
import app.pulse4.android.ui.consentCircleName
import app.pulse4.android.ui.recentAnswers
import app.pulse4.android.ui.title
import app.pulse4.sharing.Category
import app.pulse4.sharing.ConsentStatus
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.ui.GrantEditor
import app.pulse4.ui.SharingChoice
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What a child chooses for a circle reaches the guardian as one question, and the answer comes back to the child. */
class ChildSharingRequestsTest : ConsentWorld() {
    private val child = Party("Ema", 10)
    private val mum = Party("Máma", 50)
    private val coach = Party("Trenér", 90)
    private val sharing = CircleSharingService({ child.db }, child.settings, child.outbox, { child.id }, { child.share })

    private fun view() = sharing.view(child.id, child.share.groups().getValue("c1"))
    private fun choose(choice: SharingChoice) = view().let { sharing.save(it, choice, sharing.plan(child.id, it, choice)) }
    private fun asked() = mum.share.pendingGuardianInboxNow()
    private fun later() = System.currentTimeMillis() + 10

    private fun inCircle() {
        link(child, mum)
        child.knows(coach)
        joinApproved(child, mum, coach, emptySet())
    }

    private fun toMum() = deliver(child, mum, later())
    private fun toChild() = deliver(mum, child, later())

    @Test
    fun `everything chosen at once is one question and the guardian may leave something out`() {
        inCircle()
        assertTrue(choose(SharingChoice(setOf(Category.SLEEP, Category.STEPS, Category.ACTIVITY), setOf(Field.ACT_ROUTE))).exceptionOrNull() is ConsentPendingException)
        toMum()
        val question = consentBundles(asked()).single()
        assertEquals(listOf(setOf(Category.SLEEP), setOf(Category.ACTIVITY), setOf(Category.STEPS)), question.items.map { i -> i.request.terms!!.fields.map { it.category }.toSet() })
        assertEquals(setOf(Field.ACT_ROUTE), question.extras)
        assertEquals("Sdílení do kruhu Fotbal", question.title({ it }) { consentCircleName(mum.share.consent.allItems(), child.id, it, emptyMap()) })
        assertTrue(child.share.effectiveGrants().isEmpty())

        val route = question.items.single { Category.ACTIVITY in it.request.terms!!.fields.map { f -> f.category } }.requestId
        assertTrue(mum.share.decideConsents(question.items.associate { it.requestId to (it.requestId != route) }).isSuccess)
        toChild()
        assertEquals(setOf(Category.SLEEP, Category.STEPS), child.share.effectiveGrants().flatMap { it.fields }.map { it.category }.toSet())
        assertTrue(view().waiting.isEmpty())
        val answers = recentAnswers(child.share.consent.items(ConsentRole.CHILD_OUT), System.currentTimeMillis()).groupBy { it.status }
        assertEquals(3, answers.getValue(ConsentStatus.APPROVED).size, "two kinds of data and the circle")
        assertEquals(route, answers.getValue(ConsentStatus.REJECTED).single().requestId)
        assertTrue(recentAnswers(child.share.consent.items(ConsentRole.CHILD_OUT), System.currentTimeMillis() + 25 * 3_600_000L).isEmpty())
    }

    @Test
    fun `what waits for the guardian is shown, not asked twice, and can be changed or withdrawn`() {
        inCircle()
        val first = SharingChoice(setOf(Category.SLEEP, Category.ACTIVITY))
        choose(first)
        toMum()
        assertEquals(first.categories, view().asking.categories)
        assertEquals(first, view().suggested)
        assertTrue(sharing.plan(child.id, view(), first).isEmpty, "the same choice asks for nothing new")

        val ids = asked().map { it.subjectId }.toSet()
        choose(SharingChoice(setOf(Category.ACTIVITY), setOf(Field.ACT_ROUTE)))
        toMum()
        val now = asked().single()
        assertTrue(now.subjectId in ids && Field.ACT_ROUTE in now.request.terms!!.fields, "the request for activities was replaced, sleep withdrawn")
        choose(SharingChoice())
        toMum()
        assertTrue(asked().isEmpty())
        assertTrue(view().asking.isEmpty)
    }

    @Test
    fun `the same direct sharing saved twice stays one question`() {
        link(child, mum)
        child.knows(coach)
        fun save(vararg kinds: Category) = child.share.saveGlobalDirectProfile(
            GrantEditor.buildGlobalGrant("g-${kinds.size}", child.id, emptyList(), kinds.toSet(), setOf(coach.id), emptySet(), today, now), emptyList(),
        )
        save(Category.SLEEP)
        save(Category.SLEEP, Category.STEPS)
        toMum()
        assertEquals("g-2", asked().single().subjectId)
    }

    @Test
    fun `an invitation from the guardian is asked about by itself, once, and still needs the approval`() {
        link(child, mum)
        child.db.contacts().upsert(ContactRow(coach.id, coach.name, coach.pubB64, "fp", 1L))
        fun circle(id: String, admin: Party) = Group(id, id, admin.id, admin.id, setOf(admin.id, child.id), 1L, admins = setOf(admin.id))
        membership(mum, child, circle("home", mum), now)
        membership(coach, child, circle("club", coach), now)
        child.share.consent.maintenance(child.id, later())
        toMum()
        val request = asked().single()
        assertEquals(ConsentSubject.CIRCLE_MEMBERSHIP to "home", request.subject to request.subjectId)
        assertTrue(child.share.groups().isEmpty())
        assertTrue(child.share.withdrawConsentRequest(request.requestId))
        child.share.consent.maintenance(child.id, later())
        toMum()
        assertTrue(asked().isEmpty(), "a withdrawn request is not repeated")
    }
}
