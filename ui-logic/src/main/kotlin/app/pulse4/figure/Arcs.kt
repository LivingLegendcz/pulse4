@file:Suppress("MagicNumber") // míry těla v metrech

package app.pulse4.figure

import kotlin.math.abs

/**
 * Ruka se mezi polohami nepohybuje po přímce, ale obloukem kolem ramene, a zdvižená noha kolem kyčle. Přímka by vedla těsně
 * kolem kloubu a končetina by se cestou složila, třeba při otevření paže ze země ke stropu. Kde se přímka ke kloubu
 * nepřiblíží, zůstane (tlak s činkou, krok). [together] je jedno závaží v obou rukou, které se proto musí hnout stejně.
 */
internal class Arcs(private val poses: List<Pose>, private val together: Boolean) {
    private class Arc(val key: String, val limb: Int, val from: V3, val to: V3, val middle: V3, val start: V3, val path: V3, val weight: Double)

    private val known = HashMap<Pair<Int, Int>, List<Arc>>()

    fun bow(pose: Pose, from: Int, to: Int): Pose {
        val arcs = if (from == to) emptyList() else known.getOrPut(from to to) { find(poses[from], poses[to]) }
        if (arcs.isEmpty()) return pose
        val now = Skeleton.solve(pose)
        val moves = arcs.map { arc ->
            val sign = Skeleton.SIDES[arc.limb].second
            val at = pose.point(arc.key, sign)
            val s = (((at - arc.start) dot arc.path) / (arc.path dot arc.path)).coerceIn(0.0, 1.0)
            val way = arc.from.unit * ((1 - s) * (1 - s)) + arc.middle * (2 * s * (1 - s)) + arc.to.unit * (s * s)
            val bowed = root(now, arc.key, arc.limb) + way.unit * (arc.from.length * (1 - s) + arc.to.length * s)
            (V3(bowed.x, maxOf(bowed.y, minOf(at.y, 0.05)), bowed.z) - at) * arc.weight
        }
        val same = together && arcs.size == 2 && arcs.all { it.key[0] == 'h' }
        return arcs.foldIndexed(pose) { i, p, arc ->
            val sign = Skeleton.SIDES[arc.limb].second
            p.with(arc.key, pose.point(arc.key, sign) + if (same) (moves[0] + moves[1]) * 0.5 else moves[i], sign)
        }
    }

    private fun find(a: Pose, b: Pose): List<Arc> {
        if (a.get("c", 0.0, Double.NaN)[1].isNaN()) return emptyList()
        val (first, last) = Skeleton.solve(a) to Skeleton.solve(b)
        return LIMBS.mapNotNull { (key, limb) ->
            if (key !in a || key !in b) return@mapNotNull null
            val sign = Skeleton.SIDES[limb].second
            val (start, end) = a.point(key, sign) to b.point(key, sign)
            val (from, to) = start - root(first, key, limb) to end - root(last, key, limb)
            // Noha jde obloukem, jen když se zvedá vysoko; při kroku se v koleni ohnout má.
            val moves = (end - start).length > 0.15 && maxOf(start.y, end.y) > 0.15 && (key[0] == 'h' || abs(end.y - start.y) > 0.6)
            val near = (from.length + to.length) / 2 - ((from + to) * 0.5).length
            val weight = ((near - 0.015) / 0.03).coerceIn(0.0, 1.0)
            if (moves && weight > 0) Arc(key, limb, from, to, middle(first, from.unit, to.unit, key, sign), start, end - start, weight) else null
        }
    }

    /** Řídicí bod oblouku. Když jde paže zdola nahoru nebo naopak, vede se dopředu a do strany, kudy to rameno umí. */
    private fun middle(s: Skeleton, a: V3, b: V3, key: String, sign: Double): V3 {
        val opposite = ((-0.2 - (a dot b)) / 0.8).coerceIn(0.0, 1.0)
        val free = if (key[0] == 'h') s.chest.f + s.chest.r * (sign * if (together) 0.0 else 0.6) else s.pelvis.f * 0.5 - s.pelvis.u
        val half = ((a + b) * 0.5 + free.unit * (opposite * 0.9)).or({ free }, 0.05).unit
        return half * 2.0 - (a + b) * 0.5
    }

    private fun root(s: Skeleton, key: String, limb: Int) = if (key[0] == 'h') s.arms[limb].shoulder else s.legs[limb].hip

    private companion object {
        val LIMBS = listOf("hL" to 0, "hR" to 1, "fL" to 0, "fR" to 1)
    }
}
