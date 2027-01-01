package app.pulse4.analytics

import app.pulse4.domain.Sport
import app.pulse4.domain.runCatchingCancellable
import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters

private const val WEEK = 7L
private const val HISTORY_WEEKS = 4
private const val K5 = 5_000
private const val K10 = 10_000
private const val HALF = 21_098
private const val MARATHON = 42_195

/** Svižný běh i s rozklusáním; jen pro součet týdne. */
private const val FAST_M = 7_000.0

/** Cíl, na který se člověk připravuje. [from] je den zadání: dřívější dny plán nemá, a nejdou tedy ani vynechat. */
data class RunGoal(val distanceM: Int, val date: LocalDate, val runsPerWeek: Int, val from: LocalDate) {
    override fun toString(): String = "$distanceM/$date/$runsPerWeek/$from"

    companion object {
        val RUNS = 2..4

        fun parse(saved: String?): RunGoal? = saved?.split('/')?.takeIf { it.size == FIELDS }?.let { (distance, date, runs, from) ->
            runCatchingCancellable { RunGoal(distance.toInt(), LocalDate.parse(date), runs.toInt().coerceIn(RUNS), LocalDate.parse(from)) }.getOrNull()
        }?.takeIf { it.distanceM > 0 }

        private const val FIELDS = 4
    }
}

enum class RunKind { EASY, LONG, FAST, RACE }

/** Jeden běh v plánu. [meters] chybí u svižného běhu: jeho délku určuje hotový trénink podle [style]. */
data class PlannedRun(val date: LocalDate, val kind: RunKind, val meters: Int? = null, val style: RunStyle? = null)

enum class WeekPhase { BUILD, LIGHT, TAPER, RACE }

data class PlanWeek(val monday: LocalDate, val phase: WeekPhase, val runs: List<PlannedRun>)

/**
 * Plán běhů k cíli. Nikam se neukládá: každý týden se znovu spočítá z toho, co člověk do pondělí opravdu naběhal,
 * takže se vynechaný týden, nemoc i pauza promítnou samy a nic se nedohání. Přes týden se nemění. Co z něj platí dnes,
 * rozhodne až [DailyTraining] podle noci a únavy.
 *
 * Odkud jsou pravidla:
 * - **Dlouhý běh** roste nejvýš o desetinu nad nejdelší běh za poslední čtyři týdny. U 5 205 běžců rostlo riziko
 *   zranění po běhu o víc než 10 % delším než nejdelší za 30 dní (Frandsen et al. 2025, Br J Sports Med).
 * - **Ubrání před cílem.** Nejlíp vyšly dva týdny s objemem o 41–60 % nižším (Bosquet et al. 2007, Med Sci Sports
 *   Exerc 39:1358, závodní sportovci). Platí od půlmaratonu, na kratší tratě stačí lehčí poslední týden.
 * - **Maraton** má nejdelší běh 30 km a vrchol tři týdny před cílem; 92 plánů pro rekreační běžce mělo v průměru
 *   30–35 km a vrchol necelé čtyři týdny předem (Knopp et al. 2024, Sports Med Open). Je to zvyklost, ne důkaz.
 * - Nejdelší běhy pro kratší tratě, každý čtvrtý týden lehčí, růst týdne a návrat po pauze jsou naše pravidla.
 */
object RunPlan {
    const val MIN_WEEKS = 2
    const val MAX_WEEKS = 52
    private const val BREAK_DAYS = 10L

    /** Tratě na výběr; od půlmaratonu výš jen dospělým. */
    val DISTANCES = listOf(K5, K10, HALF, MARATHON)
    fun distances(adult: Boolean): List<Int> = DISTANCES.filter { adult || it <= K10 }

    data class Result(
        val goal: RunGoal,
        /** Od tohoto týdne po týden s cílem. */
        val weeks: List<PlanWeek>,
        /** Nejdelší běh, který do cíle stihne, v metrech. */
        val longestM: Int,
        /** `false`: na bezpečnou přípravu je málo času. */
        val enoughTime: Boolean,
        /** Kdy nejdřív by čas stačil; `null`, když stačí, nebo když nestačí ani rok. */
        val earliest: LocalDate? = null,
        /** Co z tohoto týdne je odběháno: běh z plánu a skutečná aktivita. */
        val done: Map<PlannedRun, RatedSession> = emptyMap(),
    ) {
        fun on(day: LocalDate): PlannedRun? = weeks.firstNotNullOfOrNull { w -> w.runs.firstOrNull { it.date == day } }

        /** Běh, který na dnešek ještě zbývá. */
        fun due(today: LocalDate): PlannedRun? = on(today)?.takeIf { it !in done }
    }

