package app.pulse4.sync

import app.pulse4.domain.Sport
import app.pulse4.sharing.Category
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CircleGoalTest {
    private val now = 1_800_000_000_000L
    private val goal = CircleGoal("c1", now, CircleGoalMetric.DISTANCE, CircleGoalSport.ALL, CircleGoalPeriod.WEEK, 100_000, "2026-12-23")

    @Test
    fun `goal survives the wire and unknown fields are ignored`() {
        assertEquals(goal, CircleGoal.parse(goal.encode()))
        assertEquals(goal, CircleGoal.parse(goal.encode().dropLast(1) + ""","later":"value"}"""))
    }

    @Test
    fun `nonsense is refused`() {
        listOf(
            goal.copy(target = 0), goal.copy(target = -5), goal.copy(target = Long.MAX_VALUE), goal.copy(rev = 0), goal.copy(circleId = ""),
            goal.copy(circleId = "x".repeat(500)), goal.copy(setOn = "včera"),
        ).forEach { assertNull(CircleGoal.parse(it.encode()), it.toString()) }
        assertNull(CircleGoal.parse("{}"))
        assertNull(CircleGoal.parse("not json"))
        assertNull(CircleGoal.parse(goal.encode().replace("DISTANCE", "HEART_RATE")), "a kind of goal this version does not know")
    }

    @Test
    fun `later change wins and two changes at once end the same everywhere`() {
        assertTrue(goal.supersedes(null))
        assertTrue(goal.copy(rev = now + 1).supersedes(goal))
        assertFalse(goal.supersedes(goal.copy(rev = now + 1)))
        assertFalse(goal.supersedes(goal))
        val other = goal.copy(target = 50_000)
        assertNotEquals(goal.supersedes(other), other.supersedes(goal))
    }

    @Test
    fun `huge revision cannot lock the goal`() {
        assertFalse(goal.copy(rev = Long.MAX_VALUE).plausibleAfter(goal, now))
        assertFalse(goal.copy(rev = Long.MAX_VALUE).plausibleAfter(null, now))
        assertTrue(goal.copy(rev = now + 3_600_000).plausibleAfter(null, now), "clocks may differ a little")
        // An admin whose clock was once ahead can still change its goal after the clock was corrected.
        val ahead = goal.copy(rev = now + 30 * CircleNote.MAX_AHEAD_MS)
        assertTrue(goal.copy(rev = CircleNote.nextRev(ahead, now)).plausibleAfter(ahead, now))
        assertEquals(now, CircleNote.nextRev(null, now))
    }

    @Test
    fun `sports are counted where they belong`() {
        assertTrue(Sport.entries.all { CircleGoalSport.ALL.counts(it) })
        assertEquals(setOf(Sport.WALKING, Sport.HIKING), Sport.entries.filter { CircleGoalSport.ON_FOOT.counts(it) }.toSet())
        assertFalse(CircleGoalSport.RUNNING.counts(Sport.CYCLING))
    }

    @Test
    fun `circle members may send the goal and what the circle asks for`() =
        assertTrue(Kinds.circleScoped.containsAll(listOf(Kinds.CIRCLE_GOAL, Kinds.CIRCLE_SHARING)))

    @Test
    fun `what the circle asks for survives the wire and an unknown kind of data is skipped`() {
        val asked = CircleSharing.of("c1", now, setOf(Category.SLEEP, Category.ACTIVITY))
        assertEquals(asked, CircleSharing.parse(asked.encode()))
        assertEquals(emptySet(), CircleSharing.parse(CircleSharing.of("c1", now, emptySet()).encode())?.categories)
        assertEquals(setOf(Category.ACTIVITY), CircleSharing.parse(asked.encode().replace("SLEEP", "FROM_A_LATER_VERSION"))?.categories)
        assertNull(CircleSharing.parse(asked.copy(circleId = "x".repeat(500)).encode()))
        assertNull(CircleSharing.parse(asked.copy(names = setOf("x".repeat(500))).encode()))
    }
}
