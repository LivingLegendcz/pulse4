@file:Suppress("MagicNumber", "TooManyFunctions") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/** Tvar náčiní; stejný tvar se do grafického čipu nahraje jednou a potom se jen posouvá. */
sealed interface Shape {
    data object Barbell : Shape
    data object Dumbbell : Shape
    data object Kettlebell : Shape
    data object Disc : Shape
    data object AbWheel : Shape

    /** Válec délky 1 podél osy u, protahuje se na potřebnou délku. */
    data class Tube(val radius: Double, val paint: Paint) : Shape
    data class Ball(val radius: Double) : Shape
    data class Ring(val radius: Double, val thick: Double, val paint: Paint) : Shape
    data class Block(val x: Double, val y: Double, val z: Double, val paint: Paint) : Shape
}

/** Barva a lesk povrchu náčiní. */
enum class Paint(val r: Float, val g: Float, val b: Float, val gloss: Float) {
    STEEL(.20f, .215f, .24f, .9f), IRON(.085f, .10f, .115f, .35f), ORANGE(.95f, .33f, .04f, .5f),
    PAD(.095f, .115f, .15f, .25f), WALL(.06f, .08f, .115f, .1f), RUBBER(.05f, .055f, .065f, .2f), BAND(.95f, .33f, .04f, .3f), BALL(.06f, .30f, .32f, .5f),
}

/** Tvar na svém místě; [basis] smí být i protažená. */
class Part(val shape: Shape, val basis: Basis, val at: V3) {
    /** Matice 4×4 po sloupcích. */
    fun matrix() = doubleArrayOf(basis.f.x, basis.f.y, basis.f.z, .0, basis.u.x, basis.u.y, basis.u.z, .0, basis.r.x, basis.r.y, basis.r.z, .0, at.x, at.y, at.z, 1.0).let { m -> FloatArray(16) { m[it].toFloat() } }
}

/** Jaká část opakování uplynula a kde je míč, když ho ruce nedrží. */
internal class Moment(val passed: Double, val ball: V3?)

/** Co má figurína v rukou a co stojí kolem ní. */
internal object Gear {
    private const val PLATE_AT = 0.585

    fun parts(s: Skeleton, palms: List<Palm>, load: String, place: Map<String, List<Double>>, seat: Demo.Seat, now: Moment): List<Part> {
        val grips = s.arms.mapIndexed { i, a -> a.grip(palms[i]) }
        return held(s, palms, load, place, now) + place.filter { (what, _) -> seat == Demo.Seat.NONE || what != "box" }.flatMap { (what, v) -> Aids.parts(what, v, s, grips) ?: around(what, v, s, now.passed) } + seat(seat, s, "seatball" in place) +
            if ("cable" in place) cables(grips, load, place.getValue("cable"), "elastic" in place) else emptyList()
    }

    /** Střed míče, který ruce drží mezi dlaněmi. */
    fun ball(arms: List<Arm>): V3 = (arms[0].wrist + arms[1].wrist) * 0.5 + (arms[0].hand + arms[1].hand) * 0.045

    /** Kde leží činka na zádech. */
    fun backBar(s: Skeleton): V3 = s.neck - s.chest.f * 0.095 - s.chest.u * 0.045