    /** `null`, když je cíl už za námi. */
    fun of(goal: RunGoal, sessions: List<RatedSession>, today: LocalDate, zone: ZoneId, adult: Boolean): Result? {
        if (today.isAfter(goal.date)) return null
        val runs = DailyTraining.distinct(sessions.filter { it.sport == Sport.RUNNING && (it.distanceM ?: 0.0) > 0.0 })
            .map { java.time.Instant.ofEpochMilli(it.startMs).atZone(zone).toLocalDate() to it }.sortedBy { it.second.startMs }
        val monday = today.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val history = history(runs, monday)
        val paused = runs.none { (day, _) -> day < monday && day >= monday.minusDays(BREAK_DAYS) }
        fun plan(g: RunGoal) = simulate(g, history, paused, monday, adult)
        val weeks = plan(goal)
        val reached = longest(weeks, history)
        val enough = reached >= Aim.of(goal.distanceM).enoughM
        return Result(
            goal, weeks, reached.toInt(), enough,
            earliest = if (enough) null else (1L..MAX_WEEKS).map { goal.copy(date = goal.date.plusWeeks(it)) }
                .firstOrNull { longest(plan(it), history) >= Aim.of(goal.distanceM).enoughM }?.date,
            done = match(weeks.first().runs, runs.filter { (day, _) -> day in monday..today }),
        )
    }

    private fun longest(weeks: List<PlanWeek>, history: List<Load>): Double =
        maxOf(history.maxOf { it.longest }, weeks.flatMap { it.runs }.filter { it.kind == RunKind.LONG }.maxOfOrNull { it.meters ?: 0 }?.toDouble() ?: 0.0)

    private fun history(runs: List<Pair<LocalDate, RatedSession>>, monday: LocalDate): List<Load> = (HISTORY_WEEKS downTo 1).map { back ->
        val start = monday.minusWeeks(back.toLong())
        val own = runs.filter { (day, _) -> day >= start && day < start.plusWeeks(1) }.map { checkNotNull(it.second.distanceM) }
        Load(own.sum(), own.maxOrNull() ?: 0.0, own.size)
    }

    private fun simulate(goal: RunGoal, history: List<Load>, paused: Boolean, monday: LocalDate, adult: Boolean): List<PlanWeek> {
        val loads = history.toMutableList()
        val weeks = WeekPlanner(goal, adult)
        val last = goal.date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        return generateSequence(monday) { it.plusWeeks(1) }.takeWhile { !it.isAfter(last) }.mapIndexed { i, start ->
            val recent = loads.takeLast(HISTORY_WEEKS)
            val runs = weeks.week(start, recent, paused && i == 0)
            // Zkrácený první týden doplní, co už je v něm za člověkem; odhad dalších týdnů tím neklesne.
            val planned = Load(runs.sumOf { it.meters?.toDouble() ?: FAST_M }, runs.filter { it.kind == RunKind.LONG }.maxOfOrNull { it.meters ?: 0 }?.toDouble() ?: 0.0, runs.size)
            loads += if (i == 0 && goal.from > start) Load(maxOf(planned.meters, recent.sumOf { it.meters } / HISTORY_WEEKS), planned.longest, planned.runs) else planned
            PlanWeek(start, weeks.phase(start), runs)
        }.toList()
    }

    /** Běh ve stejný den má přednost; běh v jiný den nahradí nejstarší vynechaný, aby plán nenutil běhat podle kalendáře. */
    private fun match(planned: List<PlannedRun>, actual: List<Pair<LocalDate, RatedSession>>): Map<PlannedRun, RatedSession> {
        val out = LinkedHashMap<PlannedRun, RatedSession>()
        val extra = actual.filter { (day, s) ->
            val own = planned.firstOrNull { it.date == day && it !in out }
            if (own != null) out[own] = s
            own == null
        }
        extra.forEach { (day, s) -> planned.firstOrNull { it !in out && it.date < day && it.kind != RunKind.RACE }?.let { out[it] = s } }
        return out
    }
}

/** Nejdelší běh, ke kterému plán míří, kolik stačí mít za sebou a kolik týdnů před týdnem s cílem ubírat. */
private class Aim(val peakM: Double, val enoughM: Double, val taperWeeks: Int) {
    companion object {
        fun of(distanceM: Int): Aim = when {
            distanceM <= K5 -> Aim(peakM = 8_000.0, enoughM = 4_000.0, taperWeeks = 0)
            distanceM <= K10 -> Aim(peakM = 12_000.0, enoughM = 8_000.0, taperWeeks = 0)
            distanceM <= HALF -> Aim(peakM = 18_000.0, enoughM = 15_000.0, taperWeeks = 1)
            else -> Aim(peakM = 30_000.0, enoughM = 26_000.0, taperWeeks = 2)
        }
    }
}

/** Co je v jednom týdnu naběháno nebo naplánováno. */
private class Load(val meters: Double, val longest: Double, val runs: Int)

/** Běhy v jednom týdnu podle toho, co bylo ve čtyřech předchozích. */
private class WeekPlanner(private val goal: RunGoal, private val adult: Boolean) {
    private val aim = Aim.of(goal.distanceM)

