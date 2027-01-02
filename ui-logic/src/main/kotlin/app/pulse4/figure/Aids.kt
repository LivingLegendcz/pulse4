@file:Suppress("MagicNumber", "TooManyFunctions") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

/**
 * Pomůcky, které ke společnému pohybu přidává jednotlivý cvik: čtvrtá část zápisu ukázky, třeba `PULL_UP:::bandbar`
 * nebo `PUSH_UP_DECLINE:::-box+football`. Oddělují se `+`, `-box` náčiní pohybu naopak odebere. Kde jsou ruce nebo nohy
 * na něčem vyvýšené, nakloní se celá poloha, takže kvůli tomu nemusí vznikat další pohyb.
 */
internal object Aids {
    /** Jak vysoko je zápěstí nebo kotník na pomůcce. */
    private val HANDS = mapOf("handball" to .50, "handmed" to .27, "handbosu" to .27, "handstrap" to .40, "handlift" to .20)
    private val FEET = mapOf("football" to .52, "footbosu" to .31, "footmed" to .32, "footroll" to .24, "footstrap" to .42, "footbox" to .50)
    private val ON_BODY = setOf(
        "bandbar", "ankleband", "backband", "soleband", "neckband", "anklepull", "elastic", "towel", "footdisc", "handdisc", "kneeroll", "kneeball", "ankleball", "lumbarball", "seatball", "incline", "bellyball", "sled",
    )
    val known: Set<String> = HANDS.keys + FEET.keys + ON_BODY

    fun lifted(poses: List<Pose>, aids: Map<String, List<Double>>): List<Pose> = poses.feetOn(aids).handsOn(aids).map { p ->
        when {
            "bandbar" in aids -> p.then("l=10,2,95")
            "incline" in aids -> p.prone(52.0, 0.60)
            "bellyball" in aids -> p.prone(82.0, 0.56)
            else -> p
        }
    }

    /** Vleže na zádech se zvednou jen chodidla, v podporu se celé tělo nakloní kolem rukou. */
    @Suppress("ReturnCount") // bez pomůcky nebo bez opřených nohou není co měnit
    private fun List<Pose>.feetOn(aids: Map<String, List<Double>>): List<Pose> {
        val height = FEET.entries.firstOrNull { it.key in aids }?.value ?: return this
        val low = first().let { p -> listOf("fL", "fR").filter { it in p }.minByOrNull { p.point(it).x } } ?: return this
        val from = first().point(low)
        // Na bedně stojí v podporu jen špičky, kotník je výš.
        if (first().leaning) return tilted(first().point("hR"), from, if ("footbox" in aids) height + 0.06 else height, "f")
        val up = V3((height - from.y) * 0.5, height - from.y, 0.0)
        return map { p -> listOf("fL", "fR").fold(p) { q, key -> if (key in q && q.point(key).y < 0.2) q.with(key, q.point(key) + up, 1.0) else q } }
    }

    private fun List<Pose>.handsOn(aids: Map<String, List<Double>>): List<Pose> {
        val height = HANDS.entries.firstOrNull { it.key in aids }?.value
        if (height == null || !first().leaning) return this
        val apart = mapOf("handball" to 0.13, "handmed" to 0.06).entries.firstOrNull { it.key in aids }?.value
        val feet = listOf("fL", "fR", "c").first { it in first() }
        return tilted(first().point(feet), first().point("hR"), height, "h").map { p ->
            listOf("hL", "hR").filter { it in p }.fold(p) { q, key -> q.point(key).let { q.with(key, V3(it.x, it.y, apart ?: it.z), 1.0).then("g${key[1]}=${it.y - 0.05}") } }
        }
    }

    /** Podpor nebo klek s rukama na zemi. */
    private val Pose.leaning: Boolean get() = pitch > LYING && "hR" in this
    private val Pose.pitch: Double get() = get("r", 0.0)[0]

