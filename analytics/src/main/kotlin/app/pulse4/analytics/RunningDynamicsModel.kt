package app.pulse4.analytics

import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.tr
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

    /** Body Pulse4 za minutu v tepových zónách Z1–Z5; vlastní váhy aplikace, ne z Garminu. */
    val ZONE_POINTS = listOf(0.5, 1.0, 2.2, 4.8, 8.5)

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
        var sum = 0.0
        for (i in 0 until 5) {
            val minInZone = (hrZonesTimesS.getOrElse(i) { 0.0 }) / 60.0
            sum += minInZone * ZONE_POINTS[i]
        }
        return sum.toInt().coerceAtLeast(1)
    }

    /** Kolik bodů to je. Záměrně nehodnotí úsilí: hodnocení tréninku od Garminu na téže obrazovce by si s ním odporovalo. */
    fun stravaRelativeEffortDescription(score: Int): String = when {
        score <= 30 -> tr("Málo bodů", "Few points")
        score <= 75 -> tr("Středně bodů", "A medium number of points")
        score <= 150 -> tr("Hodně bodů", "Many points")
        else -> tr("Velmi mnoho bodů", "A very high number of points")
    }

    /**
     * Vyhledání nejlepších odhadovaných úseků (400 m, 1 km, 1 míle, 5 km, 10 km).
     * D4: Chybějící nadmořská výška zůstává null (nikdy 0.0); vzdálenost se nemíchá mezi hodinkami a haversine.
     * Úsek nikdy nevede přes skok v GPS; záznam s delší jízdou (zapomenuté hodinky v autě) nemá úseky žádné.
     */
    fun findBestEfforts(points: List<TrackPoint>): List<BestEffort> {
        val way = Way(points)
        if (points.size < 2 || way.brokenS > MAX_BROKEN_S) return emptyList()
        val targets = listOf(
            "400 m" to 400.0,
            "1 km" to 1000.0,
            tr("1 míle", "1 mile") to 1609.34,
            "5 km" to 5000.0,
            "10 km" to 10000.0,
        )

        val cumDist = way.dist
        val cumTime = way.time
        val ele = points.map { it.elevationM }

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
                if (segDist >= targetM && way.broken[left] == way.broken[right]) {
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

    /** Jaká část délky trasy je skok v GPS nebo jízda, 0 až 1. */
    fun brokenShare(points: List<TrackPoint>): Double = Way(points).run { if (brokenM > 0.0) brokenM / dist.last() else 0.0 }

    /** Světové rekordy mužů v běhu (m, s): kdo je na některé z těch vzdáleností rychlejší, neběžel. */
    internal val WORLD_RECORDS = mapOf(100.0 to 9.58, 200.0 to 19.19, 400.0 to 43.03, 1000.0 to 131.0, 5000.0 to 755.0, 10_000.0 to 1571.0)

    /** Skok v GPS trvá vteřiny; delší nemožná rychlost je jízda a ani zbytek záznamu pak nemusí být běh. */
    private const val MAX_BROKEN_S = 60.0

    /** Uběhnutá vzdálenost (m), čas (s) a počet nemožně rychlých kroků od začátku trasy po každý bod. */
    private class Way(points: List<TrackPoint>) {
        val dist = DoubleArray(points.size)
        val time = DoubleArray(points.size) { (points[it].tMs - points[0].tMs) / 1000.0 }
        val broken = IntArray(points.size)
        var brokenM = 0.0
            private set
        var brokenS = 0.0
            private set

        init {
            measure(points)
            val bad = BooleanArray(points.size)
            WORLD_RECORDS.forEach { (m, s) -> markFaster(m, s, bad) }
            for (i in 1 until points.size) {
                broken[i] = broken[i - 1] + if (bad[i]) 1 else 0
                if (bad[i]) {
                    brokenM += dist[i] - dist[i - 1]
                    brokenS += time[i] - time[i - 1]
                }
            }
        }

        private fun measure(points: List<TrackPoint>) {
            val useWatchDist = points.count { it.distanceM != null } >= points.size / 2
            var sum = 0.0
            var prev: TrackPoint? = null
            points.forEachIndexed { i, p ->
                if (useWatchDist) {
                    sum = max(sum, p.distanceM ?: 0.0)
                } else if (p.hasPosition) {
                    prev?.let { sum += Geo.haversineM(it.lat!!, it.lon!!, p.lat!!, p.lon!!) }
                    prev = p
                }
                dist[i] = sum
            }
        }

        /** Označí kroky, na kterých se [meters] ujde rychleji než za [seconds]. Od kratších vzdáleností, aby skok neoznačil i své okolí. */
        private fun markFaster(meters: Double, seconds: Double, bad: BooleanArray) {
            val before = bad.runningFold(0) { n, b -> if (b) n + 1 else n }
            var left = 0
            for (right in 1 until dist.size) {
                while (left + 1 < right && dist[right] - dist[left + 1] >= meters) left++
                val m = dist[right] - dist[left]
                if (m >= meters && before[right + 1] == before[left + 1] && time[right] - time[left] < seconds * m / meters) bad.fill(true, left + 1, right + 1)
            }
        }
    }
}