    /** Když je cíl začátkem týdne, má být lehčí už celý týden před ním. */
    fun phase(monday: LocalDate): WeekPhase {
        val raceMonday = goal.date.with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
        val left = ChronoUnit.DAYS.between(monday, raceMonday) / WEEK
        val taper = aim.taperWeeks + if (goal.date.dayOfWeek <= DayOfWeek.WEDNESDAY) 1 else 0
        return when {
            left == 0L -> WeekPhase.RACE
            left <= taper -> WeekPhase.TAPER
            // Lehčí týdny se počítají od cíle: poslední těžký týden tak nikdy nevyjde na lehčí. První týden plánu lehčí není.
            (left - taper) % LIGHT_EVERY == 0L && monday > goal.from -> WeekPhase.LIGHT
            else -> WeekPhase.BUILD
        }
    }

    fun week(monday: LocalDate, recent: List<Load>, paused: Boolean): List<PlannedRun> {
        val phase = phase(monday)
        val days = DAYS.getValue(goal.runsPerWeek).map { monday.plusDays(it.value - 1L) }
        val best = recent.maxOf { it.longest }
        if (phase == WeekPhase.RACE) return raceWeek(days, best)
        val long = long(best, phase, paused, aim.peakM)
        val used = adult && goal.runsPerWeek >= FAST_MIN_RUNS && recent.sumOf { it.runs } >= FAST_RUNS_BEFORE
        val fast = phase == WeekPhase.BUILD && !paused && used && long * GROWTH >= FAST_M
        val others = days.size - 1 - if (fast) 1 else 0
        val budget = recent.sumOf { it.meters } / HISTORY_WEEKS * VOLUME.getValue(phase) - long - if (fast) FAST_M else 0.0
        val floor = minOf(START_M, long)
        val easy = halves(if (others == 0) 0.0 else (budget / others).coerceIn(floor, maxOf(floor, minOf(long * EASY_SHARE, MAX_EASY_M))))
        return days.mapIndexed { i, day ->
            when {
                i == days.lastIndex -> PlannedRun(day, RunKind.LONG, rounded(long))
                i == 0 && fast -> PlannedRun(day, RunKind.FAST, style = style(monday))
                else -> PlannedRun(day, RunKind.EASY, easy)
            }
        }.filter { it.date >= goal.from }
    }

    /** Den před cílem volno; poslední běhy jen krátce. */
    private fun raceWeek(days: List<LocalDate>, best: Double): List<PlannedRun> {
        val easy = halves(minOf(LAST_EASY_M, maxOf(START_M, best / 2)))
        return days.filter { it < goal.date.minusDays(1) && it >= goal.from }.map { PlannedRun(it, RunKind.EASY, easy) } + PlannedRun(goal.date, RunKind.RACE, goal.distanceM)
    }

    private fun long(best: Double, phase: WeekPhase, paused: Boolean, peak: Double): Double = when {
        paused -> minOf(peak, maxOf(START_M, best * AFTER_BREAK))
        phase == WeekPhase.BUILD -> minOf(peak, maxOf(START_M, best * GROWTH))
        else -> maxOf(START_M, minOf(peak, best) * LONG_SHARE.getValue(phase))
    }

    /** Na kratší tratě se střídají intervaly a tempo, na delší je závodnímu úsilí bližší běh v tempu. */
    private fun style(monday: LocalDate): RunStyle {
        val weeks = ChronoUnit.DAYS.between(monday, goal.date) / WEEK
        return if (goal.distanceM <= K10 && weeks % 2 == 0L) RunStyle.INTERVALS else RunStyle.TEMPO
    }

    /** Dolů, aby zaokrouhlení nepřekročilo povolený růst: po 100 m do pěti kilometrů, dál po půl kilometru. */
    private fun rounded(m: Double): Int = (if (m < K5) STEP_SHORT else STEP).let { (m + ROUNDING_SLACK).toInt() / it * it }

    private fun halves(m: Double): Int = (m + ROUNDING_SLACK).toInt() / STEP * STEP

    private companion object {
        const val GROWTH = 1.1
        const val AFTER_BREAK = 0.7
        const val LIGHT_EVERY = 4
        const val START_M = 3_000.0
        const val EASY_SHARE = 0.6
        const val MAX_EASY_M = 10_000.0

        const val FAST_RUNS_BEFORE = 8
        const val FAST_MIN_RUNS = 3
        const val LAST_EASY_M = 5_000.0

        const val STEP_SHORT = 100
        const val STEP = 500
        const val ROUNDING_SLACK = 0.001

        /** Svižný běh je první v týdnu, dva dny po dlouhém; dlouhý je v neděli. */
        val DAYS = mapOf(
            2 to listOf(DayOfWeek.WEDNESDAY, DayOfWeek.SUNDAY),
            3 to listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SUNDAY),
            4 to listOf(DayOfWeek.TUESDAY, DayOfWeek.THURSDAY, DayOfWeek.SATURDAY, DayOfWeek.SUNDAY),
        )

        /** Týden proti průměru posledních čtyř. */
        val VOLUME = mapOf(WeekPhase.BUILD to 1.3, WeekPhase.LIGHT to 0.8, WeekPhase.TAPER to 0.6)
        val LONG_SHARE = mapOf(WeekPhase.LIGHT to 0.7, WeekPhase.TAPER to 0.6)
    }
}
