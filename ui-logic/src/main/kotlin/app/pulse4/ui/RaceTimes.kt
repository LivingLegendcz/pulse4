package app.pulse4.ui

import app.pulse4.analytics.RaceEstimate
import app.pulse4.domain.AppLanguage
import app.pulse4.domain.tr
import kotlin.math.roundToInt

/** Závodní časy a vzdálenosti slovy: „52:30“, „1:04:10“, „10 km“. */
object RaceTimes {
    private const val S_PER_MIN = 60
    private const val S_PER_H = 3600
    private const val M_PER_KM = 1000
    private const val SHORT_S = 600
    private const val WIDE = 1.08

    fun clock(seconds: Double): String {
        val s = seconds.roundToInt()
        return if (s < S_PER_H) "%d:%02d".format(AppLanguage.locale, s / S_PER_MIN, s % S_PER_MIN)
        else "%d:%02d:%02d".format(AppLanguage.locale, s / S_PER_H, s % S_PER_H / S_PER_MIN, s % S_PER_MIN)
    }

    fun distance(meters: Double): String = "${(meters / M_PER_KM).roundToInt()} km"

    /** Odhad od rychlejšího konce k opatrnému, zaokrouhlený, ať nepředstírá přesnost na sekundu. */
    fun range(distanceM: Double, pace: AthleteThresholds.Value): String {
        val (fast, slow) = listOf(pace.best, pace.amount).map { rounded(RaceEstimate.timeS(distanceM, it.toDouble())) }
        return if (fast == slow) fast else tr("$fast až $slow", "$fast to $slow")
    }

    /** Nejlepší běh byl o hodně rychlejší než ostatní, odhad je proto široký. */
    fun wide(pace: AthleteThresholds.Value): Boolean = pace.amount > pace.best * WIDE

    /** O kolik je rekord lepší než ten předchozí; `null`, když po zaokrouhlení lepší není. */
    fun gain(previousS: Double, recordS: Double): String? = (previousS.roundToInt() - recordS.roundToInt()).takeIf { it > 0 }?.let { clock(it.toDouble()) }

    private fun rounded(seconds: Double): String {
        val step = if (seconds < SHORT_S) 1 else 10
        return clock((seconds / step).roundToInt() * step.toDouble())
    }
}
