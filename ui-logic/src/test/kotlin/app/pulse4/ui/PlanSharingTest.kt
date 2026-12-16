package app.pulse4.ui

import app.pulse4.domain.Sport
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.training.DurationSpec
import app.pulse4.training.PlanOp
import app.pulse4.training.PlanRevision
import app.pulse4.training.ScheduledWorkout
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutNode
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Sdílení vlastního tréninkového plánu a co s cizím plánem smí spolupracovník (H2-04). */
class PlanSharingTest {
    private val today = LocalDate.of(2026, 12, 16)
    private val circle = Group("g1", "Oddíl", "josef", "josef", setOf("josef", "eva", "tom", "ada"), version = 3, invited = setOf("ada"))

    @Test
    fun `plan share goes to chosen contacts without the owner and shares no health data`() {
        val grant = assertNotNull(PlanShareEditor.direct("s1", "josef", "p1", setOf("eva", "josef"), PlanRight.PROPOSE, today, 5))
        assertEquals(setOf("eva"), grant.recipients)
        assertEquals(emptySet(), grant.fields)
        assertEquals(PlanRight.PROPOSE, grant.planRight("p1"))
        assertNull(grant.groupId)
        assertNull(PlanShareEditor.direct("s2", "josef", "p1", setOf("josef"), PlanRight.VIEW, today, 5), "sdílet jen sám se sebou nejde")
    }

    @Test
    fun `circle share reaches confirmed members only and nothing when the owner left`() {
        val grant = assertNotNull(PlanShareEditor.circle("s1", "josef", "p1", circle, PlanRight.VIEW, today, 5))
        assertEquals(setOf("eva", "tom"), grant.recipients, "pozvaný člen bez potvrzení nic nedostane")
        assertEquals("g1", grant.groupId)
        assertNull(PlanShareEditor.circle("s2", "josef", "p1", circle.copy(members = setOf("eva", "tom")), PlanRight.VIEW, today, 5))
        assertNull(PlanShareEditor.circle("s3", "josef", "p1", circle.copy(dissolved = true), PlanRight.VIEW, today, 5))
    }

    @Test
    fun `audience takes the highest right per person across all shares of the plan`() {
        val direct = PlanShareEditor.direct("s1", "josef", "p1", setOf("eva"), PlanRight.EDIT, today, 5)!!
        val viaCircle = PlanShareEditor.circle("s2", "josef", "p1", circle, PlanRight.VIEW, today, 6)!!
        val audience = PlanShareEditor.audience("p1", listOf(direct, viaCircle), mapOf("g1" to circle))
        assertEquals(mapOf("eva" to PlanRight.EDIT, "tom" to PlanRight.VIEW), audience)
        val lowered = PlanShareEditor.withRight(direct, "p1", PlanRight.COPY)
        assertEquals(PlanRight.COPY, lowered.planRight("p1"))
        assertEquals(direct.id, lowered.id, "změna práva upraví stejné sdílení")
    }

    @Test
    fun `shares of a plan list only own active plan shares`() {
        val share = PlanShareEditor.direct("s1", "josef", "p1", setOf("eva"), PlanRight.VIEW, today, 5)!!
        val other = PlanShareEditor.direct("s2", "josef", "p2", setOf("eva"), PlanRight.VIEW, today, 6)!!
        val revoked = share.copy(id = "s3", revokedAtMs = 9)
        val data = dataGrant("d1")
        assertEquals(listOf("s1"), PlanShareEditor.sharesOf("p1", listOf(other, revoked, data, share), "josef").map { it.id })
    }

    @Test
    fun `data sharing editors never see or merge plan shares`() {
        val planShare = PlanShareEditor.direct("s1", "josef", "p1", setOf("eva"), PlanRight.VIEW, today, 5)!!
        val data = dataGrant("d1")
        assertEquals(listOf("d1"), GrantEditor.directGrants(listOf(planShare, data), "josef").map { it.id })
    }

    @Test
    fun `rights decide what a collaborator may do with someone else's plan`() {
        assertFalse(PlanRightActions.canCopy(PlanRight.VIEW))
        assertTrue(PlanRightActions.canCopy(PlanRight.COPY))
        assertFalse(PlanRightActions.canPropose(PlanRight.COPY))
        assertTrue(PlanRightActions.canPropose(PlanRight.PROPOSE))
        assertTrue(PlanRightActions.canPropose(PlanRight.EDIT))
        assertFalse(PlanRightActions.appliesDirectly(PlanRight.PROPOSE))
        assertTrue(PlanRightActions.appliesDirectly(PlanRight.EDIT))
        assertFalse(PlanRightActions.canCopy(null))
    }

    @Test
    fun `agenda lists upcoming workouts from the nearest and past ones from the newest`() {
        val plan = PlanRevision(
            "p1", "josef", 3, 2, "josef", 0,
            listOf(unit("old", "2026-12-01"), unit("next", "2026-12-17"), unit("today", "2026-12-16"), unit("older", "2026-11-20"), unit("bad", "?")),
        )
        val split = PlanAgenda.split(plan, today)
        assertEquals(listOf("today", "next", "bad"), split.upcoming.map { it.id })
        assertEquals(listOf("old", "older"), split.past.map { it.id })
        assertEquals(PlanAgenda.Split(emptyList(), emptyList()), PlanAgenda.split(null, today))
    }

    private fun dataGrant(id: String) = ShareGrant(
        id = id, ownerId = "josef", recipients = setOf("eva"), fields = setOf(Field.SLEEP_DURATION),
        scope = TimeScope.continuousFrom(today), createdAtMs = 1,
    )

    private fun unit(id: String, date: String) = ScheduledWorkout(
        id, Workout(id, "Klus", Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "josef"), "josef", date,
    )
}

/** Popis změn v návrhu pro obrazovku vlastníka i autora (H2-04). */
class PlanChangesTest {
    private fun unit(id: String, date: String, name: String = "Klus") = ScheduledWorkout(
        id, Workout(id, name, Sport.RUNNING, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Time(600))), "josef"), "josef", date,
    )

    private val plan = PlanRevision("p1", "josef", 4, 3, "josef", 0, listOf(unit("a", "2026-12-20"), unit("b", "2026-12-21")))

    @Test
    fun `changes are described against the plan as it is now`() {
        val changes = PlanChanges.describe(
            listOf(
                PlanOp.Replace(unit("a", "2026-12-22")),
                PlanOp.Replace(unit("b", "2026-12-21", name = "Tempo")),
                PlanOp.Remove("b"),
                PlanOp.Add(unit("c", "2026-12-24")),
                PlanOp.Remove("gone"),
            ),
            plan,
        )
        val moved = changes[0] as PlanChanges.Moved
        assertEquals("2026-12-20", moved.before?.date)
        assertEquals("2026-12-22", moved.after.date)
        assertTrue(changes[1] is PlanChanges.Edited)
        assertEquals("2026-12-21", (changes[2] as PlanChanges.Removed).before?.date)
        assertEquals("c", (changes[3] as PlanChanges.Added).workoutId)
        assertNull((changes[4] as PlanChanges.Removed).before, "trénink, který už v plánu není")
    }

    @Test
    fun `rescheduling to the same day is no change`() {
        val a = plan.workouts.first()
        assertNull(PlanChanges.reschedule(a, LocalDate.parse("2026-12-20")))
        assertEquals(PlanOp.Replace(a.copy(date = "2026-12-23")), PlanChanges.reschedule(a, LocalDate.parse("2026-12-23")))
    }
}
