package app.pulse4.android.data

import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Sport
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.training.ChangeProposal
import app.pulse4.training.DurationSpec
import app.pulse4.training.PlanHistory
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanService
import app.pulse4.training.ProposalStatus
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.StepType
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/**
 * Tabulka `plan_revision` neroste s každou úpravou plánu: každá revize nese celý plán, takže bez omezení by místo
 * rostlo s druhou mocninou počtu úprav. Drží se jen posledních [PlanHistory.KEEP_REVISIONS] revizí.
 */
class PlanRevisionRetentionTest {
    private fun unit(id: String, date: String) = ScheduledWorkout(
        id, Workout(id, "Klus", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "josef"), "josef", date,
    )

    private val evaMayPropose = ShareGrant(
        id = "g1", ownerId = "josef", recipients = setOf("eva"), fields = emptySet(), planRights = mapOf("p1" to PlanRight.PROPOSE),
        scope = TimeScope.continuousFrom(LocalDate.parse("2026-12-01")), createdAtMs = 0,
    )

    @Test
    fun `only the newest revisions are kept however often the plan changes`() = withJdbcRoomDb { db ->
        val store = RoomPlanStore(db)
        val service = PlanService(store)
        store.saveRevision(PlanRevision("p1", "josef", 1, null, "josef", 0, emptyList()))
        repeat(60) { i ->
            val head = store.head("p1")!!
            val op = if (i == 0) PlanOp.Add(unit("a", "2026-12-20")) else PlanOp.Replace(unit("a", "2026-12-${10 + i % 18}"))
            assertIs<SubmitResult.Accepted>(service.submit(ChangeProposal("e$i", "p1", head.revision, "josef", listOf(op), i.toLong()), i.toLong()))
        }
        val kept = store.revisions("p1").map { it.revision }
        assertEquals(61L, store.head("p1")!!.revision)
        assertEquals((PlanHistory.oldestKept(61)..61L).toList(), kept)
        assertEquals(PlanHistory.KEEP_REVISIONS, kept.size)
    }

    @Test
    fun `proposal made against a pruned version is shown as a conflict, never applied silently`() = withJdbcRoomDb { db ->
        val store = RoomPlanStore(db) { listOf(evaMayPropose) }
        val service = PlanService(store)
        store.saveRevision(PlanRevision("p1", "josef", 1, null, "josef", 0, listOf(unit("a", "2026-12-20"), unit("b", "2026-12-21"))))
        repeat(30) { i ->
            val head = store.head("p1")!!
            service.submit(ChangeProposal("e$i", "p1", head.revision, "josef", listOf(PlanOp.Replace(unit("b", "2026-12-2${i % 9}"))), 1), 1)
        }
        // Eva viděla plán ve verzi 2; ta už v úložišti není, takže nevíme, co se od ní změnilo.
        assertIs<SubmitResult.Pending>(service.submit(ChangeProposal("c1", "p1", 2, "eva", listOf(PlanOp.Remove("a")), 2), 2))
        val decided = service.decide("c1", accept = true, nowMs = 3, ownerId = "josef")
        val conflict = assertIs<SubmitResult.Conflict>(decided)
        assertEquals(setOf("a"), conflict.diff.overlap)
        assertEquals(ProposalStatus.CONFLICT, store.proposal("c1")?.second)
        assertEquals(listOf("a", "b"), store.head("p1")!!.workouts.map { it.id }.sorted())
    }
}
