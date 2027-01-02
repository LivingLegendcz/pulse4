@file:Suppress("MagicNumber") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.tan

/** Pohled na figurínu: odkud, kam a jak blízko. Otočení je ve stupních a jde dokola. */
class Camera(val target: V3, val distance: Double, yaw: Double, tilt: Double = TILT) {
    val back = V3(-sin(rad(yaw)) * cos(rad(tilt)), sin(rad(tilt)), cos(rad(yaw)) * cos(rad(tilt)))
    val eye = target + back * distance
    val right = (-back cross V3.Y).unit
    val up = right cross -back

    /** Matice pohledu a perspektivy po sloupcích. */
    fun matrix(aspect: Double): FloatArray {
        val zoom = 1 / tan(rad(FOV) / 2)
        val depth = (FAR + NEAR) / (NEAR - FAR)
        val rows = listOf(
            row(right, zoom / aspect), row(up, zoom),
            row(back, depth).also { it[3] += 2 * FAR * NEAR / (NEAR - FAR) }, row(back, -1.0),
        )
        return FloatArray(16) { rows[it % 4][it / 4].toFloat() }
    }

    private fun row(axis: V3, k: Double) = doubleArrayOf(axis.x * k, axis.y * k, axis.z * k, -(axis dot eye) * k)

    /** Směr paprsku z oka místem obrazu; [x] a [y] jdou od -1 do 1, y nahoru. */
    fun ray(x: Double, y: Double, aspect: Double): V3 = tan(rad(FOV) / 2).let { (right * (x * it * aspect) + up * (y * it) - back).unit }

    companion object {
        const val FOV = 24.0
        const val TILT = 8.0
        private const val NEAR = 0.3
        private const val FAR = 30.0
    }
}

/** Jeden okamžik ukázky: kosti těla, náčiní a místa, která vrhají stín. */
class Frame(val bones: FloatArray, val parts: List<Part>, val shadows: FloatArray, val palms: List<Palm>, val joints: List<V3>)

/** Přehrává ukázku cviku. Nic nekreslí; jen říká, kde co v daném okamžiku je. */
class FigureScene(val demo: Demo) {
    private val movement = demo.movement
    private val poses = joined(Aids.lifted(movement.poses, demo.aids).map(::seated))
    private val motion = Motion(poses, "loop" in demo.place || "mirror" in demo.place, "slide" in demo.place, if ("close" in demo.place) null else Arcs(poses, demo.load in TWO_HANDED)) { p -> Skeleton.solve(p).let { Gear.ball(it.arms) } }

    /** Jak dlouho trvá jedno opakování; u jediné polohy je to klidné dýchání. */
    val seconds: Double get() = motion.seconds
    val still: Boolean get() = poses.size == 1

    /** [time] v sekundách. */
    fun at(time: Double): Frame = motion.at(time).let { (pose, passed) -> frame(pose, passed) }

    /** Poloha číslo [index] přesně tak, jak je zapsaná. */
    fun pose(index: Int): Frame = frame(poses[index], 0.0)

    private fun frame(pose: Pose, passed: Double): Frame {
        val s = Skeleton.solve(holding(pose))
        val palms = Hands.of(s, demo.load, movement.hold, demo.place)
        val parts = Gear.parts(s, palms, demo.load, demo.place, demo.seat, Moment(passed, if ("b" in pose) pose.point("b") else null))
        val bones = FloatArray(Rig.size * 8).also { Rig.write(s, palms, it) }
        return Frame(bones, parts, shadows(s), palms, listOf(s.head + s.headBasis.u * 0.1, s.neck, s.center + s.pelvis.f * 0.14, s.center - s.pelvis.f * 0.16) + s.arms.flatMap { listOf(it.shoulder, it.elbow, it.wrist + it.hand * 0.1) } + s.legs.flatMap { listOf(it.knee, it.ankle, it.ankle + it.toe * 0.15) })
    }

    /**
     * Když je končetina v jedné poloze zapsaná úhly a v jiné místem, přepíše úhly na místo, jinak by uprostřed pohybu
     * přeskočila. Poloha „na zemi“ dostane skutečnou výšku, aby místa platila ve stejném prostoru.
     */
    private fun joined(poses: List<Pose>): List<Pose> {
        val mixed = PLACED.filter { key -> poses.map { key in it }.distinct().size > 1 }
        val hovering = poses.map { it.get("c", 0.0, Double.NaN)[1].isNaN() }.distinct().size > 1
        if (mixed.isEmpty() && !hovering) return poses
        return poses.map { pose ->
            val s = Skeleton.solve(pose)
            val lift = if (pose.get("c", 0.0, Double.NaN)[1].isNaN()) V3(0.0, s.center.y, 0.0) else V3(0.0, 0.0, 0.0)
            PLACED.fold(pose.with("c", s.center, 1.0)) { p, key ->
                val (side, sign) = Skeleton.SIDES.withIndex().first { it.value.first == key.takeLast(1) }.let { it.index to it.value.second }
                when {
                    key in pose -> p.with(key, pose.point(key, sign) + lift, sign)
                    key !in mixed -> p
                    key[0] == 'h' -> p.with(key, s.arms[side].wrist, sign).with("e" + key[1], -s.arms[side].bend, sign)
                    else -> s.legs[side].let { p.with(key, it.ankle, sign).with("k" + key[1], -it.bend, sign).with("t" + key[1], V3(asin(it.toe.y.coerceIn(-1.0, 1.0)) * 180 / PI, 0.0, 0.0), 1.0) }
                }
            }
        }
    }

