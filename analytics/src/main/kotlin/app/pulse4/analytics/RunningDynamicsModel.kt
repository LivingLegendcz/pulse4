package app.pulse4.analytics

import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlin.math.max

data class BestEffort(
    val label: String,
    val distanceM: Double,
    val timeS: Double,
    val paceSPerKm: Double,
    val elevationChangeM: Double?,
    val startKm: Double,
)

object RunningDynamicsModel {

    /**
     * Zachovává pouze reálné naměřené hodnoty z FIT/hodinek (D1).
     * Nevymýšlí vyvážení L/P (sin), dobu kontaktu, oscilaci, staminu ani cyklistickou dynamiku.
     */
    fun enrichTrack(
        track: List<TrackPoint>,
        @Suppress("UNUSED_PARAMETER") sport: Sport,
        @Suppress("UNUSED_PARAMETER") avgCadence: Double? = null,
        @Suppress("UNUSED_PARAMETER") avgStrideLengthCm: Double? = null,
        @Suppress("UNUSED_PARAMETER") avgGroundContactTimeMs: Double? = null,
        @Suppress("UNUSED_PARAMETER") avgVerticalOscillationCm: Double? = null,
        @Suppress("UNUSED_PARAMETER") avgVerticalRatioPct: Double? = null,
        @Suppress("UNUSED_PARAMETER") aerobicTE: Double? = null,
        @Suppress("UNUSED_PARAMETER") anaerobicTE: Double? = null,
        @Suppress("UNUSED_PARAMETER") maxHr: Int? = null,
    ): List<TrackPoint> = track

    /**
     * Orientační heuristický odhad tréninkového úsilí z času v tepových zónách Z1–Z5 (HLT-5).
     * Používá interní zónové váhy Pulse4 (0.5 / 1.0 / 2.2 / 4.8 / 8.5 za minutu v zóně),
     * nejde o oficiální algoritmus Strava Relative Effort ani klinické skóre.
     * Bez dat o tepových zónách vrací `null` (žádný vymyšlený odhad z času).
     */
    fun computeStravaRelativeEffort(hrZonesTimesS: List<Double>, @Suppress("UNUSED_PARAMETER") totalTimeS: Double): Int? {
        if (hrZonesTimesS.size < 5 || hrZonesTimesS.all { it <= 0.0 }) {
            return null
        }
        val weights = listOf(0.5, 1.0, 2.2, 4.8, 8.5)
        var sum = 0.0
        for (i in 0 until 5) {
            val minInZone = (hrZonesTimesS.getOrElse(i) { 0.0 }) / 60.0
            sum += minInZone * weights[i]
        }
        return sum.toInt().coerceAtLeast(1)
    }

    /**
     * Slovní popis odhadu tréninkového úsilí. Jen popisuje, z čeho číslo vzniklo; nedává tréninková doporučení.
     */
    fun stravaRelativeEffortDescription(score: Int): Pair<String, String> = when {
        score <= 30 -> "Mírné úsilí (odhad)" to "Krátký čas ve vyšších tepových zónách."
        score <= 75 -> "Střední úsilí (odhad)" to "Většina času ve středních tepových zónách."
        score <= 150 -> "Těžké úsilí (odhad)" to "Dlouhý čas ve vyšších tepových zónách."
        else -> "Velmi vysoké úsilí (odhad)" to "Velmi dlouhý čas ve vysokých tepových zónách."
    }

    /**
     * Rychlost po rovině se stejnou energetickou náročností jako běh rychlostí [speedMps] ve sklonu [gradeFraction]
     * (Minetti et al. 2002, viz [GradeAdjustedPace]).
     */
    fun computeGapSpeedMps(speedMps: Double, gradeFraction: Double): Double =
        if (speedMps <= 0.1) speedMps else speedMps * GradeAdjustedPace.costFactor(gradeFraction)

    /** Průměrné GAP tempo (s/km) ze sklonu vyhlazeného výškového profilu; `null` bez výšky nebo vzdálenosti. */
    fun computeAverageGapPaceSPerKm(points: List<TrackPoint>): Double? = GradeAdjustedPace.averagePaceSPerKm(points)

    /**
     * Vyhledání nejlepších odhadovaných úseků (400 m, 1 km, 1 míle, 5 km, 10 km).
     * D4: Chybějící nadmořská výška zůstává null (nikdy 0.0); vzdálenost se nemíchá mezi hodinkami a haversine.
     */
    fun findBestEfforts(points: List<TrackPoint>): List<BestEffort> {
        if (points.size < 2) return emptyList()
        val targets = listOf(
            "400 m" to 400.0,
            "1 km" to 1000.0,
            "1 míle" to 1609.34,
            "5 km" to 5000.0,
            "10 km" to 10000.0,
        )

        val useWatchDist = points.count { it.distanceM != null } >= points.size / 2
        val cumDist = DoubleArray(points.size)
        val cumTime = DoubleArray(points.size)
        val ele = arrayOfNulls<Double>(points.size)

        var dAcc = 0.0
        val t0 = points.first().tMs
        var prevGps: TrackPoint? = points.firstOrNull { it.hasPosition }

        points.forEachIndexed { i, p ->
            if (useWatchDist) {
                val d = p.distanceM
                if (d != null) dAcc = max(dAcc, d)
            } else if (i > 0 && p.lat != null && p.lon != null) {
                val pg = prevGps
                if (pg != null && pg.lat != null && pg.lon != null) {
                    dAcc += Geo.haversineM(pg.lat!!, pg.lon!!, p.lat!!, p.lon!!)
                }
                prevGps = p
            }
            cumDist[i] = dAcc
            cumTime[i] = (p.tMs - t0) / 1000.0
            ele[i] = p.elevationM
        }

        val totalDist = cumDist.last()
        val results = mutableListOf<BestEffort>()

        for ((label, targetM) in targets) {
            if (totalDist < targetM * 0.98) continue

            var bestTimeS = Double.MAX_VALUE
            var bestStartKm = 0.0
            var bestEleChange: Double? = null

            var right = 0
            for (left in 0 until points.size) {
                while (right < points.size && (cumDist[right] - cumDist[left]) < targetM) {
                    right++
                }
                if (right >= points.size) break

                val segDist = cumDist[right] - cumDist[left]
                if (segDist >= targetM) {
                    val segTime = cumTime[right] - cumTime[left]
                    val normTime = segTime * (targetM / segDist)
                    if (normTime < bestTimeS && normTime > 1.0) {
                        bestTimeS = normTime
                        bestStartKm = cumDist[left] / 1000.0
                        val eL = ele[left]
                        val eR = ele[right]
                        bestEleChange = if (eL != null && eR != null) eR - eL else null
                    }
                }
            }

            if (bestTimeS < Double.MAX_VALUE) {
                val pace = (bestTimeS / (targetM / 1000.0))
                results += BestEffort(
                    label = label,
                    distanceM = targetM,
                    timeS = bestTimeS,
                    paceSPerKm = pace,
                    elevationChangeM = bestEleChange,
                    startKm = bestStartKm
                )
            }
        }

        return results
    }
}
