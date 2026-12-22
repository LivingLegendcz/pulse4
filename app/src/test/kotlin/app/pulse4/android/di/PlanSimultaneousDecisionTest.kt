package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Sport
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.training.ChangeProposal
import app.pulse4.training.DurationSpec
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.PlanService
import app.pulse4.training.PlanStore
import app.pulse4.training.ProposalStatus
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.StepType
import app.pulse4.training.SubmitResult
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.time.LocalDate
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/**
 * Dvě změny plánu ve stejném okamžiku (H2-04): vlastník přijme dva návrhy naráz (dvě ťuknutí, dvě zařízení obrazovky),
 * nebo upraví plán ve chvíli, kdy rozhoduje o návrhu. Každá změna čte hlavu plánu a zapisuje novou revizi v jedné
 * transakci, takže se dvě změny nikdy neopřou o stejnou hlavu: druhá vidí výsledek první a buď se na něj přenese
 * (nedotýká se stejných tréninků), nebo skončí jako viditelný konflikt. Žádná se neztratí a žádná nepřepíše druhou.
 */
class PlanSimultaneousDecisionTest {
    private fun unit(id: String, date: String) = ScheduledWorkout(
        id, Workout(id, "Klus", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), OWNER), OWNER, date,
    )

    private val evaMayPropose = ShareGrant(
        id = "g1", ownerId = OWNER, recipients = setOf("eva"), fields = emptySet(), planRights = mapOf(PLAN to PlanRight.PROPOSE),
        scope = TimeScope.continuousFrom(LocalDate.parse("2026-12-01")), createdAtMs = 0,
    )

    /**
     * Úložiště, ve kterém se dvě změny u hlavy plánu potkají, kdykoli je od sebe nic nedrží: kdo hlavu přečte první,
     * počká na druhého. Když změny odděluje transakce, druhý se k hlavě nedostane, dokud první nedokončí, a první
     * po krátkém čekání pokračuje sám. Bez transakce by obě změny vyšly ze stejné hlavy.
     */
    private class MeetingStore(private val inner: PlanStore) : PlanStore by inner {
        private val met = CountDownLatch(2)

        override fun head(planId: String): PlanRevision? = inner.head(planId).also {
            met.countDown()
            met.await(MEET_MS, TimeUnit.MILLISECONDS)
        }
    }

    private class Plan(db: AppDatabase, grant: ShareGrant) {
        val store = RoomPlanStore(db) { listOf(grant) }
        val service = PlanService(store)
        val meeting = PlanService(MeetingStore(store))
    }

    /** Spustí obě změny naráz a vrátí jejich výsledky v pořadí zadání; výjimka ve vlákně test shodí. */
    private fun together(first: () -> SubmitResult, second: () -> SubmitResult): List<SubmitResult> {
        val start = CountDownLatch(1)
        val results = Collections.synchronizedMap(HashMap<Int, SubmitResult>())
        val failures = Collections.synchronizedList(ArrayList<Throwable>())
        val threads = listOf(first, second).mapIndexed { i, change ->
            thread(name = "change-$i") {
                start.await(WAIT_S, TimeUnit.SECONDS)
                runCatching { results[i] = change() }.onFailure { failures += it }
            }
        }
        start.countDown()
        threads.forEach { it.join(TimeUnit.SECONDS.toMillis(WAIT_S)) }
        assertTrue(failures.isEmpty(), "no change may fail with an exception: $failures")
        assertEquals(2, results.size, "both changes finish")
        return listOf(results.getValue(0), results.getValue(1))
    }

    private fun AppDatabase.planWith(vararg units: ScheduledWorkout): Plan = Plan(this, evaMayPropose).also {
        it.store.saveRevision(PlanRevision(PLAN, OWNER, 1, null, OWNER, 0, units.toList()))
    }

    private fun Plan.pending(id: String, op: PlanOp) =
        assertIs<SubmitResult.Pending>(service.submit(ChangeProposal(id, PLAN, 1, "eva", listOf(op), NOW), NOW))

    @Test
    fun `two proposals accepted at the same moment both land when they change different workouts`() = withJdbcRoomDb { db ->
        val plan = db.planWith(unit("a", "2026-12-20"), unit("b", "2026-12-21"))
        plan.pending("c1", PlanOp.Replace(unit("a", "2026-12-24")))
        plan.pending("c2", PlanOp.Replace(unit("b", "2026-12-25")))

        val results = together(
            { OwnPlanEditor.decide(db, plan.meeting, "c1", accept = true, self = OWNER, nowMs = NOW + 1) },
            { OwnPlanEditor.decide(db, plan.meeting, "c2", accept = true, self = OWNER, nowMs = NOW + 1) },
        )

        results.forEach { assertIs<SubmitResult.Accepted>(it) }
        val head = plan.store.head(PLAN)!!
        assertEquals(3L, head.revision, "each accepted proposal is its own revision")
        assertEquals(mapOf("a" to "2026-12-24", "b" to "2026-12-25"), head.workouts.associate { it.id to it.date }, "no change is lost")
        assertEquals(listOf(1L, 2L, 3L), plan.store.revisions(PLAN).map { it.revision })
        assertEquals(setOf("c1", "c2"), plan.store.revisions(PLAN).mapNotNull { it.proposalId }.toSet())
        assertEquals(ProposalStatus.ACCEPTED, plan.store.proposal("c1")?.second)
        assertEquals(ProposalStatus.ACCEPTED, plan.store.proposal("c2")?.second)
    }

    @Test
    fun `two proposals for the same workout accepted at the same moment give one change and one visible conflict`() = withJdbcRoomDb { db ->
        val plan = db.planWith(unit("a", "2026-12-20"))
        plan.pending("c1", PlanOp.Replace(unit("a", "2026-12-24")))
        plan.pending("c2", PlanOp.Replace(unit("a", "2026-12-25")))

        val results = together(
            { OwnPlanEditor.decide(db, plan.meeting, "c1", accept = true, self = OWNER, nowMs = NOW + 1) },
            { OwnPlanEditor.decide(db, plan.meeting, "c2", accept = true, self = OWNER, nowMs = NOW + 1) },
        )

        val accepted = results.filterIsInstance<SubmitResult.Accepted>().single()
        val conflict = results.filterIsInstance<SubmitResult.Conflict>().single()
        assertEquals(setOf("a"), conflict.diff.overlap)
        val head = plan.store.head(PLAN)!!
        assertEquals(2L, head.revision, "only one of the two proposals changed the plan")
        assertEquals(accepted.revision, head)
        val (won, lost) = if (head.proposalId == "c1") "c1" to "c2" else "c2" to "c1"
        assertEquals(if (won == "c1") "2026-12-24" else "2026-12-25", head.workouts.single().date)
        assertEquals(ProposalStatus.ACCEPTED, plan.store.proposal(won)?.second)
        assertEquals(ProposalStatus.CONFLICT, plan.store.proposal(lost)?.second, "the other proposal stays for the owner as a conflict")
    }

    @Test
    fun `owner's own edit made while a proposal is being accepted is not lost and does not overwrite it`() = withJdbcRoomDb { db ->
        val plan = db.planWith(unit("a", "2026-12-20"), unit("b", "2026-12-21"))
        plan.pending("c1", PlanOp.Replace(unit("a", "2026-12-24")))

        val results = together(
            { OwnPlanEditor.decide(db, plan.meeting, "c1", accept = true, self = OWNER, nowMs = NOW + 1) },
            { OwnPlanEditor.edit(db, plan.meeting, PLAN, OWNER, listOf(PlanOp.Remove("b")), NOW + 1) },
        )

        results.forEach { assertIs<SubmitResult.Accepted>(it) }
        val head = plan.store.head(PLAN)!!
        assertEquals(3L, head.revision)
        assertEquals(mapOf("a" to "2026-12-24"), head.workouts.associate { it.id to it.date }, "both the accepted move and the owner's removal hold")
    }

    private companion object {
        const val OWNER = "josef"
        const val PLAN = "p1"
        const val NOW = 1_800_000_000_000L
        const val MEET_MS = 400L
        const val WAIT_S = 20L
    }
}
