@file:Suppress("MagicNumber") // míry těla a náčiní v metrech a stupních

package app.pulse4.figure

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin

/** Natočení dlaně a sevření prstů (0 otevřená ruka, 1 pěst kolem tyče). */
class Palm(val normal: V3, val closed: Float)

/** Natočení předloktí, když je zápěstí vytočené stejně jako loket. */
internal fun Arm.forearm(): Basis {
    val hinge = Basis.along(-upper, bend).r
    return Basis.along(-lower, -lower cross hinge)
}

/** Místo v dlani, kterým prochází držená tyč. */
internal fun Arm.grip(palm: Palm) = wrist + hand * 0.088 + palm.normal * 0.030

/**
 * Kam míří dlaně. Kosti paže to neříkají, proto se dlaň odvodí z toho, co ruka dělá: leží na zemi, drží tyč napříč,
 * svírá míč, nebo je volná. Předloktí se přitom vytočí jen tak, jak to lidská ruka umí.
 */
internal object Hands {
    private const val RELAXED = 0.3f
    private val ACROSS = setOf("barbell", "backbar", "backpole", "pullbar", "hipbar", "wheel", "kettlebell", "cableone", "sandbag", "backbag")
    private val EMPTY = setOf("", "none")
    private val HUGGED = setOf("medball", "goblet", "plate", "bearbag")

    @Suppress("CyclomaticComplexMethod") // rozhodnutí jdou za sebou od nejjistějšího
    fun of(s: Skeleton, load: String, hold: Hold?, place: Map<String, List<Double>>): List<Palm> = s.arms.mapIndexed { i, arm ->
        val sign = Skeleton.SIDES[i].second
        val fixed = onBar(arm, place)
        val strap = "handstrap" in place
        val empty = load.endsWith("R") && i == 0 || hold == null && load in EMPTY && !strap && "backband" !in place && "soleband" !in place
        when {
            !strap && (arm.wrist.y < 0.12 || abs(arm.hand.y) < 0.1 && arm.lower.y < -0.4 && load in EMPTY) && (abs(arm.hand dot arm.lower) < 0.9 || arm.elbow.y < 0.16) -> Palm((-V3.Y).off(arm.hand).unit, 0f)
            load in HUGGED -> Palm(((s.arms[1 - i].wrist - arm.wrist).unit + arm.hand * 0.2).off(arm.hand).or({ turned(arm, sign, 90.0) }, 0.2), 0.4f)
            load in ACROSS -> Palm(across(arm, sign, s.chest.r, hold ?: Hold.OVER), 1f)
            fixed != null -> Palm(across(arm, sign, fixed, hold ?: Hold.OVER), 1f)
            else -> Palm(turned(arm, sign, when (hold) { Hold.UNDER -> 12.0; Hold.OVER -> 160.0; else -> 90.0 }), if (empty) RELAXED else 1f)
        }
    }

    /** Směr hrazdy, bradel nebo řídítek, kterých se ruka právě drží. */
    private fun onBar(arm: Arm, place: Map<String, List<Double>>): V3? {
        fun close(x: Double, y: Double) = abs(arm.wrist.x - x) < 0.2 && abs(arm.wrist.y - y) < 0.2
        return when {
            place["bar"]?.let { close(it[0], it[1]) } == true || "bike" in place -> V3.Z
            place["rails"]?.let { abs(arm.wrist.y - it[0]) < 0.2 } == true -> V3.X
            place["rope"]?.let { abs(arm.wrist.x - it[0]) < 0.25 && abs(arm.wrist.z) < 0.15 } == true -> V3.Y
            else -> null
        }
    }

    /** Dlaň vytočená o [degrees]: 0 podhmat, 90 palcem dopředu, 180 nadhmat. */
    private fun turned(arm: Arm, sign: Double, degrees: Double): V3 {
        val front = arm.forearm().f
        val inward = -(arm.lower cross front) * sign
        return (front * cos(rad(degrees)) + inward * sin(rad(degrees))).off(arm.hand).unit
    }

    /** Dlaň kolem tyče ve směru [axis]. Ze dvou možností vyhraje ta, kam se předloktí vytočí přirozeně, na hraně úchop. */
    private fun across(arm: Arm, sign: Double, axis: V3, hold: Hold): V3 {
        val one = (axis cross arm.hand).or({ turned(arm, sign, 90.0) }, 0.2)
        val front = arm.forearm().f
        val inward = -(arm.lower cross front) * sign
        val turn = Math.toDegrees(atan2(one dot inward, one dot front))
        return when {
            turn in NATURAL -> one
            turn + 180 in NATURAL -> -one
            (one dot front > 0) == (hold == Hold.UNDER) -> one
            else -> -one
        }
    }

    private val NATURAL = 20.0..160.0
}
