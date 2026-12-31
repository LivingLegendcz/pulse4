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
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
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

    @Test
    fun `own proposal is described against the workouts as they were when it was sent`() {
        val ops = listOf(PlanOp.Replace(unit("a", "2026-12-22")), PlanOp.Remove("b"))
        val whenSent = plan.workouts
        // Vlastník návrh přijal: plán už má trénink na novém dni a druhý v něm není.
        val accepted = plan.copy(revision = 5, workouts = listOf(unit("a", "2026-12-22")))

        val againstNow = PlanChanges.describe(ops, accepted)
        assertEquals("2026-12-22", (againstNow[0] as PlanChanges.Moved).before?.date, "proti dnešnímu plánu by přesun vypadal jako z 22. na 22.")
        assertNull((againstNow[1] as PlanChanges.Removed).before)

        val asSent = PlanChanges.describe(ops, whenSent)
        assertEquals("2026-12-20", (asSent[0] as PlanChanges.Moved).before?.date)
        assertEquals("2026-12-21", (asSent[1] as PlanChanges.Removed).before?.date)
    }

    @Test
    fun `workout content is spelled out so a change of steps cannot hide behind the same name and day`() {
        val fmt = Fmt(ZoneId.of("Europe/Prague"), clock = Clock.fixed(Instant.parse("2026-12-20T10:00:00Z"), ZoneOffset.UTC))
        val easy = unit("a", "2026-12-20")
        val hard = easy.copy(
            workout = easy.workout.copy(
                nodes = listOf(
                    WorkoutNode.Step(StepType.WARMUP, DurationSpec.Time(600)),
                    WorkoutNode.Repeat(8, listOf(WorkoutNode.Step(StepType.WORK, DurationSpec.Distance(1000)), WorkoutNode.Step(StepType.RECOVERY, DurationSpec.Time(60)))),
                ),
            ),
        )
        val change = PlanChanges.describe(listOf(PlanOp.Replace(hard)), plan).single() as PlanChanges.Edited

        val before = PlanChanges.summary(assertNotNull(change.before), fmt)
        val after = PlanChanges.summary(change.after, fmt)
        assertTrue(before.startsWith("Klus · 20. 12. · "))
        assertTrue(after.startsWith("Klus · 20. 12. · "))
        assertTrue(before != after, "stejný název a den, jiné kroky: řádky se musí lišit")
        assertTrue("8×" in after && "1000 m" in after, after)
        assertEquals(PlanChanges.steps(hard.workout), after.removePrefix("Klus · 20. 12. · "))
    }
}

/** Kdo je autorem návrhu, jak to smí schvalovací karta říct (šestý audit, nález 37). */
class PlanPeopleTest {
    private val eva = "a3f1c2d4e5f60718293a4b5c6d7e8f90"
    private val names = mapOf(eva to "Eva")

    @Test
    fun `a contact is shown by the name we keep for it`() {
        assertEquals(PlanPeople.Contact(eva, "Eva"), PlanPeople.label(eva, names))
    }

    @Test
    fun `an identity that only starts like a contact's is unknown and keeps its whole id`() {
        // Stejných prvních deset znaků jako Eva: zkrácený otisk by je nerozlišil.
        val lookalike = eva.take(10) + "ffffffffffffffffffffff"
        val label = PlanPeople.label(lookalike, names)
        assertEquals(PlanPeople.Unknown(lookalike), label)
        assertEquals(lookalike, label.id)
    }

    @Test
    fun `a contact without a usable name is shown by its whole id`() {
        assertEquals(PlanPeople.Unknown(eva), PlanPeople.label(eva, mapOf(eva to "  ")))
    }

    @Test
    fun `a circle member known only through the admin is never taken for a contact of the same name`() {
        // Review H2-V01: the member's key and name came from the circle's admin; the member may have picked the name.
        val member = "b".repeat(32)
        val passedOn = mapOf(member to "Eva", eva to "Somebody else")
        val label = PlanPeople.label(member, names, passedOn)
        assertEquals(PlanPeople.CircleMember(member, "Eva"), label, "the same name as the contact Eva, but said to come from the admin")
        assertEquals(PlanPeople.Contact(eva, "Eva"), PlanPeople.label(eva, names, passedOn), "the own contact's name wins for the own contact")
        assertEquals(PlanPeople.Unknown(member), PlanPeople.label(member, names, mapOf(member to " ")))
        assertEquals(PlanPeople.Unknown(member), PlanPeople.label(member, names), "without the admin's word it is nobody we know")
    }
}