    @Suppress("CyclomaticComplexMethod") // jeden řádek na každý druh náčiní
    private fun held(s: Skeleton, palms: List<Palm>, load: String, place: Map<String, List<Double>>, now: Moment): List<Part> {
        val grips = s.arms.mapIndexed { i, a -> a.grip(palms[i]) }
        val middle = (grips[0] + grips[1]) * 0.5
        val apart = (grips[1] - grips[0]).or({ s.chest.r }, 0.05)
        fun across(shape: Shape, at: V3, axis: V3) = listOf(Part(shape, Basis.along(V3.Y.off(axis).or({ V3.X.off(axis) }, 0.2), V3.X).let { Basis(axis cross it.u.off(axis).unit, it.u.off(axis).unit, axis).right() }, at))
        fun both(make: (Int) -> List<Part>) = (if (load.endsWith("R")) listOf(1) else listOf(0, 1)).flatMap(make)
        return when (load.removeSuffix("R")) {
            "barbell" -> across(Shape.Barbell, middle, apart)
            "backbar" -> across(Shape.Barbell, backBar(s), s.chest.r)
            "hipbar" -> across(Shape.Barbell, s.center + s.pelvis.f * 0.135, s.pelvis.r)
            "backpole" -> tube(backBar(s) - s.chest.r * 0.75, backBar(s) + s.chest.r * 0.75, 0.014, Paint.STEEL)
            "pole" -> tube(middle - apart * 0.75, middle + apart * 0.75, 0.014, Paint.STEEL)
            "sandbag" -> tube(middle - s.chest.r * 0.33, middle + s.chest.r * 0.33, 0.095, Paint.RUBBER)
            "backbag" -> tube(backBar(s) - s.chest.r * 0.4, backBar(s) + s.chest.r * 0.4, 0.085, Paint.RUBBER)
            "bearbag" -> (s.neck - s.chest.u * 0.2 + s.chest.f * 0.21).let { tube(it - s.chest.u * 0.28, it + s.chest.u * 0.28, 0.1, Paint.RUBBER) }
            "pullbar" -> tube(grips[0] - apart * 0.1, grips[1] + apart * 0.1, 0.014, Paint.STEEL)
            "dumbbell" -> both { across(Shape.Dumbbell, grips[it], rod(s.arms[it], palms[it])) }
            "kettle2", "kettle" -> both { kettle(grips[it], rod(s.arms[it], palms[it]), s.arms[it].hand) }
            "kettlebell" -> kettle(middle, apart, (s.arms[0].hand + s.arms[1].hand).unit)
            "goblet" -> kettle(middle + s.chest.u * 0.02, s.chest.r, -s.chest.u)
            "medball" -> listOf(Part(Shape.Ball(0.115), Basis.WORLD, now.ball ?: ball(s.arms)))
            "plate" -> across(Shape.Disc, middle, s.chest.f)
            "cables" -> both { i -> rod(s.arms[i], palms[i]).let { tube(grips[i] - it * 0.06, grips[i] + it * 0.06, 0.014, Paint.STEEL) } }
            "cableone" -> tube(middle - apart * 0.12, middle + apart * 0.12, 0.014, Paint.STEEL)
            "handband" -> tube(grips[0], grips[1], 0.006, Paint.BAND)
            "band" -> both { i -> tube(grips[i], s.legs[i].ankle.let { V3(it.x + 0.04, min(0.03, it.y), it.z) }, 0.006, Paint.BAND) }
            "neckband" -> Aids.parts(load, emptyList(), s, grips).orEmpty()
            "poles" -> grips.flatMap { g -> V3(-0.35, -1.0, 0.0).unit.let { d -> tube(g - d * 0.08, g + d * (g.y / -d.y), 0.008, Paint.STEEL) } }
            "ropes" -> grips.flatMapIndexed { i, g -> rope(g, Skeleton.SIDES[i].second) }
            "jumprope" -> skippingRope(grips[0], grips[1], place.getValue("turns"), now.passed)
            "hammer" -> hammer(s, grips)
            "wheel" -> V3(middle.x, 0.09, middle.z).let { at -> across(Shape.AbWheel, at, V3.Z) + tube(V3(at.x, 0.09, grips[0].z - 0.04), V3(at.x, 0.09, grips[1].z + 0.04), 0.013, Paint.STEEL) }
            else -> emptyList()
        }
    }

    /** Osa držadla, když ruka drží něco sama. */
    private fun rod(a: Arm, p: Palm) = (p.normal cross a.hand).unit

    private fun Basis.right() = Basis(u cross r, u, r)

    private fun kettle(grip: V3, handle: V3, down: V3): List<Part> {
        val up = (-down).off(handle).or({ V3.Y.off(handle) }, 0.1)
        return listOf(Part(Shape.Kettlebell, Basis(up cross handle, up, handle), grip))
    }

    private fun tube(a: V3, b: V3, radius: Double, paint: Paint): List<Part> {
        val along = b - a
        val side = Basis.along(along, if (abs(along.unit.x) < 0.9) V3.X else V3.Z)
        return listOf(Part(Shape.Tube(radius, paint), Basis(side.f, along, side.r), a))
    }

    fun path(points: List<V3>, radius: Double, paint: Paint) = points.zipWithNext { a, b -> tube(a, b, radius, paint) }.flatten()