    /** Celá poloha otočená kolem opory [pivot] tak, aby se [end] dostal do výšky [height]. */
    private fun List<Pose>.tilted(pivot: V3, end: V3, height: Double, limb: String): List<Pose> {
        val side = if (end.x > pivot.x) 1.0 else -1.0
        val angle = side * (asin(((height - end.y) / hypot(end.x - pivot.x, end.y - pivot.y)).coerceIn(0.0, 0.7)))
        return map { p ->
            listOf("c", limb + "L", limb + "R").filter { it in p }.fold(p.pitched(p.pitch - deg(angle))) { q, key -> q.with(key, pivot + (p.point(key) - pivot).turned(angle), 1.0) }
                .let { q -> if (limb == "f" && "tR" in q) q.then("t=${q.get("tR", 0.0)[0] + deg(angle)}") else q }
        }
    }

    /** Leh na břiše přenesený na míč nebo šikmou lavici: trup podepřený, špičky na zemi. */
    private fun Pose.prone(pitch: Double, height: Double): Pose {
        val from = point("c")
        val to = V3(0.0, height, 0.0)
        val turn = rad(this.pitch - pitch)
        val body = with("c", to, 1.0).pitched(pitch).then("f=-.64,.12,.12 k=.2,-1,0 t=-60")
        return listOf("hL", "hR").filter { it in this }.fold(body) { q, key -> q.with(key, to + (point(key) - from).turned(turn), 1.0) }
    }

    private fun Pose.pitched(pitch: Double) = get("r", 0.0, 0.0, 0.0, 0.0).let { then("r=$pitch,${it[1]},${it[2]},${it[3]}") }
    private fun V3.turned(a: Double) = V3(x * cos(a) - y * sin(a), x * sin(a) + y * cos(a), z)
    private fun deg(a: Double) = a * 180 / Math.PI

    private const val LYING = 40.0
    private const val CEILING = 3.4

