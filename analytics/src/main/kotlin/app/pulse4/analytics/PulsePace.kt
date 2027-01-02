package app.pulse4.analytics

import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityKind
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint

/** Převod tepu na rychlost pro jeden druh pohybu a jednoho člověka, postup popisuje [DistanceEstimate]. */
internal class PulsePace private constructor(private val curve: List<Pair<Double, Double>>, private val top: Double, private val reserve: (Double) -> Double) {
    /** Rychlost v m/s při tepu [bpm]. */
    fun at(bpm: Double): Double {
        val met = 1 + top * reserve(bpm)
        val kmh = curve.zipWithNext().firstOrNull { (_, to) -> met <= to.first }?.let { (from, to) ->
            from.second + (to.second - from.second) * ((met - from.first) / (to.first - from.first)).coerceAtLeast(0.0)
        }
        return (kmh ?: curve.last().second) / KMH
    }

    /** Průměrná rychlost z tepu v jednotlivých úsecích; `null`, když tep v záznamu z větší části chybí. */
    fun over(track: List<TrackPoint>, durationS: Double): Double? {
        var seconds = 0.0
        var meters = 0.0
        for ((p, q) in track.zipWithNext()) {
            val dt = (q.tMs - p.tMs) / MS_PER_S
            val bpm = q.heartRate?.takeIf { it > 0 }
            if (bpm != null && dt > 0.0 && dt <= MAX_POINT_GAP_S) {
                seconds += dt
                meters += at(bpm.toDouble()) * dt
            }
        }
        return if (seconds >= durationS * MIN_COVERAGE) meters / seconds else null
    }

    companion object {
        private const val KMH = 3.6
        private const val MS_PER_S = 1000.0
        private const val S_PER_MIN = 60.0
        private const val USUAL_REST_BPM = 60
        private const val MAX_POINT_GAP_S = 60.0
        private const val MIN_COVERAGE = 0.5
        private const val ML_PER_MET = 3.5
        private const val ML_PER_RUN_M = 0.2
        private const val UTH = 15.3
        private val MAX_MET = 5.0..20.0
        private val RUN_MPS = 1.9..6.2
        private val STEADY_RESERVE = 0.4..0.95
        private const val MIN_RUNS = 2

        /** Body (MET, km/h). Led: Compendium of Physical Activities a měření 20,2 až 22,9 km/h u hokejistů (McGill University). */
        private val ICE = listOf(3.0 to 0.0, 4.0 to 6.0, 5.5 to 11.0, 9.0 to 16.5, 11.0 to 20.2, 12.7 to 21.4, 15.8 to 22.9)

        /** Inline: Compendium, řádky s rychlostí 14,4 až 24 km/h. */
        private val INLINE = listOf(3.0 to 0.0, 5.0 to 9.0, 7.5 to 14.4, 9.8 to 17.7, 12.3 to 21.3, 15.5 to 24.0)

        /** Hra na hřišti: střídá se chůze, běh a stání, proto pod rovnicí souvislého běhu. */
        private val GAME = listOf(2.0 to 0.0, 3.0 to 3.5, 7.8 to 7.0, 10.0 to 9.0, 13.0 to 12.0)
        private val FOOT = listOf(2.0 to 0.0, 3.3 to 4.5, 5.0 to 6.0, 8.0 to 7.4, 20.0 to 20.0)

        private val CURVES = DistanceEstimate.GAMES.associateWith { GAME } + mapOf("skating" to ICE, "inline_skating" to INLINE)

        /** `null`, když pro druh pohybu převod není nebo není znám maximální tep. */
        fun of(sport: Sport, kind: ActivityKind?, known: List<Activity>, person: DistanceEstimate.Person): PulsePace? {
            val curve = CURVES[kind?.key] ?: FOOT.takeIf { sport == Sport.RUNNING || sport == Sport.WALKING }
            val rest = person.restingBpm ?: USUAL_REST_BPM
            val max = person.hrMaxBpm?.takeIf { it > rest }
            if (curve == null || max == null) return null
            val reserve = { bpm: Double -> ((bpm - rest) / (max - rest)).coerceIn(0.0, 1.0) }
            return PulsePace(curve, capacity(known, rest, max, reserve), reserve)
        }

        /** O kolik MET nad klidem je vlastní maximum. */
        private fun capacity(known: List<Activity>, rest: Int, max: Int, reserve: (Double) -> Double): Double {
            val runs = known.filter { it.sport == Sport.RUNNING && speed(it) in RUN_MPS }.mapNotNull { run ->
                run.avgHeartRate?.let { reserve(it.toDouble()) }?.takeIf { it in STEADY_RESERVE }?.let { speed(run) * S_PER_MIN * ML_PER_RUN_M / ML_PER_MET / it }
            }
            val fromPulse = UTH * max / rest / ML_PER_MET - 1
            return (median(runs.takeIf { it.size >= MIN_RUNS }.orEmpty()) ?: fromPulse).coerceIn(MAX_MET)
        }
    }
}