    /** Lano se vlní od ruky k místu, kde je upevněné; vlna se hýbe s výškou ruky. */
    private fun rope(from: V3, sign: Double) = path(
        listOf(from) + (1..14).map { i ->
            val t = i / 14.0
            V3(from.x + t * 1.25, max(0.025, from.y * (1 - t).pow(1.5) + 0.09 * sin(i * 0.9 + from.y * 9) * (1 - t)), from.z + (sign * 0.05 - from.z) * t)
        },
        0.018, Paint.RUBBER,
    )

    /**
     * Švihadlo obíhá kolem rukou: přes hlavu dopředu a pod nohama dozadu. [turns] je počet otáček za opakování, kdy je
     * tělo nejvýš, a o kolik se lano ve vzduchu zrychlí, aby při víc otáčkách pokaždé prošlo pod nohama. Takové lano za
     * sebou nechává stopu a žetony na zemi počítají, kolikrát už v tomhle skoku prošlo.
     */
    private fun skippingRope(a: V3, b: V3, turns: List<Double>, passed: Double): List<Part> {
        fun angle(at: Double) = (at - turns[1]).let { u -> PI * (if (turns[2] == 0.0) 1.0 else turns[0]) + 2 * PI * turns[0] * u + turns[2] * sin(2 * PI * u) }
        val wide = if (a.z < 0) -0.12 else 0.12
        fun rope(angle: Double, radius: Double) = path(
            (0..18).map { i ->
                val t = i / 18.0
                val out = sin(PI * t).pow(0.6) * 1.14
                (a + (b - a) * t).let { V3(it.x + sin(angle) * out, max(0.012, it.y + cos(angle) * out), it.z + wide * sin(2 * PI * t)) }
            },
            radius, Paint.BAND,
        )
        val now = angle(passed)
        if (turns[2] == 0.0) return rope(now, 0.008)
        val under = ((now + PI) / (2 * PI)).toInt()
        val tokens = (0 until turns[0].toInt()).flatMap { i ->
            V3(0.62, 0.0, (i - (turns[0] - 1) / 2) * 0.24).let { at -> tube(at, at + V3.Y * 0.03, 0.09, if (i < under) Paint.ORANGE else Paint.STEEL) }
        }
        return (0..3).flatMap { rope(now - it * 0.16, 0.009 - it * 0.002) } + tokens
    }

    private fun hammer(s: Skeleton, grips: List<V3>): List<Part> {
        val reach = (s.arms[0].lower + s.arms[1].lower).unit
        val shaft = (reach + (s.chest.r cross reach) * -0.5).unit
        val middle = (grips[0] + grips[1]) * 0.5
        val end = middle + shaft * 0.45
        val head = (s.chest.r cross shaft).unit * 0.1
        return tube(middle - shaft * 0.15, end, 0.016, Paint.ORANGE) + tube(end - head, end + head, 0.045, Paint.IRON)
    }

    @Suppress("CyclomaticComplexMethod") // tabulka: jedna věc na řádek
    private fun around(what: String, v: List<Double>, s: Skeleton, passed: Double): List<Part> = when (what) {
        "box" -> listOf(Part(Shape.Block(v[3], v[4], v[5], Paint.PAD), Basis.WORLD, V3(v[0], v[1], v[2])))
        "incline" -> slope(V3(0.0, 0.43, 0.0), V3(0.56, 0.87, 0.0)) + tube(V3(0.28, 0.0, 0.0), V3(0.28, 0.6, 0.0), 0.04, Paint.STEEL)
        "slope" -> slope(V3(v[0], v[1], 0.0), V3(v[2], v[3], 0.0))
        "wall" -> v.getOrElse(1) { 2.0 }.let { tall -> listOf(Part(Shape.Block(0.03, tall, 1.3, Paint.WALL), Basis.WORLD, V3(v[0] + if (v[0] < 0) -0.015 else 0.015, tall / 2, 0.0))) }
        "sidewall" -> listOf(Part(Shape.Block(1.3, 2.0, 0.03, Paint.WALL), Basis.WORLD, V3(0.0, 1.0, v[0] - 0.015)))
        "floorbar" -> listOf(Part(Shape.Barbell, Basis(V3.Z, V3.Y, -V3.X), V3(v[0], 0.20, 0.0)))
        "track" -> track(v[0] * passed)
        "stairs" -> stairs(passed)
        "ball" -> listOf(Part(Shape.Ball(v[3]), Basis.WORLD, V3(v[0], v[1], v[2])))
        "roll" -> tube(V3(v[0], v[1], -0.28), V3(v[0], v[1], 0.28), v[3], Paint.BALL)
        "bar" -> tube(V3(v[0], v[1], -0.65), V3(v[0], v[1], 0.65), 0.015, Paint.STEEL)
        "rails" -> listOf(-0.27, 0.27).flatMap { z -> tube(V3(-0.4, v[0], z), V3(0.4, v[0], z), 0.017, Paint.STEEL) + listOf(-0.4, 0.4).flatMap { x -> tube(V3(x, 0.0, z), V3(x, v[0], z), 0.015, Paint.STEEL) } }
        "rope" -> tube(V3(v[0], 0.0, 0.0), V3(v[0], 2.45, 0.0), 0.016, Paint.PAD)
        "band" -> tube(s.legs[0].knee + V3(0.05, -0.06, -0.03), s.legs[1].knee + V3(0.05, -0.06, 0.03), 0.008, Paint.BAND)
        "plate" -> footPlate(s)
        "tire" -> tire(s)
        "bike" -> bike(s)
        else -> emptyList()
    }

