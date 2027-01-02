@file:Suppress("MagicNumber") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Ruka: rameno, loket, zápěstí, směr ohybu lokte a směr ruky od zápěstí k prstům. */
class Arm(val shoulder: V3, val elbow: V3, val wrist: V3, val bend: V3, val hand: V3) {
    val upper: V3 get() = (elbow - shoulder).unit
    val lower: V3 get() = (wrist - elbow).unit
}

/** Noha: kyčel, koleno, kotník, směr ohybu kolena a směr špičky. */
class Leg(val hip: V3, val knee: V3, val ankle: V3, val bend: V3, val toe: V3)

/** Klouby figuríny v jedné poloze. Strana 0 je levá, 1 pravá. */
class Skeleton private constructor(
    val pelvis: Basis, val chest: Basis, val headBasis: Basis, val center: V3, val arms: List<Arm>, val legs: List<Leg>,
) {
    val waist: V3 = center + pelvis.u * WAIST
    val neck: V3 = waist + chest.u * CHEST
    val head: V3 = neck + headBasis.u * HEAD + headBasis.f * 0.015

    private fun moved(dy: Double): Skeleton {
        val d = V3(0.0, dy, 0.0)
        return Skeleton(
            pelvis, chest, headBasis, center + d,
            arms.map { Arm(it.shoulder + d, it.elbow + d, it.wrist + d, it.bend, it.hand) },
            legs.map { Leg(it.hip + d, it.knee + d, it.ankle + d, it.bend, it.toe) },
        )
    }

    /** Nejnižší místo těla; figurína bez zadané výšky pánve jím stojí na zemi. */
    private fun lowest(): Double = (
        arms.flatMap { listOf(it.wrist.y - 0.03, it.elbow.y - 0.04) } +
            legs.flatMap { listOf(it.ankle.y - 0.075, (it.ankle + it.toe * TOE).y - 0.03, it.knee.y - 0.06) } +
            listOf(center.y - 0.11, neck.y - 0.1, head.y - 0.1)
        ).min()

    companion object {
        private const val UPPER_ARM = 0.265
        private const val FOREARM = 0.265
        private const val THIGH = 0.43
        private const val SHIN = 0.42
        private const val WAIST = 0.17
        private const val CHEST = 0.33
        private const val HEAD = 0.165
        private const val TOE = 0.15
        private const val PALM = 0.19
        val SIDES = listOf("L" to -1.0, "R" to 1.0)

        fun solve(p: Pose): Skeleton {
            val c = p.get("c", 0.0, Double.NaN, 0.0)
            val onGround = c[1].isNaN()
            val (pitch, roll, yaw, turn) = p.get("r", 0.0, 0.0, 0.0, 0.0).toList()
            val pelvis = Basis.WORLD.twist(yaw).pitch(pitch).roll(roll).twist(turn)
            val chest = p.get("u", 0.0, 0.0, 0.0).let { pelvis.pitch(it[0]).roll(it[1]).twist(it[2]) }
            val head = p.get("n", 0.0, 0.0, 0.0).let { chest.pitch(it[0]).roll(it[2]).twist(it[1]) }
            val center = V3(c[0], if (onGround) 0.0 else c[1], c[2])
            val neck = center + pelvis.u * WAIST + chest.u * CHEST
            val s = Skeleton(
                pelvis, chest, head, center,
                SIDES.map { (side, sign) -> arm(p, side, sign, chest, neck, !onGround) },
                SIDES.map { (side, sign) -> leg(p, side, sign, pelvis, center, yaw, !onGround) },
            )
            return if (onGround) s.moved(-s.lowest()) else s
        }

        @Suppress("LongParameterList") // paže potřebuje stranu, hrudník a zem
        private fun arm(p: Pose, side: String, sign: Double, chest: Basis, neck: V3, floor: Boolean): Arm {
            val shrug = p.get("s", 0.0, 0.0)
            val rest = neck + chest.u * (shrug[0] - 0.055) + chest.r * (sign * 0.185) + chest.f * shrug[1]
            fun reach(shoulder: V3) = if ("h$side" in p) {
                bendTo(shoulder, p.point("h$side", sign), UPPER_ARM, FOREARM, p.get("e$side", *Pose.ELBOW).let { V3(it[0], it[1], it[2] * sign) })
            } else {
                swing(chest, sign, p.get("a$side", 0.0, 8.0, 8.0, 0.0), UPPER_ARM, FOREARM, shoulder, forward = true)
            }
            var shoulder = rest
            // Zdvižená paže bere rameno s sebou; dvě kola stačí, aby se poloha ustálila.
            repeat(2) {
                val lift = (((reach(shoulder).first - shoulder).unit dot chest.u) + 0.25).div(1.15).coerceIn(0.0, 1.0)
                shoulder = rest + chest.u * (lift * 0.065) - chest.r * (sign * lift * 0.03)
            }
            val (elbow, wrist, bend) = reach(shoulder).let { if (floor) Floor.above(shoulder, it, 0.045, 0.04, "h$side" in p) else it }
            return Arm(shoulder, elbow, wrist, bend, hand(p, side, chest, (wrist - elbow).unit, wrist).let { if (floor) higher(it, (0.025 - wrist.y) / PALM) else it })
        }

        /** Ruka opřená o zem leží naplocho, jinak pokračuje ve směru předloktí. */
        private fun hand(p: Pose, side: String, chest: Basis, lower: V3, wrist: V3): V3 {
            if ("w" in p) {
                val a = rad(p.get("w", 0.0)[0])
                val up = (chest.r cross lower).let { if (it.y > 0) it.unit else -it.unit }
                return (lower * cos(a) + up * sin(a)).unit
            }
            val ground = if ("h$side" in p) fade(0.18 + p.get("g$side", 0.0)[0] - wrist.y, 0.07) * fade(abs(lower.y) - 0.25, 0.2) else 0.0
            return (lower * (1 - ground) + V3(chest.u.x, 0.0, chest.u.z).or({ V3(chest.f.x, 0.0, chest.f.z) }, 0.35) * ground).unit
        }

        /** Směr [d] zvednutý tak, aby prsty neprošly zemí. */
        private fun higher(d: V3, lowest: Double): V3 {
            if (d.y >= lowest || lowest > 0.9) return d
            return V3(d.x, 0.0, d.z).or({ V3.X }, 1e-4).unit * sqrt(1 - lowest * lowest) + V3.Y * lowest
        }

        /** Plynulý náběh od nuly do jedné na úseku [over]. */
        private fun fade(x: Double, over: Double) = (x / over).coerceIn(0.0, 1.0)

        @Suppress("LongParameterList") // noha potřebuje stranu, pánev a její natočení
        private fun leg(p: Pose, side: String, sign: Double, pelvis: Basis, center: V3, yaw: Double, floor: Boolean): Leg {
            val hip = center + pelvis.r * (sign * 0.095) - pelvis.u * 0.02
            val tilt = rad(p.get("t$side", 0.0)[0])
            if ("f$side" in p) {
                val pole = p.get("k$side", *Pose.KNEE).let { V3(it[0], it[1], it[2] * sign) }
                val out = rad(p.get("o$side", 8.0)[0])
                val forward = V3(cos(rad(yaw)), 0.0, sin(rad(yaw)))
                val level = forward * cos(out) + V3(-forward.z, 0.0, forward.x) * (sign * sin(out))
                val toe = level * cos(tilt) + V3.Y * sin(tilt)
                val at = p.point("f$side", sign).let { if (floor) V3(it.x, max(it.y, heel(toe)), it.z) else it }
                val (knee, ankle, bend) = bendTo(hip, at, THIGH, SHIN, pole).let { if (floor) Floor.above(hip, it, 0.06, 0.0, true) else it }
                return Leg(hip, knee, ankle, bend, toe)
            }
            val angles = p.get("l$side", 0.0, 3.0, 0.0, 0.0)
            fun toe(l: Triple<V3, V3, V3>): V3 {
                val front = (l.first - hip).unit * sin(rad(angles[2])) - l.third * cos(rad(angles[2]))
                return front * cos(tilt) - (l.second - l.first).unit * sin(tilt)
            }
            val free = swing(pelvis, sign, angles, THIGH, SHIN, hip, forward = false)
            val leg = if (floor) Floor.above(hip, free, 0.06, heel(toe(free)), false) else free
            return Leg(hip, leg.first, leg.second, leg.third, toe(leg))
        }

        /** Nejnižší výška kotníku, při které špička [toe] neprojde zemí. */
        private fun heel(toe: V3) = max(0.055, 0.035 - toe.y * TOE)

        /** Dvě kosti z bodu [from] k bodu [to]; kloub mezi nimi se vychýlí k [pole]. Vrací kloub, konec a směr ohybu. */
        @Suppress("LongParameterList")
        private fun bendTo(from: V3, to: V3, a: Double, b: Double, pole: V3): Triple<V3, V3, V3> {
            val axis = (to - from).unit
            val reach = min(max((to - from).length, abs(a - b) + 0.01), a + b - 0.002)
            val along = (a * a - b * b + reach * reach) / (2 * reach)
            val side = pole.off(axis).or({ V3.Y.off(axis) }, 1e-3)
            return Triple(from + axis * along + side * sqrt(max(a * a - along * along, 0.0)), from + axis * reach, -side)
        }

        /** Dvě kosti podle úhlů: dopředu, do strany, ohyb a vytočení. */
        @Suppress("LongParameterList")
        private fun swing(body: Basis, sign: Double, angles: DoubleArray, a: Double, b: Double, from: V3, forward: Boolean): Triple<V3, V3, V3> {
            val (flex, side, bend, turn) = angles.map(::rad)
            val out = body.r * sign
            val down = body.f * (sin(flex) * cos(side)) + out * sin(side) - body.u * (cos(flex) * cos(side))
            val ahead = body.f * cos(flex) + body.u * sin(flex)
            val away = -body.f * (sin(flex) * sin(side)) + out * cos(side) + body.u * (cos(flex) * sin(side))
            val hinge = (if (forward) ahead else -ahead) * cos(turn) + away * sin(turn)
            val joint = from + down * a
            return Triple(joint, joint + (down * cos(bend) + hinge * sin(bend)) * b, hinge)
        }
    }
}

