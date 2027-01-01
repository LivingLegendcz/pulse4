package app.pulse4.analytics

import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.domain.Sport
import kotlin.math.roundToInt

private const val WEEK_DAYS = 7
private const val MONTH_DAYS = 28

/** Strop návrhu a důvod, proč platí. */
internal class Cap(val level: TrainingLevel, val reason: Reason)

/** Všechny stropy pro dnešek; pravidla a jejich zdroje popisuje [DailyTraining]. [sessions] jsou od nejstarší. */
internal class TrainingCaps(private val input: DailyTraining.Input, private val sessions: List<RatedSession>) {
    private val now = input.nowMs
    private val recovery: Cap? = recovery()
    private val monthly = sessions.count { it.isTraining && it.startMs >= now - MONTH_DAYS * DAY_MS }

    private val busy: Reason.BusyWeek? = busyWeek()

    /** Návrat po označené nemoci. */
    val returning: Illness.Return? = input.illness?.returning(input.day(now))

    val caps: List<Cap> = (listOfNotNull(afterIllness(), recovery) + night() + streak() + listOfNotNull(pause(), enoughHard(), busy?.let { Cap(TrainingLevel.REGULAR, it) }))
        // Kdo se na cíl chystal týdny, tomu start nesebere jedna horší noc.
        .filter { input.plan?.run?.kind != RunKind.RACE || it.reason is Reason.AfterIllness || it.reason == Reason.FarBelowUsual } + listOfNotNull(byPlan())

    val trainsRegularly: Boolean = monthly >= WEEKLY_SESSIONS

    /** Odkdy čas od aktivity dovolí běžný trénink; `null`, když už ho dovoluje, nebo když návrh drží i něco jiného. */
    val regularFromMs: Long? = sessions.maxOf(::regularFrom)
        .takeIf { it > now && caps.all { c -> c === recovery || c.level >= TrainingLevel.REGULAR } }

    /** Aktivity, po kterých je dnes na místě jen lehký pohyb. */
    val holding: List<RatedSession> = sessions.filter { allowedAfter(it) == TrainingLevel.LIGHT }

    fun regularFrom(s: RatedSession): Long = s.endMs + HOUR_MS * when (s.strain) {
        Strain.LIGHT -> 0
        Strain.MODERATE -> DailyTraining.MODERATE_RECOVERY_H
        Strain.HARD -> DailyTraining.HARD_RECOVERY_H
    }

    private fun allowedAfter(s: RatedSession): TrainingLevel = when {
        s.strain == Strain.LIGHT || now - s.endMs >= DailyTraining.HARD_RECOVERY_H * HOUR_MS -> TrainingLevel.HARD
        regularFrom(s) <= now -> TrainingLevel.REGULAR
        else -> TrainingLevel.LIGHT
    }

    private fun recovery(): Cap? = sessions.filter { allowedAfter(it) < TrainingLevel.HARD }
        .minWithOrNull(compareBy<RatedSession> { allowedAfter(it) }.thenByDescending { regularFrom(it) })
        ?.let { Cap(allowedAfter(it), Reason.Recovering(it, ((now - it.endMs) / HOUR_MS).coerceAtLeast(0))) }

    private fun night(): List<Cap> {
        val yesterday = input.day(now).minusDays(1)
        val loaded = recovery?.takeIf { it.level == TrainingLevel.LIGHT || (it.reason as? Reason.Recovering)?.session?.let { s -> input.day(s.startMs) } == yesterday }?.reason
        val slept = input.recovery.filter { it.worse && it.kind in SLEEP }.minByOrNull { it.kind }?.let { Reason.PoorSleep(it.kind.lastNight) }
        val byReadiness = input.readiness == Readiness.Verdict.BELOW
        val below = byReadiness || input.nightBelow == true
        return when {
            input.readiness == Readiness.Verdict.FAR_BELOW -> listOf(Cap(TrainingLevel.REST, Reason.FarBelowUsual))
            // Horší noc po včerejší zátěži, nebo než odezní ta předchozí: pauza, a vysvětlují ji všechny důvody.
            loaded != null && (below || slept != null) ->
                listOfNotNull(loaded, slept, Reason.BelowUsual(byReadiness).takeIf { below }).map { Cap(TrainingLevel.REST, it) }
            below -> listOf(Cap(TrainingLevel.LIGHT, Reason.BelowUsual(byReadiness)))
            input.recovery.any { it.worse } -> listOf(Cap(TrainingLevel.REGULAR, Reason.WorseReadings))
            else -> emptyList()
        }
    }

    private fun byPlan(): Cap? = input.plan?.let { day ->
        when (day.run?.kind) {
            null, RunKind.EASY -> TrainingLevel.LIGHT
            RunKind.LONG, RunKind.RACE -> TrainingLevel.REGULAR
            RunKind.FAST -> null
        }?.let { Cap(it, Reason.ByPlan(day.run)) }
    }

    private fun afterIllness(): Cap? = returning?.let {
        Cap(if (it.step == Illness.Step.REGULAR) TrainingLevel.REGULAR else TrainingLevel.LIGHT, Reason.AfterIllness(it))
    }

    /** Kolik posledních dní do včerejška v řadě mělo zátěž aspoň [from]. */
    private fun daysInRow(from: Strain): Int {
        val days = sessions.filter { it.strain >= from }.map { input.day(it.startMs) }.toSet()
        return generateSequence(input.day(now).minusDays(1)) { it.minusDays(1) }.takeWhile { it in days }.count()
    }