    /** Značky na zemi, které ubíhají pod nohama, aby bylo vidět, že se jde nebo běží dopředu. */
    private fun track(gone: Double): List<Part> = (-2..2).flatMap { i ->
        val x = (i * 0.45 - gone).let { (it + 1.125).mod(2.25) - 1.125 }
        val half = 0.38 * min(1.0, (1.125 - abs(x)) * 4)
        tube(V3(x, 0.002, -half), V3(x, 0.002, half), 0.007, Paint.PAD)
    }

    /** Schody, které jedou dolů proti noze, takže figurína stoupá na místě. */
    private fun stairs(passed: Double): List<Part> = (-2..4).mapNotNull { k ->
        val along = k - 2 * passed
        val top = 0.25 + 0.17 * along
        if (top <= 0.01) null else Part(Shape.Block(0.28, 1.0, 0.7, Paint.PAD), Basis(V3.X, V3.Y * top, V3.Z), V3(0.25 + 0.28 * along, top / 2, 0.0))
    }

    private fun slope(a: V3, b: V3): List<Part> {
        val along = (b - a).unit
        val up = V3(-along.y, along.x, 0.0).let { if (it.y > 0) it else -it }
        return listOf(Part(Shape.Block((b - a).length + 0.06, 0.07, 0.32, Paint.PAD), Basis(up cross V3.Z, up, V3.Z), (a + b) * 0.5 - up * 0.035))
    }

    /** Deska, do které tlačí obě chodidla. */
    private fun footPlate(s: Skeleton): List<Part> {
        val toe = (s.legs[0].toe + s.legs[1].toe).unit
        val out = (s.legs[1].ankle - s.legs[1].knee).off(toe).unit
        val at = (s.legs[0].ankle + s.legs[1].ankle) * 0.5 + toe * 0.05 + out * 0.10
        return listOf(Part(Shape.Block(0.42, 0.04, 0.6, Paint.IRON), Basis(toe, out, toe cross out), at))
    }

    private fun tire(s: Skeleton): List<Part> {
        val lift = ((s.arms[0].wrist.y - 0.2) / 0.92).coerceIn(0.0, 1.0)
        val axis = V3(lift, sqrt(1 - lift * lift), 0.0)
        return listOf(Part(Shape.Ring(0.34, 0.12, Paint.RUBBER), Basis(axis cross V3.Z, axis, V3.Z), V3(1.18 - 0.46 * axis.y, 0.12 + 0.46 * lift, 0.0)))
    }