/** Drží ruce a nohy nad zemí. */
private object Floor {
    /**
     * Zvedne loket nebo koleno a konec končetiny nad zem. Opřená ([held]) ruka nebo noha zůstane, kde je, a kloub se
     * kolem ní jen pootočí; volná končetina se o zem opře a leží na ní.
     */
    fun above(from: V3, limb: Triple<V3, V3, V3>, joint: Double, end: Double, held: Boolean): Triple<V3, V3, V3> {
        val (middle, tip, bend) = limb
        if (held) return if (middle.y < joint) turned(from, limb, joint) else limb
        val m = laid(from, middle, joint)
        val t = laid(m, tip + (m - middle), end)
        return if (m === middle && t.y == tip.y) limb else Triple(m, t, bend.off((m - from).unit).or({ bend }, 1e-3).unit)
    }

    /** Kloub pootočený kolem spojnice konců končetiny do výšky [joint]. */
    private fun turned(from: V3, limb: Triple<V3, V3, V3>, joint: Double): Triple<V3, V3, V3> {
        val (middle, tip) = limb
        val axis = (tip - from).unit
        val center = from + axis * ((middle - from) dot axis)
        val out = middle - center
        val up = V3.Y.off(axis)
        if (out.length < 1e-3 || up.length < 1e-3) return limb
        val rise = ((joint - center.y) / (out.length * up.length)).coerceIn(-1.0, 1.0)
        val aside = (out - up.unit * (out dot up.unit)).or({ axis cross up.unit }, 1e-4).unit
        val side = up.unit * rise + aside * sqrt(1 - rise * rise)
        return Triple(center + side * out.length, tip, -side)
    }

    /** Konec kosti [b] zvednutý nad [lowest] tak, aby kost z [a] zůstala stejně dlouhá. */
    private fun laid(a: V3, b: V3, lowest: Double): V3 {
        val length = (b - a).length
        val drop = lowest - a.y
        if (b.y >= lowest || -drop > length) return b
        return a + V3(b.x - a.x, 0.0, b.z - a.z).or({ V3.X }, 1e-4).unit * sqrt(max(length * length - drop * drop, 0.0)) + V3.Y * drop
    }
}
