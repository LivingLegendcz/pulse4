package app.pulse4.android.di

import app.pulse4.android.data.CircleMemberKey
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.groupRowWithAuthor
import app.pulse4.android.data.groupRowWithOp
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sync.Kinds
import app.pulse4.sync.Outcome
import app.pulse4.sync.RejectReason
import app.pulse4.training.OutgoingStatus
import app.pulse4.training.PlanOp
import app.pulse4.training.ProposalStatus
import app.pulse4.training.SubmitResult
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Review H2-04 together with H2-V01: a training plan shared with a circle reaches every member its owner can
 * reach, also the ones the owner never paired with (their key came from the circle's admin), and such a member can
 * propose changes when the owner allowed it. Put together without this, the plan screen said "shared with the
 * circle" while only the owner's own contacts ever got a copy.
 *
 * Every phone has its own database; messages pass the real queue and the real receiver, which takes from such a
 * member only the kinds of [Kinds.circleScoped].
 */
class CircleSharedPlanTest {
    private val now = System.currentTimeMillis()
    private val today = LocalDate.now()
    private val plan = "plan-josef"
    private val runners = Group("c1", "Běžci", "admin", "admin", setOf("admin", "josef", "eva"), 1L, admins = setOf("admin"))

    /** The circle as [this] phone got it from its admin. */
    private fun PlanPhone.holds(group: Group) = phone.db.grants().upsertGroup(groupRowWithAuthor(group, group.adminId))

    /** The admin passed the keys of [members] on to this phone; it never paired with any of them. */
    private fun PlanPhone.reaches(vararg members: String) = phone.settings.put(
        CircleMemberKeys.KEY,
        CircleMemberKeys.encode(members.map { CircleMemberKey(it, "pub-$it", it, vouchedBy = "admin", circleId = "c1") }),
    )

    /** The admin paired with Josef and with Eva and made a circle of the three; Josef and Eva never met. */
    private inner class Runners(phones: SharePhones, group: Group = runners) {
        val admin = PlanPhone(phones.phone("admin", "josef", "eva"))
        val josef = PlanPhone(phones.phone("josef", "admin"))
        val eva = PlanPhone(phones.phone("eva", "admin"))

        init {
            admin.phone.db.grants().upsertGroup(groupRowWithOp(group, null))
            josef.holds(group); eva.holds(group)
            josef.reaches("eva"); eva.reaches("josef")
            assertNull(josef.phone.db.contacts().get("eva"), "precondition: the two are no contacts")
            assertTrue(josef.edit(plan, now, PlanOp.Add(unit("a", "2026-12-20"))) is SubmitResult.Accepted)
        }
    }

    @Test
    fun `a plan shared with a circle reaches a member its owner never paired with and follows the edits`() = SharePhones().use { phones ->
        val c = Runners(phones)
        c.josef.sharing.shareWithCircle(plan, "c1", PlanRight.VIEW, today, now).getOrThrow()

        assertEquals(listOf(Kinds.PLAN_REVISION), c.josef.phone.openTo("eva").map { it.kind })
        assertTrue(deliver(c.josef, c.eva, now).all { it is Outcome.Applied })
        assertTrue(deliver(c.josef, c.admin, now).all { it is Outcome.Applied })
        val copy = c.eva.plan("josef")
        assertEquals(PlanRight.VIEW to listOf("a"), copy.right to copy.plan.workouts.map { it.id })
        assertEquals(listOf("a"), c.admin.plan("josef").plan.workouts.map { it.id }, "and the contact as before")
        assertEquals(0, c.josef.phone.share.planAndEnqueue(now + 1), "a copy that was confirmed is not sent again")

        assertIs<SubmitResult.Accepted>(c.josef.edit(plan, now + 2, PlanOp.Replace(unit("a", "2026-12-22"))))
        deliver(c.josef, c.eva, now + 2)
        assertEquals("2026-12-22", c.eva.plan("josef").plan.workouts.single().date)
    }

    @Test
    fun `such a member proposes a change, sees it wait and gets the owner's answer`() = SharePhones().use { phones ->
        val c = Runners(phones)
        c.josef.sharing.shareWithCircle(plan, "c1", PlanRight.PROPOSE, today, now).getOrThrow()
        deliver(c.josef, c.eva, now)
        deliver(c.josef, c.admin, now)

        val proposal = c.eva.collaboration.propose(
            c.eva.plan("josef"), listOf(PlanOp.Replace(unit("a", "2026-12-21"))), "Nemůžu v sobotu", now + 1,
        ).getOrThrow()
        assertIs<Outcome.Applied>(deliver(c.eva, c.josef, now + 1).single())
        assertEquals(OutgoingStatus.DELIVERED, c.eva.collaboration.outgoing().single().status)
        val store = RoomPlanStore(c.josef.phone.db)
        assertEquals(ProposalStatus.PENDING, store.proposal(proposal.id)?.second)

        // A whole share run tidies the proposals up first: Eva still has the right, although she is no contact.
        c.josef.phone.share.planAndEnqueue(now + 2)
        assertEquals(ProposalStatus.PENDING, store.proposal(proposal.id)?.second)
        deliver(c.josef, c.eva, now + 2)
        assertEquals(OutgoingStatus.PENDING, c.eva.collaboration.outgoing().single().status, "the author sees that the proposal waits")

        assertIs<SubmitResult.Accepted>(c.josef.decide(proposal.id, accept = true, nowMs = now + 3))
        deliver(c.josef, c.eva, now + 3)
        deliver(c.josef, c.admin, now + 3)
        val answered = c.eva.collaboration.outgoing().single()
        assertEquals(OutgoingStatus.ACCEPTED, answered.status)
        assertEquals(c.eva.plan("josef").plan.revision, assertNotNull(answered.decision).newRevision)
        assertEquals("2026-12-21", c.eva.plan("josef").plan.workouts.single().date)
        assertEquals("2026-12-21", c.admin.plan("josef").plan.workouts.single().date)
        assertEquals(0, c.josef.phone.share.planAndEnqueue(now + 4))
    }

    @Test
    fun `a member nobody passed a key for gets nothing, and only what is shared with the circle goes to the others`() = SharePhones().use { phones ->
        val four = runners.copy(members = runners.members + "tom")
        val c = Runners(phones, four)
        // Shared with the circle: Tom is a member, but this phone has no key of his.
        c.josef.sharing.shareWithCircle(plan, "c1", PlanRight.VIEW, today, now).getOrThrow()
        assertEquals(setOf("admin", "eva"), c.josef.phone.db.outbox().openRows().mapTo(HashSet()) { it.recipient })

        // Shared with Eva by name, outside any circle: the key the admin passed on is for the circle only.
        deliver(c.josef, c.eva, now)
        deliver(c.josef, c.admin, now)
        c.josef.sharing.shares(plan).forEach { c.josef.sharing.stop(it.id, now + 1) }
        deliver(c.josef, c.eva, now + 1)
        assertEquals(emptyList(), c.eva.collaboration.sharedPlans(), "precondition: the circle's copy is gone")
        c.josef.sharing.shareWith(plan, setOf("eva"), PlanRight.VIEW, today, now + 2)
        c.josef.phone.share.planAndEnqueue(now + 3)
        assertEquals(emptyList(), c.josef.phone.openTo("eva"))
    }

    @Test
    fun `a member that leaves the circle loses its copy and its open proposal, and nothing waits for it in vain`() = SharePhones().use { phones ->
        val c = Runners(phones)
        c.josef.sharing.shareWithCircle(plan, "c1", PlanRight.PROPOSE, today, now).getOrThrow()
        deliver(c.josef, c.eva, now)
        val proposal = c.eva.collaboration.propose(c.eva.plan("josef"), listOf(PlanOp.Remove("a")), null, now + 1).getOrThrow()
        deliver(c.eva, c.josef, now + 1)

        // The admin removes Eva; both phones get the circle without her. Her key is kept for the clean-up.
        val without = runners.copy(members = setOf("admin", "josef"), version = 2L, removals = mapOf("eva" to 1))
        c.josef.holds(without); c.eva.holds(without)
        c.josef.phone.share.planAndEnqueue(now + 2)

        assertEquals(ProposalStatus.REJECTED, RoomPlanStore(c.josef.phone.db).proposal(proposal.id)?.second, "she may no longer change the plan")
        val open = c.josef.phone.openTo("eva")
        assertEquals(listOf(Kinds.PROJECTION_REMOVE to "plan"), open.map { it.kind to it.objectType }, "only the removal: her phone would take no answer any more")
        assertIs<Outcome.Applied>(deliver(c.josef, c.eva, now + 2).single())
        assertEquals(emptyList(), c.eva.collaboration.sharedPlans())

        // Nothing more leaves for her, and a new copy from Josef would not be taken either.
        assertIs<SubmitResult.Accepted>(c.josef.edit(plan, now + 3, PlanOp.Add(unit("b", "2026-12-23"))))
        assertEquals(0, c.josef.phone.share.planAndEnqueue(now + 4))
        assertEquals(emptyList(), c.josef.phone.openTo("eva"))
        val late = c.josef.phone.rowsTo("eva").first { it.kind == Kinds.PLAN_REVISION }
        assertEquals(RejectReason.UNKNOWN_CONTACT, assertIs<Outcome.Rejected>(c.eva.receiver.receive("josef", late.wire, now + 5)).reason)
    }
}