    private fun bike(s: Skeleton): List<Part> {
        fun bar(x: Double, y: Double, x2: Double, y2: Double, r: Double = 0.014) = tube(V3(x, y, 0.0), V3(x2, y2, 0.0), r, Paint.ORANGE)
        val wheels = listOf(-0.52, 0.62).map { Part(Shape.Ring(0.30, 0.018, Paint.RUBBER), Basis(V3.X, V3.Z, -V3.Y), V3(it, 0.32, 0.0)) }
        val cranks = s.legs.flatMapIndexed { i, l ->
            val z = Skeleton.SIDES[i].second * 0.07
            val pedal = V3(l.ankle.x + l.toe.x * 0.1, l.ankle.y - 0.09, z)
            tube(V3(0.09, 0.33, z), pedal, 0.01, Paint.STEEL) + tube(pedal, V3(pedal.x, pedal.y, z * 2), 0.014, Paint.STEEL)
        }
        return wheels + cranks + bar(-0.52, 0.32, 0.09, 0.33) + bar(0.09, 0.33, -0.12, 0.90) + bar(-0.10, 0.84, 0.46, 0.86) + bar(0.09, 0.33, 0.46, 0.80) +
            bar(0.62, 0.32, 0.44, 1.02) + tube(V3(0.44, 1.04, -0.26), V3(0.44, 1.04, 0.26), 0.014, Paint.STEEL) + tube(V3(-0.24, 0.915, 0.0), V3(0.0, 0.915, 0.0), 0.035, Paint.PAD)
    }

    /** Lanko nebo guma od ruky ke kladce. */
    private fun cables(grips: List<V3>, load: String, v: List<Double>, elastic: Boolean): List<Part> {
        val one = load == "pullbar" || load == "cableone"
        val ends = if (one) listOf((grips[0] + grips[1]) * 0.5 to V3(v[0], v[1], if (load == "pullbar") 0.0 else v[2])) else grips.mapIndexed { i, g -> g to V3(v[0], v[1], v[2] * Skeleton.SIDES[i].second) }.drop(if (load.endsWith("R")) 1 else 0)
        // Guma je upevněná ke sloupku, kladka nemá za čím stát.
        if (elastic) return ends.flatMap { (g, post) -> tube(g, post, 0.007, Paint.BAND) + if (post.y > 2.2) emptyList() else tube(V3(post.x, 0.0, post.z), V3(post.x, post.y + 0.1, post.z), 0.02, Paint.STEEL) }
        return ends.flatMap { (g, pulley) -> tube(g, pulley, 0.004, Paint.STEEL) + listOf(Part(Shape.Ring(0.03, 0.012, Paint.ORANGE), Basis(V3.X, V3.Z, -V3.Y), pulley)) }
    }

    private fun seat(seat: Demo.Seat, s: Skeleton, ball: Boolean): List<Part> {
        val top = s.center.y - 0.105
        val x = s.center.x
        fun block(w: Double, h: Double, d: Double, at: V3) = Part(Shape.Block(w, h, d, Paint.PAD), Basis.WORLD, at)
        return when (seat) {
            Demo.Seat.NONE -> emptyList()
            Demo.Seat.BENCH -> if (ball) listOf(Part(Shape.Ball(top / 2), Basis.WORLD, V3(x, top / 2, 0.0))) else listOf(block(0.42, top, 0.42, V3(x + 0.05, top / 2, 0.0)))
            Demo.Seat.WHEELCHAIR -> listOf(
                block(0.44, 0.06, 0.40, V3(x + 0.07, top - 0.03, 0.0)), block(0.04, 0.40, 0.40, V3(x - 0.17, top + 0.20, 0.0)),
                block(0.20, 0.02, 0.34, V3(s.legs[1].ankle.x + 0.05, 0.03, 0.0)),
            ) + listOf(-1.0, 1.0).flatMap { z ->
                listOf(
                    Part(Shape.Ring(0.28, 0.018, Paint.RUBBER), Basis(V3.X, V3.Z, -V3.Y), V3(x - 0.04, 0.30, z * 0.27)),
                    Part(Shape.Ring(0.055, 0.02, Paint.RUBBER), Basis(V3.X, V3.Z, -V3.Y), V3(x + 0.34, 0.075, z * 0.19)),
                ) + tube(V3(x - 0.04, 0.30, z * 0.20), V3(x - 0.04, 0.30, z * 0.29), 0.02, Paint.ORANGE) +
                    tube(V3(x + 0.30, top - 0.05, z * 0.19), V3(x + 0.34, 0.10, z * 0.19), 0.012, Paint.STEEL)
            }
        }
    }