    /** Náčiní jedné pomůcky; co tu není, patří do [Gear]. */
    @Suppress("CyclomaticComplexMethod") // tabulka: jedna věc na řádek
    fun parts(what: String, v: List<Double>, s: Skeleton, grips: List<V3>): List<Part>? {
        val hands = (grips[0] + grips[1]) * 0.5
        val feet = feet(s).let { V3(v.firstOrNull() ?: it.x, it.y, it.z) }
        fun middle(of: (Leg) -> V3) = (of(s.legs[0]) + of(s.legs[1])) * 0.5
        fun band(vararg points: V3) = Gear.path(points.toList(), 0.007, Paint.BAND)
        fun hang(at: V3, x: Double?) = V3(x ?: at.x, CEILING, at.z * 0.6).let { top -> Gear.path(listOf(at, top), 0.008, Paint.ORANGE) }
        return when (what) {
            "handball" -> listOf(ball(hands, 0.22))
            "handmed" -> listOf(ball(if (abs(grips[0].y - grips[1].y) > 0.1) grips.minBy { it.y } else hands, 0.115))
            "handbosu" -> bosu(hands)
            "handstrap" -> grips.flatMapIndexed { i, g -> hang(g, v.firstOrNull()) + s.arms[i].let { a -> (a.hand cross (V3.Y cross a.hand).or({ V3.Z }, 0.3)).unit }.let { Gear.path(listOf(g - V3.X * 0.06, g + V3.X * 0.06), 0.014, Paint.RUBBER) } }
            "football" -> listOf(ball(feet, 0.22))
            "footbosu" -> bosu(feet)
            "footmed" -> listOf(ball(feet, 0.115))
            "footroll" -> Gear.path(listOf(V3(feet.x, 0.075, -0.3), V3(feet.x, 0.075, 0.3)), 0.075, Paint.BALL)
            "footbox" -> listOf(Part(Shape.Block(0.4, 0.42, 0.7, Paint.PAD), Basis.WORLD, V3(feet.x, 0.21, 0.0)))
            "footstrap" -> s.legs.filter { it.ankle.y > 0.25 || v.isEmpty() }.flatMap { l -> hang(l.ankle + l.toe * 0.05, v.firstOrNull()) + loop(l) }
            "footdisc" -> s.legs.filter { it.ankle.y < 0.2 }.flatMap { disc(it.ankle + it.toe * 0.06) }
            "handdisc" -> s.arms.filter { it.wrist.y < 0.2 }.flatMap { disc(it.wrist + it.hand * 0.08) }
            "bandbar" -> middle { it.knee + (it.ankle - it.knee) * 0.15 }.let { k -> listOf(-0.07, 0.07).flatMap { z -> band(V3(0.0, 2.16, z * 0.4), k + V3(0.03, -0.05, z * 2)) } + band(k + V3(0.03, -0.05, -0.14), k + V3(0.03, -0.05, 0.14)) }
            "ankleband" -> band(s.legs[0].ankle + V3(0.03, 0.03, -0.03), s.legs[1].ankle + V3(0.03, 0.03, 0.03))
            "backband" -> s.chest.let { c -> band(grips[0], s.arms[0].shoulder - c.f * 0.1, s.neck - c.u * 0.1 - c.f * 0.13, s.arms[1].shoulder - c.f * 0.1, grips[1]) }
            "soleband" -> s.legs.maxBy { it.ankle.y }.let { l -> (l.ankle - l.knee).off(l.toe).unit.let { l.ankle + l.toe * 0.08 + it * 0.09 } }.let { band(grips[0], it, grips[1]) }
            "neckband" -> s.legs.flatMapIndexed { i, l -> band(s.neck - s.chest.f * 0.07 + s.chest.r * (Skeleton.SIDES[i].second * 0.08), s.arms[i].shoulder + s.chest.f * 0.08 - s.chest.r * (Skeleton.SIDES[i].second * 0.05), V3(l.ankle.x + 0.05, 0.02, l.ankle.z)) }
            "anklepull" -> band(s.legs[1].ankle + V3(0.0, 0.03, 0.0), V3(v[0], v[1], v[2]))
            "towel" -> grips.map { Part(Shape.Block(0.03, 0.34, 0.09, Paint.BAND), Basis.WORLD, it + V3(0.0, -0.03, 0.0)) }
            "kneeroll" -> middle { it.knee * 0.55 + it.ankle * 0.25 + it.hip * 0.2 }.let { Gear.path(listOf(it - s.pelvis.r * 0.28, it + s.pelvis.r * 0.28), 0.07, Paint.BALL) }
            "kneeball" -> listOf(ball(middle { it.knee }, 0.10, middle { it.knee }.y))
            "ankleball" -> middle { it.ankle + it.toe * 0.04 }.let { listOf(ball(it, v.firstOrNull() ?: 0.10, it.y)) }
            "lumbarball" -> (s.waist - s.chest.f * 0.27).let { listOf(ball(it, 0.16, it.y)) }
            "bellyball" -> listOf(ball(V3(0.10, 0.0, 0.0), 0.22))
            "sled" -> listOf(Part(Shape.Block(0.6, 0.12, 0.6, Paint.IRON), Basis.WORLD, V3(v[0], 0.08, 0.0))) + Gear.path(listOf(V3(v[0], 0.1, 0.0), V3(v[0], 0.5, 0.0)), 0.03, Paint.STEEL)
            else -> null
        }
    }

    private fun ball(at: V3, r: Double, y: Double = r) = Part(Shape.Ball(r), Basis.WORLD, V3(at.x, y, at.z))

    /** Půlkruhový balanční míč: zploštělá koule na desce. */
    private fun bosu(at: V3) = listOf(Part(Shape.Ball(0.27), Basis(V3.X, V3.Y * 0.74, V3.Z), V3(at.x, 0.03, at.z))) + Gear.path(listOf(V3(at.x, 0.0, at.z), V3(at.x, 0.04, at.z)), 0.29, Paint.RUBBER)

    private fun disc(at: V3) = Gear.path(listOf(V3(at.x, 0.002, at.z), V3(at.x, 0.018, at.z)), 0.13, Paint.ORANGE)

    private fun loop(l: Leg) = (l.ankle + l.toe * 0.05).let { at -> (l.ankle - l.knee).unit.let { down -> Gear.path(listOf(at - V3.Z * 0.05, at + down * 0.08, at + V3.Z * 0.05), 0.012, Paint.RUBBER) } }

    /** Střed pod chodidly; když je jedna noha jinde, pod tou, která se opírá. */
    private fun feet(s: Skeleton): V3 {
        val (a, b) = s.legs.map { it.ankle }
        return if (abs(a.y - b.y) > 0.12) (if (a.y < b.y) a else b) else if (abs(a.x - b.x) > 0.15) (if (a.x < b.x) a else b) else (a + b) * 0.5
    }
}
