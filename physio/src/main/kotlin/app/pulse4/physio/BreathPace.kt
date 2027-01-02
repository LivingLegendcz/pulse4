package app.pulse4.physio

import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos

/** Jeden úsek cvičení: [rate] dechů za minutu po dobu [durationMs]. */
data class BreathStage(val rate: Double, val durationMs: Long)

/** Kde v dechu právě jsme: [level] 0 = vydechnuto, 1 = nadechnuto. */
data class BreathMoment(val stage: Int, val inhaling: Boolean, val level: Double, val sideLeftMs: Long)

/** Tempo dechu: kolik dechů za minutu dává smysl a jak se dech dělí na nádech a výdech. */
object BreathPace {
    /** Průměr tempa, které lidem vychází nejlépe; začíná se na něm, dokud se nenajde vlastní. */
    const val DEFAULT_RATE = 6.0
    const val MIN_RATE = 4.0
    const val MAX_RATE = 7.0
    const val STEP = 0.5

    /** Výdech je delší než nádech, jak doporučuje postup Lehrera a Shafferové (2020). */
    private const val INHALE_SHARE = 0.4
    private const val MS_PER_MINUTE = 60_000.0

    fun periodMs(rate: Double): Double = MS_PER_MINUTE / rate

    /** Nejbližší delší doba, ve které se vejde celý počet dechů, aby cvičení neskončilo uprostřed nádechu. */
    fun wholeBreaths(durationMs: Long, rate: Double): Long =
        (ceil(durationMs / periodMs(rate) - ROUNDING) * periodMs(rate)).toLong()

    fun at(stages: List<BreathStage>, elapsedMs: Long): BreathMoment {
        var left = elapsedMs.coerceAtLeast(0)
        var index = 0
        while (index < stages.lastIndex && left >= stages[index].durationMs) left -= stages[index++].durationMs
        val period = periodMs(stages[index].rate)
        val inBreath = left % period
        val inhaleMs = period * INHALE_SHARE
        val inhaling = inBreath < inhaleMs
        val progress = if (inhaling) inBreath / inhaleMs else (inBreath - inhaleMs) / (period - inhaleMs)
        val rise = (1 - cos(PI * progress)) / 2
        val sideLeft = (if (inhaling) inhaleMs else period) - inBreath
        return BreathMoment(index, inhaling, if (inhaling) rise else 1 - rise, sideLeft.toLong())
    }

    private const val ROUNDING = 1e-6
}