    /** Trojúhelníky tvaru: poloha, normála, barva a lesk (10 čísel na vrchol). */
    fun mesh(shape: Shape): FloatArray = Lathe().apply {
        when (shape) {
            Shape.Barbell -> barbell(0.86, PLATE_AT, 0.20, 0.05)
            Shape.Dumbbell -> dumbbell()
            Shape.Kettlebell -> kettlebell()
            Shape.Disc -> plate(0.0, 0.17, 0.045, 1.0)
            Shape.AbWheel -> spin(Paint.RUBBER, -0.03 to 0.0, -0.03 to 0.08, -0.02 to 0.09, 0.02 to 0.09, 0.03 to 0.08, 0.03 to 0.0)
            is Shape.Tube -> spin(shape.paint, 0.0 to 0.0, 0.0 to shape.radius, 1.0 to shape.radius, 1.0 to 0.0, upright = true, segments = 12)
            is Shape.Ball -> spin(Paint.BALL, *arc(shape.radius, 20), smooth = true, segments = 32)
            is Shape.Ring -> ring(shape)
            is Shape.Block -> block(shape)
        }
    }.triangles()
}

/** Skládá tvary otáčením obrysu kolem osy. */
private class Lathe {
    private var data = FloatArray(4096)
    private var used = 0

    fun triangles(): FloatArray = data.copyOf(used)

    private fun put(p: V3, n: V3, c: Paint) {
        if (used + 10 > data.size) data = data.copyOf(data.size * 2)
        floatArrayOf(p.x.toFloat(), p.y.toFloat(), p.z.toFloat(), n.x.toFloat(), n.y.toFloat(), n.z.toFloat(), c.r, c.g, c.b, c.gloss).copyInto(data, used)
        used += 10
    }

    /** Čtyřúhelník a, b (u sebe) a c, d naproti. */
    private fun quad(p: List<V3>, n: List<V3>, c: Paint) = listOf(0, 1, 2, 2, 1, 3).forEach { put(p[it], n[it], c) }

    fun arc(r: Double, steps: Int) = Array(steps + 1) { i -> (-cos(PI * i / steps) * r) to (sin(PI * i / steps) * r) }

    /** [outline] jsou dvojice (poloha na ose, vzdálenost od osy); osa je r, u svislých tvarů u. */
    fun spin(c: Paint, vararg outline: Pair<Double, Double>, upright: Boolean = false, smooth: Boolean = false, segments: Int = 48, shift: V3 = V3(0.0, 0.0, 0.0)) {
        fun point(along: Double, out: Double, a: Int): V3 = (2 * PI * a / segments).let { if (upright) V3(sin(it) * out, along, cos(it) * out) else V3(cos(it) * out, sin(it) * out, along) }
        for ((from, to) in outline.toList().zipWithNext()) {
            val (x0, r0) = from
            val (x1, r1) = to
            val l = hypot(x1 - x0, r1 - r0)
            if (l > 1e-9) repeat(segments) { i ->
                val corners = listOf(point(x0, r0, i), point(x1, r1, i), point(x0, r0, i + 1), point(x1, r1, i + 1))
                val normals = if (smooth) corners.map { it.unit } else listOf(i, i, i + 1, i + 1).map { point(-(r1 - r0) / l, (x1 - x0) / l, it) }
                quad(corners.map { it + shift }, normals, c)
            }
        }
    }

    /** Kotouč s okrajem, prohlubní a oranžovým proužkem; [side] je strana činky. */
    fun plate(at: Double, r: Double, width: Double, side: Double) {
        val h = width / 2
        fun p(x: Double, k: Double) = (at + x * h) * side to r * k
        spin(
            Paint.IRON, p(-1.0, 0.0), p(-1.0, 0.16), p(-.55, .17), p(-.55, .34), p(-.75, .36), p(-.45, .38), p(-.45, .84), p(-1.0, .88), p(-1.0, .96), p(-.8, 1.0),
            p(.8, 1.0), p(1.0, .96), p(1.0, .88), p(.45, .84), p(.45, .38), p(.75, .36), p(.55, .34), p(.55, .17), p(1.0, .16), p(1.0, 0.0), segments = 56,
        )
        spin(Paint.ORANGE, p(-.1, 1.004), p(.14, 1.004), segments = 56)
    }

    fun barbell(half: Double, plates: Double, radius: Double, width: Double) {
        spin(Paint.STEEL, -half to 0.0, -half to 0.0125, half to 0.0125, half to 0.0, segments = 16)
        for (side in listOf(-1.0, 1.0)) {
            fun p(x: Double, r: Double) = x * side to r
            spin(Paint.STEEL, p(plates - .05, .0), p(plates - .05, .027), p(plates - .035, .027), p(plates - .035, .018), p(half, .018), p(half, .010), p(half - .02, .009), p(half - .02, .0), segments = 20)
            plate(plates, radius, width, side)
            val lock = plates + width / 2
            spin(Paint.ORANGE, p(lock, .018), p(lock, .040), p(lock + .01, .042), p(lock + .03, .042), p(lock + .036, .034), p(lock + .036, .018), segments = 8)
        }
    }

