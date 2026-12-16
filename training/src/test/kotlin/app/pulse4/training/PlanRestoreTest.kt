package app.pulse4.training

import app.pulse4.domain.Sport
import app.pulse4.sharing.PlanRight
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * H2-05 / I-02: plán obnovený ze zálohy na novém telefonu (nová identita) musí jít dál upravovat a nesmí se při
 * slučování s místním plánem nic ztratit ani vrátit.
 */
class PlanRestoreTest {
    private val oldIdentity = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    private val newIdentity = "ffeeddccbbaa99887766554433221100"
    private val coach = "0123456789abcdef0123456789abcdef"

    private fun workout(id: String, owner: String) = Workout(
        id = id,
        name = "Tempo",
        sport = Sport.RUNNING,
        nodes = listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(1200), TargetSpec.HeartRate(150, 165))),
        ownerId = owner,
    )

    private fun scheduled(id: String, owner: String = oldIdentity, athlete: String = owner, date: String = "2026-12-14") =
        ScheduledWorkout(id, workout("w-$id", owner), athlete, date)

    private fun revision(n: Long, owner: String, vararg workouts: ScheduledWorkout, planId: String = "plan-a1b2c3d4", at: Long = n * 1_000L) =
        PlanRevision(planId, owner, n, if (n == 1L) null else n - 1, owner, at, workouts.toList())

    private fun addProposal(planId: String, base: Long, author: String, id: String) = ChangeProposal(
        id = "p-$id", planId = planId, baseRevision = base, authorId = author,
        ops = listOf(PlanOp.Add(scheduled(id, author))), createdAtMs = 9_000L,
    )

    @Test fun `user can edit their own plan after restoring the backup on a new phone`() {
        val restoredHead = revision(7, oldIdentity, scheduled("sw0"))
        val store = InMemoryPlanStore(restoredHead)
        // Bez převzetí plán vlastníka s novou identitou odmítne: přesně tohle uživatel po obnově viděl.
        assertIs<SubmitResult.Rejected>(PlanService(store).submit(addProposal(restoredHead.planId, 7, newIdentity, "sw1"), 2_000L))

        val adopted = PlanOwnership.adopt(store, restoredHead.planId, newIdentity, 1_500L)

        assertEquals(8L, adopted?.revision)
        assertEquals(newIdentity, store.head(restoredHead.planId)?.ownerId)
        val result = PlanService(store).submit(addProposal(restoredHead.planId, 8, newIdentity, "sw1"), 2_000L)
        assertIs<SubmitResult.Accepted>(result, "Restored own plan is not editable by its restorer: $result")
        assertEquals(listOf("sw0", "sw1"), result.revision.workouts.map { it.id })
    }

    @Test fun `adoption appends a revision keeps history and rewrites only what belonged to the old owner`() {
        val foreign = ScheduledWorkout("sw-coach", workout("w-coach", coach), oldIdentity, "2026-12-20")
        val head = revision(3, oldIdentity, scheduled("sw1"), foreign)
        val store = InMemoryPlanStore(head)

        val adopted = requireNotNull(PlanOwnership.adopt(store, head.planId, newIdentity, 5_000L))

        assertEquals(listOf(3L, 4L), store.revisions(head.planId).map { it.revision })
        assertEquals(oldIdentity, store.revisions(head.planId).first().ownerId, "starší revize se nepřepisuje")
        assertEquals(3L, adopted.parent)
        assertEquals(newIdentity, adopted.authorId)
        assertEquals(listOf(newIdentity, newIdentity), adopted.workouts.map { it.athleteId })
        assertEquals(listOf(newIdentity, coach), adopted.workouts.map { it.workout.ownerId }, "jednotka trenéra zůstává trenérova")
        assertEquals(head.contentHash, adopted.contentHash, "obsah plánu se převzetím nemění")
        assertTrue(adopted.touchedIds.isEmpty())
    }

    @Test fun `adoption is a no-op for the owner and for a missing plan`() {
        val head = revision(2, newIdentity, scheduled("sw1", newIdentity))
        val store = InMemoryPlanStore(head)
        assertNull(PlanOwnership.adopt(store, head.planId, newIdentity, 5_000L))
        assertNull(PlanOwnership.adopt(store, "plan-missing", newIdentity, 5_000L))
        assertEquals(1, store.revisions(head.planId).size)
    }

    @Test fun `proposal that waited across the adoption can still be decided by the new owner`() {
        val head = revision(1, oldIdentity, scheduled("sw1"))
        val store = InMemoryPlanStore(head).also { it.grant(head.planId, coach, PlanRight.PROPOSE) }
        val service = PlanService(store)
        assertIs<SubmitResult.Pending>(service.submit(addProposal(head.planId, 1, coach, "sw2"), 2_000L))

        PlanOwnership.adopt(store, head.planId, newIdentity, 3_000L)

        val decided = service.decide("p-sw2", accept = true, nowMs = 4_000L, ownerId = newIdentity)
        assertIs<SubmitResult.Accepted>(decided, "převzetí nesmí vytvořit konflikt s čekajícím návrhem: $decided")
        assertEquals(listOf("sw1", "sw2"), decided.revision.workouts.map { it.id })
    }

    @Test fun `same revision is recognised even when an address migration rewrote the owner inside it`() {
        val a = revision(4, oldIdentity, scheduled("sw1"), scheduled("sw2"))
        val remapped = a.copy(ownerId = newIdentity, authorId = newIdentity, workouts = a.workouts.map { it.copy(athleteId = newIdentity) })
        assertTrue(PlanMerge.sameRevision(a, remapped))
        assertTrue(!PlanMerge.sameRevision(a, a.copy(createdAtMs = a.createdAtMs + 1)))
        assertTrue(!PlanMerge.sameRevision(a, a.copy(workouts = a.workouts.take(1))))
        assertTrue(!PlanMerge.sameRevision(a, a.copy(revision = 5, parent = 4)))
    }

    @Test fun `merge adds what the backup gained and never returns what was removed locally`() {
        val ancestor = revision(2, oldIdentity, scheduled("kept"), scheduled("removed-locally"), scheduled("changed-locally"))
        val changed = scheduled("changed-locally", date = "2027-01-05")
        val localHead = revision(4, newIdentity, scheduled("kept", newIdentity), changed, scheduled("local-new", newIdentity))
        val backupHead = revision(3, oldIdentity, scheduled("kept"), scheduled("removed-locally"), scheduled("changed-locally"), scheduled("backup-new"))

        val merged = requireNotNull(PlanMerge.merge(localHead, backupHead, ancestor, 7_000L))

        assertEquals(listOf("kept", "changed-locally", "local-new", "backup-new"), merged.workouts.map { it.id })
        assertEquals("2027-01-05", merged.workouts.first { it.id == "changed-locally" }.date, "místní úprava má přednost")
        assertEquals(5L, merged.revision)
        assertEquals(4L, merged.parent)
        assertEquals(newIdentity, merged.ownerId)
        assertEquals(setOf("backup-new"), merged.touchedIds)
        val added = merged.workouts.last()
        assertEquals(newIdentity, added.athleteId, "doplněná jednotka patří místnímu vlastníkovi")
        assertEquals(newIdentity, added.workout.ownerId)
    }

    @Test fun `merge without a common ancestor keeps both sides and is empty when nothing is missing`() {
        val localHead = revision(2, newIdentity, scheduled("a", newIdentity), planId = "plan-ffeeddcc")
        val backupHead = revision(9, oldIdentity, scheduled("a"), scheduled("b"), scheduled("c"))

        val merged = requireNotNull(PlanMerge.merge(localHead, backupHead, ancestor = null, nowMs = 7_000L))

        assertEquals("plan-ffeeddcc", merged.planId)
        assertEquals(listOf("a", "b", "c"), merged.workouts.map { it.id })
        assertNull(PlanMerge.merge(merged, backupHead, ancestor = null, nowMs = 8_000L), "opakovaná obnova nic nepřidá")
    }
}
