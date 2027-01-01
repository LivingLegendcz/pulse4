package app.pulse4.analytics

import app.pulse4.domain.Sport
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class RunPlanTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val monday = LocalDate.of(2027, 1, 4)

    private fun run(day: LocalDate, km: Double): RatedSession {
        val start = day.atTime(17, 0).atZone(zone).toInstant().toEpochMilli()
        return RatedSession("$day", Sport.RUNNING, start, start + (km * 360_000).toLong(), km * 6, km * 1000, Strain.LIGHT, measured = true)
    }

    /** Čtyři týdny po [perWeek] bězích, nedělní je nejdelší. */
    private fun habit(perWeek: Int, km: Double, longKm: Double = km): List<RatedSession> = (1L..4L).flatMap { w ->
        val start = monday.minusWeeks(w)
        (0 until perWeek - 1).map { run(start.plusDays(it * 2L), km) } + run(start.plusDays(6), longKm)
    }

    private fun goal(distance: Int, weeks: Long, runs: Int = 3, from: LocalDate = monday) = RunGoal(distance, monday.plusWeeks(weeks).plusDays(6), runs, from)
    private fun plan(g: RunGoal, sessions: List<RatedSession>, today: LocalDate = monday, adult: Boolean = true) = assertNotNull(RunPlan.of(g, sessions, today, zone, adult))
    private fun longs(p: RunPlan.Result) = p.weeks.mapNotNull { w -> w.runs.firstOrNull { it.kind == RunKind.LONG }?.meters }

    @Test
    fun `the long run never grows by more than a tenth over the longest of the last four weeks`() {
        for (distance in RunPlan.DISTANCES) for (km in listOf(3.0, 5.0, 9.0, 16.0)) for (runs in RunGoal.RUNS) {
            val history = habit(3, km)
            val all = List(4) { (km * 1000).toInt() } + longs(plan(goal(distance, 30, runs), history))
            for (i in 4 until all.size) assertTrue(all[i] <= 1.1 * all.subList(i - 4, i).max() + 0.01, "$distance $km: $all")
        }
    }

    @Test
    fun `every fourth week is lighter and the weeks before a longer race taper`() {
        val half = plan(goal(21_098, 11), habit(3, 6.0, 9.0))
        assertEquals(WeekPhase.RACE, half.weeks.last().phase)
        assertEquals(listOf(WeekPhase.BUILD, WeekPhase.TAPER), half.weeks.takeLast(3).dropLast(1).map { it.phase })
        assertEquals(listOf(2, 6), half.weeks.indices.filter { half.weeks[it].phase == WeekPhase.LIGHT })
        assertEquals(2, plan(goal(42_195, 20), habit(4, 10.0, 16.0)).weeks.count { it.phase == WeekPhase.TAPER })
        assertEquals(0, plan(goal(10_000, 8), habit(3, 6.0)).weeks.count { it.phase == WeekPhase.TAPER })
        fun meters(w: PlanWeek) = w.runs.sumOf { it.meters ?: 7_000 }
        assertTrue(meters(half.weeks[10]) in meters(half.weeks[9]) * 4 / 10..meters(half.weeks[9]) * 6 / 10)
    }

    @Test
    fun `too little time is said together with the first realistic date`() {
        val late = plan(goal(21_098, 4), habit(3, 5.0))
        assertFalse(late.enoughTime)
        val earliest = assertNotNull(late.earliest)
        assertTrue(plan(goal(21_098, 4).copy(date = earliest), habit(3, 5.0)).enoughTime)
        assertFalse(plan(goal(21_098, 4).copy(date = earliest.minusWeeks(1)), habit(3, 5.0)).enoughTime)
        val fine = plan(goal(10_000, 10), habit(3, 6.0, 8.0))
        assertTrue(fine.enoughTime)
        assertNull(fine.earliest)
        assertEquals(12_000, fine.longestM)
    }

    @Test
    fun `fast runs need an adult who already runs regularly`() {
        fun fast(p: RunPlan.Result) = p.weeks.flatMap { it.runs }.filter { it.kind == RunKind.FAST }
        val regular = habit(3, 6.0, 8.0)
        assertEquals(RunKind.FAST, plan(goal(10_000, 8), regular).weeks.first().runs.first().kind)
        assertEquals(setOf(RunStyle.TEMPO, RunStyle.INTERVALS), fast(plan(goal(10_000, 8), regular)).map { it.style }.toSet())
        assertEquals(setOf<RunStyle?>(RunStyle.TEMPO), fast(plan(goal(21_098, 12), regular)).map { it.style }.toSet())
        assertTrue(fast(plan(goal(10_000, 8), regular, adult = false)).isEmpty())
        assertTrue(fast(plan(goal(10_000, 8, runs = 2), regular)).isEmpty())
        assertEquals(RunKind.EASY, plan(goal(10_000, 8), habit(1, 8.0)).weeks.first().runs.first().kind)
    }

    @Test
    fun `after a break the plan steps back and someone who does not run starts short`() {
        val before = habit(3, 8.0, 10.0)
        val rested = before.filter { it.startMs < run(monday.minusDays(11), 1.0).startMs }
        assertEquals(11_000, longs(plan(goal(21_098, 14), before)).first())
        assertEquals(7_000, longs(plan(goal(21_098, 14), rested)).first())
        val beginner = plan(goal(5_000, 12), emptyList())
        assertEquals(3_000, longs(beginner).first())
        assertTrue(beginner.enoughTime)
    }

    @Test
    fun `the week does not change while it is being run and runs are ticked off`() {
        val history = habit(3, 6.0, 8.0)
        val g = goal(10_000, 8)
        val start = plan(g, history)
        val wednesday = monday.plusDays(2)
        val later = plan(g, history + run(wednesday, 7.0), today = wednesday)
        assertEquals(start.weeks, later.weeks)
        val (tuesday, thursday) = start.weeks.first().runs
        // Středeční běh nahradí vynechaný úterní, čtvrteční teprve přijde.
        assertEquals(setOf(tuesday), later.done.keys)
        assertEquals(thursday, later.due(thursday.date))
        val sameDay = plan(g, history + run(thursday.date, 5.0), today = thursday.date)
        assertEquals(setOf(thursday), sameDay.done.keys)
        assertNull(sameDay.due(thursday.date))
    }

    @Test
    fun `the race week keeps the day before free and the plan ends with the race`() {
        val friday = RunGoal(10_000, monday.plusWeeks(6).plusDays(4), 4, monday)
        val last = plan(friday, habit(3, 6.0)).weeks.last().runs
        assertEquals(listOf(DayOfWeek.TUESDAY, DayOfWeek.FRIDAY), last.map { it.date.dayOfWeek })
        assertEquals(PlannedRun(friday.date, RunKind.RACE, 10_000), last.last())
        // Cíl v úterý: lehčí je už celý týden před ním.
        assertEquals(WeekPhase.TAPER, plan(friday.copy(date = monday.plusWeeks(6).plusDays(1)), habit(3, 6.0)).weeks.let { it[it.size - 2].phase })
        assertNull(RunPlan.of(friday, emptyList(), friday.date.plusDays(1), zone, true))
    }

    @Test
    fun `days before the goal was set are not in the plan and the saved goal reads back`() {
        val g = goal(10_000, 8, from = monday.plusDays(3))
        assertEquals(listOf(DayOfWeek.THURSDAY, DayOfWeek.SUNDAY), plan(g, habit(3, 6.0), today = monday.plusDays(3)).weeks.first().runs.map { it.date.dayOfWeek })
        assertEquals(g, RunGoal.parse(g.toString()))
        listOf(null, "", "x", "10000/nic/3/2027-01-01").forEach { assertNull(RunGoal.parse(it)) }
    }
}