    /** Ruce na činku na zádech nebo na závaží u hrudníku, i když je pohyb zapsaný s volnýma rukama. */
    private fun holding(pose: Pose): Pose {
        if (demo.load !in ON_TORSO) return pose
        val s = Skeleton.solve(pose)
        val c = s.chest
        return Skeleton.SIDES.fold(pose.with("c", s.center, 1.0)) { p, (side, sign) ->
            if (demo.load == "goblet" || demo.load == "bearbag") p.with("h$side", s.neck - c.u * 0.16 + c.f * 0.19 + c.r * (sign * 0.05), sign).with("e$side", V3(0.1, -1.0, sign * 0.4), sign)
            else {
                val hand = (c.u - c.f * 0.3).unit
                p.with("h$side", Gear.backBar(s) + c.r * (sign * 0.38) - hand * 0.088 - (c.f + c.u * 0.3).unit * 0.030, sign).with("e$side", c.f * -0.45 - c.u + c.r * (sign * 0.1), sign)
            }
        }
    }

    /** Stejný pohyb vsedě: pánev na sedadle, kolena v pravém úhlu a předklon jen v trupu. */
    private fun seated(pose: Pose): Pose {
        if (demo.seat == Demo.Seat.NONE) return pose
        val (pitch, roll, yaw, twist) = pose.get("r", 0.0, 0.0, 0.0, 0.0).toList()
        val trunk = pose.get("u", 0.0, 0.0, 0.0)
        val drop = V3(pose.get("c", 0.0, STANDING, 0.0).let { if (it[0].isNaN()) 0.0 else it[0] }, pose.get("c", 0.0, STANDING, 0.0)[1].let { if (it.isNaN()) STANDING else it } - SITTING, 0.0)
        val sitting = pose.then("c=0,$SITTING r=0,$roll,$yaw,$twist u=${(pitch + trunk[0]).coerceIn(-15.0, 35.0)},${trunk[1]},${trunk[2]} l=88,8,88,0 t=0")
        return Skeleton.SIDES.fold(sitting) { p, (side, sign) -> if ("h$side" in p) p.with("h$side", p.point("h$side", sign) - drop, sign) else p }
    }

    private fun shadows(s: Skeleton): FloatArray {
        val spots = listOf(s.center to .15, s.waist to .14, s.neck to .1, s.head to .1) + s.arms.flatMap { listOf(it.shoulder to .07, it.elbow to .045, it.wrist to .04) } +
            s.legs.flatMap { listOf((it.hip + it.knee) * 0.5 to .08, it.knee to .07, it.ankle to .07, it.ankle + it.toe * 0.12 to .05) }
        return FloatArray(SHADOWS * 4) { i -> spots.getOrNull(i / 4)?.let { (p, r) -> when (i % 4) { 0 -> p.x; 1 -> p.y; 2 -> p.z; else -> r } }?.toFloat() ?: 0f }
    }

    /** Kamera, do jejíhož záběru se vejde celý pohyb z každé strany. */
    fun camera(yaw: Double, aspect: Double): Camera {
        val (center, radius, tall) = bounds
        return Camera(center, max(tall, radius * hypot(1.0, 1 / (HALF * aspect))), yaw)
    }

    /** Střed pohybu, jeho největší vzdálenost od svislé osy a odstup, při kterém se vejde na výšku. */
    private val bounds: Triple<V3, Double, Double> by lazy {
        val all = (0 until SAMPLES).flatMap { i ->
            at(seconds * i / SAMPLES).let { f ->
                f.joints + (if ("tire" in demo.place) listOf(V3(1.18, 0.1, 0.0)) else emptyList()) + f.parts.filter { it.shape == Shape.Barbell }.flatMap { p -> listOf(-1, 1).flatMap { end -> listOf(-1, 1).map { edge -> p.at + p.basis.r * (end * 0.72) + V3.Y * (edge * 0.12) } } } +
                    f.parts.filter { it.shape is Shape.Ball || demo.load == "jumprope" }.flatMap { listOf(it.at, it.at + V3(0.0, 0.1, 0.0), it.at + V3(0.1, 0.0, 0.1), it.at - V3(0.1, 0.0, 0.1)) }
            }
        }
        val center = V3((all.minOf { it.x } + all.maxOf { it.x }) / 2, (all.minOf { it.y }.coerceAtLeast(0.0) + all.maxOf { it.y }) / 2, (all.minOf { it.z } + all.maxOf { it.z }) / 2)
        fun aside(p: V3) = hypot(p.x - center.x, p.z - center.z)
        Triple(center, max(all.maxOf(::aside) + 0.14, SMALLEST), max(all.maxOf { (abs(it.y - center.y) + 0.15) / HALF + aside(it) * 1.3 }, SMALLEST / HALF))
    }

    companion object {
        const val SHADOWS = 20
        private val TWO_HANDED = setOf("barbell", "pole", "pullbar", "cableone", "kettlebell", "medball", "plate", "sandbag", "hammer", "wheel")
        private val ON_TORSO = setOf("backbar", "goblet", "backpole", "bearbag", "backbag", "neckband")
        private val PLACED = listOf("hL", "hR", "fL", "fR")
        private const val SAMPLES = 24
        private const val SMALLEST = 0.45
        private val HALF = tan(rad(Camera.FOV) / 2)
        private const val STANDING = 0.935
        private const val SITTING = 0.52

        fun mesh(shape: Shape): FloatArray = Gear.mesh(shape)
    }
}
