@file:Suppress("MagicNumber") // výšky kroku v metrech

package app.pulse4.figure

import kotlin.math.PI
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

/**
 * Plynulý pohyb mezi polohami. Polohou uprostřed projde bez zastavení a nikdy ji nepřestřelí, takže noha nezajede pod zem.
 * S [loop] jde dokola (běh, švihadlo), jinak tam a zpátky. Klíč `d` říká, za jak dlouho přijde další poloha (ve skutečném
 * tempu, ukázka je [SLOWER]krát pomalejší), `p` kolik sekund v poloze zůstane. U klidných cviků se v obratu krátce zastaví.
 */
internal class Motion(private val poses: List<Pose>, private val loop: Boolean, private val slide: Boolean, private val arcs: Arcs?, private val held: (Pose) -> V3) {
    /** Každá zastávka a po ní cesta k další poloze: číslo polohy a délka v sekundách. */
    private val stops: List<Pair<Int, Double>> = (if (loop) poses.indices.toList() else poses.indices + (poses.size - 2 downTo 1)).let { way ->
        val travel = way.indices.map { i -> if (poses.size == 1) STILL else SLOWER * poses[if (loop) way[i] else min(way[i], way[(i + 1) % way.size])].get("d", USUAL)[0] }
        way.flatMapIndexed { i, pose ->
            val turn = loop || pose == 0 || pose == poses.size - 1
            val calm = poses.size > 1 && turn && min(travel[i], travel[(i + way.size - 1) % way.size]) >= CALM
            listOf(pose to poses[pose].get("p", if (calm) PAUSE else 0.0)[0], pose to travel[i])
        }.filter { it.second > 0 }
    }
    private val order = stops.map { it.first } + 0
    private val lengths = stops.map { it.second }
    val seconds: Double = lengths.sum()

    private val keys = poses.flatMap { it.keys }.toSet() - "d" - "p"
    private val values: Map<String, List<DoubleArray>> = keys.associateWith { key -> filled(key) }
    private val slopes: Map<String, List<DoubleArray>> = values.mapValues { (_, v) -> order.dropLast(1).indices.map { at -> slope(v, at) } }

    /** Poloha v čase [time] a jaká část opakování uplynula. */
    fun at(time: Double): Pair<Pose, Double> {
        var left = time.mod(seconds)
        var i = 0
        while (i < lengths.size - 1 && left >= lengths[i]) left -= lengths[i++]
        val t = (left / lengths[i]).coerceIn(0.0, 1.0)
        // Ve výdrži se hýbe jen hrudník, jak figurína dýchá.
        val breath = if (order[i] == order[i + 1] && lengths[i] >= HOLD) sin(left / lengths[i] * PI * (lengths[i] / BREATH).roundToInt()).let { it * it } else 0.0
        val pose = Pose(
            values.filterKeys { it != "b" || flying(i) }.mapValues { (key, v) ->
                val (a, b) = slopes.getValue(key).let { it[i] to it[(i + 1) % it.size] }
                between(v[order[i]], a, v[order[i + 1]], b, t, lengths[i]).also { if (key in STEPPING) it[1] += step(key, i, v) * 4 * t * (1 - t) else if (key == "u") it[0] -= breath }
            },
        )
        return (arcs?.bow(pose, order[i], order[i + 1]) ?: pose) to time.mod(seconds) / seconds
    }

    /** Míč letí, když ho aspoň na jednom konci úseku ruce nedrží. */
    private fun flying(i: Int) = "b" in poses[order[i]] || "b" in poses[order[i + 1]]

    /** O kolik se noha nebo ruka při přesunu po zemi zvedne. Obě nohy najednou jen v rychlém skoku. */
    private fun step(key: String, i: Int, v: List<DoubleArray>): Double {
        fun far(k: List<DoubleArray>) = k[order[i]].let { a -> k[order[i + 1]].let { b -> if (min(a[1], b[1]) < LOW && maxOf(a[1], b[1]) < LOW + 0.06) hypot(a[0] - b[0], a[2] - b[2]) else 0.0 } }
        val other = values[key.dropLast(1) + if (key.endsWith("L")) "R" else "L"]
        val both = other != null && far(other) > NEAR
        val dragged = slide || both && lengths[i] > HOP
        return if (dragged || far(v) <= NEAR) 0.0 else min(0.09, far(v) * 0.3)
    }

    private fun filled(key: String): List<DoubleArray> {
        val own = poses.map { if (key in it) it.raw(key) else if (key == "b") held(it).let { h -> doubleArrayOf(h.x, h.y, h.z) } else Pose.usual(key) }
        val full = own.mapIndexed { i, v -> v ?: own.indices.filter { own[it] != null }.minBy { kotlin.math.abs(it - i) }.let { own[it]!! } }
        val size = full.maxOf { it.size }
        return full.map { it.copyOf(size) }
    }

    /** Sklon křivky v poloze: v obratu nula, jinak takový, aby mezi polohami nic nepřestřelilo. */
    private fun slope(v: List<DoubleArray>, at: Int): DoubleArray {
        val last = lengths.size - 1
        val before = if (at > 0) at - 1 else last
        val (h0, h1) = lengths[before] to lengths[at]
        return DoubleArray(v[0].size) { c ->
            val here = v[order[at]][c]
            val d0 = (here - v[order[before]][c]) / h0
            val d1 = (v[order[at + 1]][c] - here) / h1
            if (d0 * d1 <= 0) 0.0 else (3 * (h0 + h1)).let { it / ((2 * h1 + h0) / d0 + (h1 + 2 * h0) / d1) }
        }
    }

    @Suppress("LongParameterList") // dva konce úseku s jejich sklony
    private fun between(a: DoubleArray, sa: DoubleArray, b: DoubleArray, sb: DoubleArray, t: Double, h: Double) = DoubleArray(a.size) { c ->
        val u = 1 - t
        a[c] * (1 + 2 * t) * u * u + b[c] * t * t * (3 - 2 * t) + h * t * u * (sa[c] * u - sb[c] * t)
    }

    private companion object {
        const val USUAL = 1.3
        const val STILL = 2.6
        const val LOW = 0.15
        const val NEAR = 0.06
        const val HOP = 0.8
        const val SLOWER = 1.6
        const val CALM = 1.4
        const val PAUSE = 0.4
        const val HOLD = 4.0
        const val BREATH = 4.0
        val STEPPING = setOf("fL", "fR", "hL", "hR")
    }
}
