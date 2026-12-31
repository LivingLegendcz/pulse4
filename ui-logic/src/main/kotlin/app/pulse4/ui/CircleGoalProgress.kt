package app.pulse4.ui

import app.pulse4.domain.Sport
import app.pulse4.sync.CircleGoal
import app.pulse4.sync.CircleGoalMetric
import app.pulse4.sync.CircleGoalPeriod
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

/** Jedna aktivita tak, jak ji telefon smí započítat: vlastní, kterou uživatel kruhu sdílí, nebo přijatá od člena. */
data class GoalActivity(
    val day: LocalDate,
    val sport: Sport,
    val distanceM: Double?,
    val timeS: Double?,
    val ascentM: Double? = null,
    /** Kroky celého dne; takový záznam není aktivita a do cílů z aktivit se nepočítá. */
    val steps: Double? = null,
)

/** Stav společného cíle kruhu v jednom období. Hodnoty jsou v jednotkách cíle (metry, sekundy, počet). */
data class CircleGoalProgress(
    val goal: CircleGoal,
    val start: LocalDate,
    val end: LocalDate,
    val total: Double,
    val members: List<Member>,
    /** Kolik dní období zbývá včetně dneška. */
    val daysLeft: Int,
    /** Součet za minulé období; `null`, když tehdy cíl ještě neplatil. */
    val previousTotal: Double?,
) {
    enum class State { COUNTED, NOTHING_YET, NOT_SHARING }

    data class Member(val id: String, val value: Double, val state: State)

    val reached: Boolean get() = total >= goal.target

    /** Splněná část cíle 0..1 pro ukazatel. */
    val fraction: Float get() = (total / goal.target).coerceIn(0.0, 1.0).toFloat()

    companion object {
        private const val MAX_DISTANCE_M = 2_000_000.0
        private const val MAX_TIME_S = 7.0 * 24 * 3600
        private const val MAX_ASCENT_M = 50_000.0
        private const val MAX_STEPS = 200_000.0

        /** První a poslední den období, do kterého patří [day]: týden od pondělí do neděle, nebo kalendářní měsíc. */
        fun window(period: CircleGoalPeriod, day: LocalDate): Pair<LocalDate, LocalDate> = when (period) {
            CircleGoalPeriod.WEEK -> day.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY)).let { it to it.with(DayOfWeek.SUNDAY) }
            CircleGoalPeriod.MONTH -> day.withDayOfMonth(1).let { it to it.with(TemporalAdjusters.lastDayOfMonth()) }
        }

        /** Od kterého dne jsou k výpočtu potřeba aktivity (začátek minulého období). */
        fun neededFrom(period: CircleGoalPeriod, today: LocalDate): LocalDate = window(period, window(period, today).first.minusDays(1)).first

        /**
         * [members] jsou členové v pořadí zobrazení a jejich aktivity (u kroků dny); `null` = člen je s kruhem nesdílí, takže
         * se u něj neukáže nula, jako by nic nedělal.
         */
        fun of(goal: CircleGoal, today: LocalDate, members: List<Pair<String, List<GoalActivity>?>>): CircleGoalProgress {
            val (start, end) = window(goal.period, today)
            val (before, beforeEnd) = window(goal.period, start.minusDays(1))
            val shares = members.map { (id, activities) ->
                val value = sum(goal, activities.orEmpty(), start, end)
                val state = when {
                    value > 0.0 -> State.COUNTED
                    activities == null -> State.NOT_SHARING
                    else -> State.NOTHING_YET
                }
                Member(id, value, state)
            }
            val setOn = DayWindow.parse(goal.setOn)
            return CircleGoalProgress(
                goal = goal, start = start, end = end, total = shares.sumOf { it.value }, members = shares,
                daysLeft = ChronoUnit.DAYS.between(today, end).toInt() + 1,
                previousTotal = if (setOn == null || setOn > beforeEnd) null else members.sumOf { sum(goal, it.second.orEmpty(), before, beforeEnd) },
            )
        }

        private fun sum(goal: CircleGoal, activities: List<GoalActivity>, from: LocalDate, to: LocalDate): Double =
            activities.filter { it.day in from..to && (!goal.metric.bySport || goal.sport.counts(it.sport)) }.sumOf { value(goal.metric, it) }

        /** Přijatá hodnota je cizí vstup: nesmyslná (záporná, nekonečná, přes 2000 km, týden nebo 200 000 kroků za den) se nezapočítá. */
        private fun value(metric: CircleGoalMetric, a: GoalActivity): Double = when (metric) {
            CircleGoalMetric.DISTANCE -> a.distanceM?.takeIf { it in 0.0..MAX_DISTANCE_M } ?: 0.0
            CircleGoalMetric.TIME -> a.timeS?.takeIf { it in 0.0..MAX_TIME_S } ?: 0.0
            CircleGoalMetric.COUNT -> 1.0
            CircleGoalMetric.ASCENT -> a.ascentM?.takeIf { it in 0.0..MAX_ASCENT_M } ?: 0.0
            CircleGoalMetric.STEPS -> a.steps?.takeIf { it in 0.0..MAX_STEPS } ?: 0.0
        }
    }
}