    fun dumbbell() {
        spin(Paint.STEEL, -0.08 to 0.014, 0.08 to 0.014, segments = 14)
        for (side in listOf(-1.0, 1.0)) {
            fun p(x: Double, r: Double) = x * side to r
            spin(Paint.IRON, p(.062, .0), p(.062, .042), p(.070, .052), p(.125, .052), p(.135, .042), p(.135, .0), segments = 6)
            spin(Paint.ORANGE, p(.1355, .0), p(.1355, .022), segments = 20)
        }
    }

    /** Držadlo je v počátku, koule visí pod ním. */
    fun kettlebell() {
        val under = V3(0.0, -0.135, 0.0)
        spin(Paint.IRON, *arc(0.088, 20), smooth = true, segments = 32, shift = under)
        spin(Paint.ORANGE, -0.012 to 0.0892, 0.012 to 0.0892, segments = 32, shift = under)
        bent(List(13) { i -> (PI * i / 12).let { V3(0.0, -0.062 + 0.064 * sin(it).pow(0.5), -cos(it) * 0.062) } }, 0.013, Paint.STEEL)
    }

    /** Trubka vedená body; pro držadlo, které není kulaté. */
    private fun bent(points: List<V3>, r: Double, c: Paint) = points.zipWithNext { a, b ->
        val b1 = Basis.along(b - a, V3.X)
        repeat(12) { i ->
            val n = listOf(i, i, i + 1, i + 1).map { k -> (PI * k / 6).let { b1.f * cos(it) + b1.r * sin(it) } }
            quad(listOf(a + n[0] * r, b + n[1] * r, a + n[2] * r, b + n[3] * r), n, c)
        }
    }

    /** Obruč kolem osy u. */
    fun ring(s: Shape.Ring) {
        val around = 44
        fun p(i: Int, j: Int): Pair<V3, V3> {
            val a = 2 * PI * i / around
            val b = 2 * PI * j / 12
            val out = V3(cos(a), 0.0, sin(a))
            val n = out * cos(b) + V3.Y * sin(b)
            return out * s.radius + n * s.thick to n
        }
        for (i in 0 until around) for (j in 0 until 12) listOf(p(i, j), p(i + 1, j), p(i, j + 1), p(i + 1, j + 1)).let { q -> quad(q.map { it.first }, q.map { it.second }, s.paint) }
    }

    /** Kvádr se zkosenými hranami, které chytají světlo. */
    fun block(s: Shape.Block) {
        val half = listOf(s.x / 2, s.y / 2, s.z / 2)
        val bevel = min(0.014, half.min() * 0.6)
        val axes = listOf(V3.X, V3.Y, V3.Z)
        for (a in 0..2) for (side in listOf(-1.0, 1.0)) {
            val b = (a + 1) % 3
            val c = (a + 2) % 3
            val out = axes[a] * side
            fun at(i: Int, j: Int, drop: Boolean) = out * (half[a] - if (drop) bevel else 0.0) + axes[b] * (i * (half[b] - if (drop) 0.0 else bevel)) + axes[c] * (j * (half[c] - if (drop) 0.0 else bevel))
            quad(listOf(at(-1, -1, false), at(1, -1, false), at(-1, 1, false), at(1, 1, false)), List(4) { out }, s.paint)
            // Zkosení: od okraje plochy k hranám sousedních stěn.
            for ((e1, e2) in listOf((-1 to -1) to (1 to -1), (1 to -1) to (1 to 1), (1 to 1) to (-1 to 1), (-1 to 1) to (-1 to -1))) {
                val edge = (axes[b] * ((e1.first + e2.first) / 2.0) + axes[c] * ((e1.second + e2.second) / 2.0) + out).unit
                quad(listOf(at(e1.first, e1.second, false), at(e2.first, e2.second, false), at(e1.first, e1.second, true), at(e2.first, e2.second, true)), List(4) { edge }, s.paint)
            }
        }
    }
}
