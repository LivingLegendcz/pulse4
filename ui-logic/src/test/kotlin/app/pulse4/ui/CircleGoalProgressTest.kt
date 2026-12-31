package app.pulse4.ui

import app.pulse4.domain.Sport
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import app.pulse4.sync.CircleGoalSport
import app.pulse4.ui.CircleGoalProgress.State
import java.time.LocalDate
import java.time.ZoneId
import java.util.Locale
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class CircleGoalProgressTest {
    private val wednesday = LocalDate.of(2026, 12, 23)
    private val goal = CircleGoal("c1", 1, CircleGoalMetric.DISTANCE, CircleGoalSport.ALL, CircleGoalPeriod.WEEK, 100_000, "2026-12-21")
    private val fmt = Fmt(ZoneId.of("Europe/Prague"))
    private val miles = Fmt(ZoneId.of("Europe/Prague"), units = UnitSystem.IMPERIAL)

    private fun run(day: LocalDate, km: Double?, sport: Sport = Sport.RUNNING, hours: Double = 1.0) =
        GoalActivity(day, sport, km?.let { it * 1000 }, hours * 3600)

    @Test
    fun `week runs from Monday to Sunday and members add up`() {
        val p = CircleGoalProgress.of(
            goal, wednesday,
            listOf(
                "me" to listOf(run(LocalDate.of(2026, 12, 21), 10.0), run(LocalDate.of(2026, 12, 20), 99.0)),
                "eva" to listOf(run(LocalDate.of(2026, 12, 27), 32.5)),
                "jan" to emptyList(),
                "kim" to null,
            ),
        )
        assertEquals(LocalDate.of(2026, 12, 21) to LocalDate.of(2026, 12, 27), p.start to p.end)
        assertEquals(42_500.0, p.total)
        assertEquals(listOf(State.COUNTED, State.COUNTED, State.NOTHING_YET, State.NOT_SHARING), p.members.map { it.state })
        assertEquals(5, p.daysLeft)
        assertFalse(p.reached)
        assertNull(p.previousTotal, "the goal did not exist last week")
    }

    @Test
    fun `last period is shown once the goal was already set in it`() {
        val p = CircleGoalProgress.of(goal.copy(setOn = "2026-12-20"), wednesday, listOf("me" to listOf(run(LocalDate.of(2026, 12, 14), 7.0))))
        assertEquals(7_000.0, p.previousTotal)
        assertEquals(LocalDate.of(2026, 12, 14), CircleGoalProgress.neededFrom(CircleGoalPeriod.WEEK, wednesday))
    }

    @Test
    fun `month across the new year`() {
        val month = goal.copy(period = CircleGoalPeriod.MONTH, setOn = "2026-12-01")
        val january = LocalDate.of(2027, 1, 31)
        val p = CircleGoalProgress.of(month, january, listOf("me" to listOf(run(january, 100.0), run(LocalDate.of(2026, 12, 1), 3.0))))
        assertTrue(p.reached)
        assertEquals(1f, p.fraction)
        assertEquals(1, p.daysLeft)
        assertEquals(3_000.0, p.previousTotal)
        assertEquals(LocalDate.of(2026, 12, 1), CircleGoalProgress.neededFrom(CircleGoalPeriod.MONTH, january))
    }

    @Test
    fun `time, count and sport`() {
        val acts = listOf(run(wednesday, 5.0, hours = 0.5), run(wednesday, null, Sport.STRENGTH, 1.0), run(wednesday, 20.0, Sport.CYCLING, 2.0))
        fun total(metric: CircleGoalMetric, sport: CircleGoalSport) =
            CircleGoalProgress.of(goal.copy(metric = metric, sport = sport, target = 3600), wednesday, listOf("me" to acts)).total
        assertEquals(3.5 * 3600, total(CircleGoalMetric.TIME, CircleGoalSport.ALL))
        assertEquals(3.0, total(CircleGoalMetric.COUNT, CircleGoalSport.ALL))
        assertEquals(1.0, total(CircleGoalMetric.COUNT, CircleGoalSport.CYCLING))
        assertEquals(5_000.0, total(CircleGoalMetric.DISTANCE, CircleGoalSport.RUNNING))
    }

    @Test
    fun `steps count whole days whatever the sport, climbed metres come from activities`() {
        fun day(d: LocalDate, steps: Double?) = GoalActivity(d, Sport.OTHER, null, null, steps = steps)
        val steps = goal.copy(metric = CircleGoalMetric.STEPS, sport = CircleGoalSport.RUNNING, target = 100_000)
        val mine = listOf(day(wednesday, 12_000.0), day(wednesday.minusDays(1), 8_500.0), day(wednesday.minusDays(7), 50_000.0))
        val p = CircleGoalProgress.of(steps, wednesday, listOf("me" to mine, "eva" to listOf(day(wednesday, -5.0), day(wednesday, 1e9)), "old app" to null))
        assertEquals(20_500.0, p.total)
        assertEquals(listOf(State.COUNTED, State.NOTHING_YET, State.NOT_SHARING), p.members.map { it.state })

        val climbs = listOf(Sport.CYCLING to 700.0, Sport.RUNNING to 120.0, Sport.RUNNING to Double.NaN).map { (s, m) -> GoalActivity(wednesday, s, 1.0, 1.0, ascentM = m) }
        val ascent = goal.copy(metric = CircleGoalMetric.ASCENT, target = 1000)
        assertEquals(820.0, CircleGoalProgress.of(ascent, wednesday, listOf("me" to climbs)).total)
        assertEquals(120.0, CircleGoalProgress.of(ascent.copy(sport = CircleGoalSport.RUNNING), wednesday, listOf("me" to climbs)).total)
    }

    @Test
    fun `nonsense from another phone does not break the total`() {
        val bad = listOf(Double.NaN, Double.POSITIVE_INFINITY, -50_000.0, 1e12).map { GoalActivity(wednesday, Sport.RUNNING, it, it) }
        val p = CircleGoalProgress.of(goal, wednesday, listOf("me" to listOf(run(wednesday, 5.0)), "eva" to bad))
        assertEquals(5_000.0, p.total)
    }

    @Test
    fun `values are never rounded up to a reached goal`() {
        assertEquals("99,9", CircleGoalText.done(CircleGoalMetric.DISTANCE, 99_980.0, fmt))
        assertEquals("100 km", CircleGoalText.withUnit(CircleGoalMetric.DISTANCE, 100_000.0, fmt))
        assertEquals("5 h 20 min", CircleGoalText.done(CircleGoalMetric.TIME, 5 * 3600.0 + 20 * 60 + 59, fmt))
        assertEquals("10 h", CircleGoalText.done(CircleGoalMetric.TIME, 36_000.0, fmt))
        assertEquals("0 min", CircleGoalText.done(CircleGoalMetric.TIME, 0.0, fmt))
    }

    @Test
    fun `typed target is read in the user's units and shown back the same`() {
        assertEquals(100_000L, CircleGoalText.target(CircleGoalMetric.DISTANCE, "100", imperial = false))
        assertEquals(42_200L, CircleGoalText.target(CircleGoalMetric.DISTANCE, " 42,2 ", imperial = false))
        val hundredMiles = CircleGoalText.target(CircleGoalMetric.DISTANCE, "100", imperial = true)!!
        assertEquals("100 mi", CircleGoalText.withUnit(CircleGoalMetric.DISTANCE, hundredMiles.toDouble(), miles))
        assertEquals("100", CircleGoalText.editable(CircleGoalMetric.DISTANCE, hundredMiles, miles))
        assertEquals(5_400L, CircleGoalText.target(CircleGoalMetric.TIME, "1.5", imperial = false))
        assertEquals("1,5", CircleGoalText.editable(CircleGoalMetric.TIME, 5_400, fmt))
        for (bad in listOf("", "abc", "0", "-3", "NaN", "999999999")) {
            CircleGoalMetric.entries.forEach { assertNull(CircleGoalText.target(it, bad, imperial = false), "$it $bad") }
        }
        assertNull(CircleGoalText.target(CircleGoalMetric.COUNT, "2,5", imperial = false))
        assertEquals(100_000L, CircleGoalText.target(CircleGoalMetric.STEPS, "100 000", imperial = false))
        assertEquals(1_000L, CircleGoalText.target(CircleGoalMetric.ASCENT, CircleGoalText.editable(CircleGoalMetric.ASCENT, 1_000, miles), imperial = true))
        assertEquals("3,281 ft", CircleGoalText.withUnit(CircleGoalMetric.ASCENT, 1_000.1, Fmt(ZoneId.of("Europe/Prague"), Locale.ENGLISH, UnitSystem.IMPERIAL)))
        CircleGoalMetric.entries.forEach { assertNotNull(CircleGoalText.target(it, CircleGoalText.suggested(it), imperial = true), "$it") }
        assertEquals(7_200L, CircleGoalText.stepsPerDay(100_000, days = 7, members = 2))
    }
}
