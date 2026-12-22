package app.pulse4.analytics

import app.pulse4.domain.TrackPoint

/**
 * Tempo upravené o sklon (GAP) podle energetické náročnosti běhu, Minetti et al. 2002 (J Appl Physiol 93:1039–1046):
 * Cr(i) = 155,4·i⁵ − 30,4·i⁴ − 43,3·i³ + 46,3·i² + 19,5·i + 3,6 J·kg⁻¹·m⁻¹, platí pro sklon −0,45 až +0,45.
 *
 * Sklon se bere z výšky vyhlazené přes [WINDOW_M] metrů dráhy a z rozdílu přes stejně dlouhý úsek. Mezi sousedními
 * vzorky (1 Hz = 2–4 m) je rozdíl výšky pod rozlišením barometru (0,2–1 m), takže by vycházel šum nebo nula.
 * Výsledek je čas pohybu dělený „rovinnou“ vzdáleností Σ faktor(sklon)·Δd. Rovnice platí jen pro běh.
 */
object GradeAdjustedPace {
    const val WINDOW_M = 40.0
    private const val MIN_SPAN_M = 10.0
    private const val MAX_GRADE = 0.45
    private const val MIN_MOVING_MPS = 0.3
    private const val MIN_PROFILE_POINTS = 2
    private const val M_PER_KM = 1000.0
    private const val MS_PER_S = 1000.0
    private const val C5 = 155.4
    private const val C4 = -30.4
    private const val C3 = -43.3
    private const val C2 = 46.3
    private const val C1 = 19.5
    private const val C0 = 3.6

    /** Náročnost běhu ve sklonu [grade] (zlomek, +0,10 = 10 % do kopce) vůči rovině. */
    fun costFactor(grade: Double): Double {
        val i = grade.coerceIn(-MAX_GRADE, MAX_GRADE)
        return (((((C5 * i + C4) * i + C3) * i + C2) * i + C1) * i + C0) / C0
    }

    /** Průměrné GAP tempo v s/km; `null` bez výškového profilu, bez vzdálenosti nebo bez pohybu. */
    fun averagePaceSPerKm(points: List<TrackPoint>): Double? {
        val dist = TrackDistance.cumulative(points)
        val profile = Profile.of(points, dist) ?: return null
        var movingS = 0.0
        var flatM = 0.0
        for (i in 1 until points.size) {
            val dd = dist[i] - dist[i - 1]
            val dt = (points[i].tMs - points[i - 1].tMs) / MS_PER_S
            if (dt > 0.0 && dd / dt >= MIN_MOVING_MPS) {
                movingS += dt
                flatM += dd * costFactor(profile.grade((dist[i] + dist[i - 1]) / 2))
            }
        }
        return if (flatM > 0.0 && movingS > 0.0) movingS / (flatM / M_PER_KM) else null
    }

    /** Výškový profil po dráze, vyhlazený klouzavým průměrem přes [WINDOW_M]. */
    private class Profile(private val d: DoubleArray, private val e: DoubleArray) {
        fun grade(at: Double): Double {
            val lo = (at - WINDOW_M / 2).coerceAtLeast(d.first())
            val hi = (at + WINDOW_M / 2).coerceAtMost(d.last())
            return if (hi - lo < MIN_SPAN_M) 0.0 else (elevation(hi) - elevation(lo)) / (hi - lo)
        }

        private fun elevation(at: Double): Double {
            val found = d.binarySearch(at)
            val hi = (if (found >= 0) found else -found - 1).coerceIn(1, d.size - 1)
            val span = d[hi] - d[hi - 1]
            val w = if (span > 0.0) ((at - d[hi - 1]) / span).coerceIn(0.0, 1.0) else 0.0
            return e[hi - 1] + (e[hi] - e[hi - 1]) * w
        }

        companion object {
            fun of(points: List<TrackPoint>, dist: DoubleArray): Profile? {
                val idx = points.indices.filter { points[it].elevationM != null }
                val d = DoubleArray(idx.size) { dist[idx[it]] }
                val raw = DoubleArray(idx.size) { points[idx[it]].elevationM ?: 0.0 }
                val usable = idx.size >= MIN_PROFILE_POINTS && d.last() - d.first() >= MIN_SPAN_M
                return if (usable) Profile(d, smooth(d, raw)) else null
            }

            private fun smooth(d: DoubleArray, raw: DoubleArray): DoubleArray {
                val prefix = DoubleArray(raw.size + 1)
                for (i in raw.indices) prefix[i + 1] = prefix[i] + raw[i]
                var lo = 0
                var hi = 0
                return DoubleArray(raw.size) { i ->
                    while (d[i] - d[lo] > WINDOW_M / 2) lo++
                    while (hi + 1 < d.size && d[hi + 1] - d[i] <= WINDOW_M / 2) hi++
                    (prefix[hi + 1] - prefix[lo]) / (hi + 1 - lo)
                }
            }
        }
    }
}

/** Kumulativní dráha bodů: údaj hodinek, má-li ho aspoň polovina bodů, jinak součet úseků GPS. Zdroje se nemíchají. */
internal object TrackDistance {
    fun cumulative(points: List<TrackPoint>): DoubleArray {
        val useWatch = points.count { it.distanceM != null } >= (points.size + 1) / 2
        var acc = 0.0
        var prev: TrackPoint? = null
        return DoubleArray(points.size) { i ->
            val p = points[i]
            if (useWatch) {
                acc = maxOf(acc, p.distanceM ?: acc)
            } else if (p.hasPosition) {
                acc += prev?.let { Geo.haversineM(it.lat ?: 0.0, it.lon ?: 0.0, p.lat ?: 0.0, p.lon ?: 0.0) } ?: 0.0
                prev = p
            }
            acc
        }
    }
}