    private fun streak(): List<Cap> {
        val length = daysInRow(Strain.MODERATE)
        return when {
            length >= STREAK_DAYS -> listOf(Reason.NoRestDay(length))
            daysInRow(Strain.HARD) >= HARD_STREAK_DAYS -> listOf(Reason.HardDaysInRow)
            length >= BUSY_STREAK_DAYS && busy != null -> listOf(Reason.NoRestDay(length), busy)
            else -> emptyList()
        }.map { Cap(TrainingLevel.REST, it) }
    }

    private fun pause(): Cap? {
        val days = (now - sessions.last().endMs) / DAY_MS
        return if (days >= PAUSE_DAYS) Cap(TrainingLevel.LIGHT, Reason.LongPause(days)) else null
    }

    private fun enoughHard(): Cap? {
        val hard = sessions.count { it.strain == Strain.HARD && it.startMs >= now - WEEK_DAYS * DAY_MS }
        return Cap(TrainingLevel.REGULAR, Reason.EnoughHard(hard)).takeIf { hard >= if (monthly >= REGULAR_SESSIONS) DailyTraining.MAX_HARD_PER_WEEK else 1 }
    }

    private fun busyWeek(): Reason.BusyWeek? {
        val weekStart = now - WEEK_DAYS * DAY_MS
        val week = sessions.filter { it.startMs >= weekStart }
        val earlier = sessions.filter { it.startMs < weekStart && it.startMs >= now - MONTH_DAYS * DAY_MS }
        val unit = LoadUnit.entries.firstOrNull { u -> u != LoadUnit.TIME && (week + earlier).all { u in it.loads } }
        fun total(all: List<RatedSession>) = all.sumOf { s -> unit?.let { s.loads[it] } ?: s.load }
        val ratio = if (earlier.size >= EARLIER_SESSIONS) total(week) / (total(earlier) / EARLIER_WEEKS) else 0.0
        return Reason.BusyWeek(((ratio - 1) * PERCENT).roundToInt()).takeIf { ratio >= BUSY_RATIO }
    }

    private companion object {
        const val EARLIER_WEEKS = 3
        const val EARLIER_SESSIONS = 6
        const val REGULAR_SESSIONS = 8
        const val WEEKLY_SESSIONS = 4
        const val BUSY_RATIO = 1.5
        const val PERCENT = 100
        const val STREAK_DAYS = 6
        const val HARD_STREAK_DAYS = 2
        const val BUSY_STREAK_DAYS = 3
        val SLEEP = setOf(RecoveryKind.SLEEP, RecoveryKind.SLEEP_THREE_NIGHTS)
        const val PAUSE_DAYS = 14
    }
}

/** Co konkrétně navrhnout: sport a délka podle toho, co člověk sám dělá. */
internal data class TrainingTarget(val sport: Sport, val minutes: Int?, val maxRunM: Double?) {
    companion object {
        private const val LONGEST_RUN_DAYS = 30
        private const val RUN_GROWTH = 1.1
        private const val LIGHT_SHARE = 0.7
        const val MIN_SUGGESTED = 20
        private const val MAX_SUGGESTED = 120
        private const val ROUND_MIN = 5
        private const val MIN_BRISK_SESSIONS = 3
        private val SLOW_SPORTS = setOf(Sport.WALKING, Sport.HIKING)

        /** Bez [chosen] je to sport, který člověk dělá nejčastěji. */
        fun of(sessions: List<RatedSession>, level: TrainingLevel, now: Long, chosen: Sport? = null, without: Sport? = null): TrainingTarget {
            val sport = chosen ?: sport(sessions.filter { it.sport != without }, level, now)
            val longestRun = sessions.filter { it.sport == Sport.RUNNING && it.startMs >= now - LONGEST_RUN_DAYS * DAY_MS }
                .mapNotNull { it.distanceM }.filter { it > 0.0 }.maxOrNull()
            return TrainingTarget(
                sport,
                minutes(sessions.filter { it.sport == sport }.map { it.minutes }.sorted(), level),
                longestRun?.takeIf { sport == Sport.RUNNING && level >= TrainingLevel.REGULAR }?.let { it * RUN_GROWTH },
            )
        }

        /** Nejčastější sport za poslední čtyři týdny. Posilování se nenavrhuje jako lehký den ani do dvou dnů po posledním. */
        private fun sport(sessions: List<RatedSession>, level: TrainingLevel, now: Long): Sport {
            val recent = sessions.filter { it.isTraining && it.sport != Sport.OTHER && it.startMs >= now - MONTH_DAYS * DAY_MS }
            val strengthReady = level >= TrainingLevel.REGULAR &&
                recent.none { it.sport == Sport.STRENGTH && now - it.endMs < DailyTraining.HARD_RECOVERY_H * HOUR_MS }
            val groups = recent.filter { it.sport != Sport.STRENGTH || strengthReady }.groupBy { it.sport }
            // Náročnější den patří sportu, ve kterém jde zrychlit; kdo chodí i běhá, dostane běh.
            val brisk = groups.filter { (s, own) -> s !in SLOW_SPORTS && own.size >= MIN_BRISK_SESSIONS }
            return (if (level == TrainingLevel.HARD && brisk.isNotEmpty()) brisk else groups)
                .maxWithOrNull(compareBy({ it.value.size }, { it.value.maxOf { s -> s.endMs } }))?.key ?: Sport.WALKING
        }

        private fun minutes(own: List<Double>, level: TrainingLevel): Int? {
            if (own.isEmpty() || level == TrainingLevel.REST || level == TrainingLevel.HARD) return null
            val target = Baseline.percentile(own, 0.5) * (if (level == TrainingLevel.LIGHT) LIGHT_SHARE else 1.0)
            return ((target / ROUND_MIN).roundToInt() * ROUND_MIN).coerceIn(MIN_SUGGESTED, MAX_SUGGESTED)
        }
    }
}
