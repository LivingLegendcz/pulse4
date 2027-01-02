package app.pulse4.analytics

import app.pulse4.domain.Sport
import kotlin.math.roundToInt

/**
 * Konkrétní čísla k navrženému volnému nebo běžnému běhu a jízdě; u kardia jen tep. Co se z vlastních dat spočítat nedá, je `null`.
 * Meze tempa jsou v sekundách na kilometr, [paceFast] je ta rychlejší.
 */
data class SessionGuide(
    val hrLow: Int? = null,
    val hrHigh: Int? = null,
    val paceFast: Int? = null,
    val paceSlow: Int? = null,
    /** Tempo je dopočítané z tepu při vlastních bězích; jinak je to jen obvyklé vlastní tempo. */
    val paceFromHeartRate: Boolean = false,
    val distanceM: Double? = null,
) {
    companion object {
        const val MIN_RUNS = 3
        private const val RECENT_DAYS = 90
        private const val M_PER_KM = 1000.0
        private const val S_PER_MIN = 60
        private const val MIN_RUN_MIN = 15.0
        private const val MIN_RUN_M = 2000.0
        /** Pomalejší už je chůze (asi 9:15 na kilometr), rychlejší chyba měření. */
        private val RUN_SPEED = 1.8..6.2
        private val USABLE_RESERVE = 0.4..0.97
        private val EASY = 0.55..0.70
        private val USUAL = 0.65..0.78
        private const val SLOWER_THAN_USUAL = 1.15

        /**
         * Tep je podíl rozpětí mezi klidovým a maximálním tepem: u běhu odpovídá podílu rezervy spotřeby kyslíku, a ta
         * roste s rychlostí zhruba přímo úměrně. Z rychlosti a tepu vlastních běhů tak jde dopočítat, jak rychle člověk
         * poběží při nižším tepu. Kdo běhá jen svižně, dostane volný běh opravdu volný. Kde pásma leží, jsme zvolili sami.
         */
        internal fun of(input: DailyTraining.Input, sessions: List<RatedSession>, level: TrainingLevel, target: TrainingTarget): SessionGuide? {
            val band = mapOf(TrainingLevel.LIGHT to EASY, TrainingLevel.REGULAR to USUAL)[level]
            val reserve = HeartReserve.of(input)
            val hr = SessionGuide(band?.let { reserve?.bpm(it.start) }, band?.let { reserve?.bpm(it.endInclusive) })
            return when {
                band == null -> null
                target.sport == Sport.RUNNING -> hr.withPace(runs(input, sessions), reserve, band, target.minutes)
                else -> hr.takeIf { target.sport in listOf(Sport.CYCLING, Sport.OTHER) && it.hrLow != null }
            }
        }

        private fun SessionGuide.withPace(runs: List<RatedSession>, reserve: HeartReserve?, band: ClosedFloatingPointRange<Double>, minutes: Int?): SessionGuide {
            val speeds = runs.map(::speed).sorted()
            // Rychlost při plném rozpětí tepu, z každého běhu jedna.
            val full = runs.mapNotNull { r -> reserve?.share(r)?.takeIf { it in USABLE_RESERVE }?.let { speed(r) / it } }.sorted()
            val range = when {
                full.size >= MIN_RUNS -> Baseline.percentile(full, 0.5).let { it * band.start..minOf(it * band.endInclusive, speeds.last()) }
                speeds.size < MIN_RUNS -> return this
                band == EASY -> Baseline.percentile(speeds, 0.5).let { it / SLOWER_THAN_USUAL..it }
                else -> Baseline.percentile(speeds, 0.25)..Baseline.percentile(speeds, 0.75)
            }
            val slow = maxOf(range.start, RUN_SPEED.start)
            val fast = range.endInclusive
            return if (slow >= fast) this else copy(
                paceFast = (M_PER_KM / fast).roundToInt(),
                paceSlow = (M_PER_KM / slow).roundToInt(),
                paceFromHeartRate = full.size >= MIN_RUNS,
                distanceM = minutes?.let { (slow + fast) / 2 * it * S_PER_MIN },
            )
        }

        private fun speed(s: RatedSession) = checkNotNull(s.distanceM) / (s.minutes * S_PER_MIN)

        /** Běhy za poslední čtvrtrok; kdo jich má málo, tomu poslouží i starší. */
        private fun runs(input: DailyTraining.Input, sessions: List<RatedSession>): List<RatedSession> {
            val all = (sessions + input.older)
                .filter { it.sport == Sport.RUNNING && !it.distanceEstimated && it.minutes >= MIN_RUN_MIN && (it.distanceM ?: 0.0) >= MIN_RUN_M && speed(it) in RUN_SPEED }
                .sortedByDescending { it.startMs }
            val recent = all.filter { it.startMs >= input.nowMs - RECENT_DAYS * DAY_MS }
            return if (recent.size >= MIN_RUNS) recent else all.take(MIN_RUNS)
        }
    }
}

/** Rozpětí mezi klidovým a maximálním tepem; bez obou hodnot se tep nenavrhuje. */
private class HeartReserve(val rest: Int, val width: Int) {
    fun bpm(share: Double): Int = (rest + share * width).roundToInt()
    fun share(s: RatedSession): Double? = s.avgHeartRate?.let { (it - rest).toDouble() / width }

    companion object {
        fun of(input: DailyTraining.Input): HeartReserve? {
            val rest = input.restingBpm ?: return null
            return input.hrMaxBpm?.minus(rest)?.takeIf { it > 0 }?.let { HeartReserve(rest, it) }
        }
    }
}
