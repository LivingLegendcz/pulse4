package app.pulse4.analytics

import app.pulse4.domain.Sport
import kotlin.math.pow

/**
 * Orientační odhad hodinového (prahového) tempa a výkonu z vlastních záznamů, aby tréninkové předvolby neměly pro
 * každého stejné cíle.
 *
 * Běh: průměrná rychlost se přepočte na hodinové úsilí Riegelovým vztahem T2 = T1 · (D2/D1)^1,06 (Riegel 1981,
 * American Scientist 69:285). Kolo: průměrný výkon se přepočte mocninným vztahem s exponentem 0,07. Bere se medián tří
 * nejlepších záznamů za [WINDOW_DAYS] dní: jeden závod s chybou GPS ani jediný rychlý den odhad neurčí.
 *
 * Kdo v okně neběžel (nejel) naplno, dostane odhad pomalejší než skutečnost, nikdy rychlejší. Není to měření prahu.
 */
object ThresholdEstimate {
    const val WINDOW_DAYS = 90
    const val MIN_SESSIONS = 3

    private const val HOUR_S = 3600.0
    private const val MIN_DURATION_S = 1200.0
    private const val MAX_DURATION_S = 7200.0
    private const val MIN_RUN_M = 3000.0
    private const val RUN_EXPONENT = 0.06 / 1.06
    private const val RIDE_EXPONENT = 0.07
    private const val DAY_MS = 86_400_000L
    private const val M_PER_KM = 1000.0
    private val RUN_SPEED_MPS = 1.4..6.2
    private val RIDE_POWER_W = 40.0..500.0

    data class Session(
        val sport: Sport,
        val startUtcMs: Long,
        val distanceM: Double?,
        val movingTimeS: Double?,
        val avgPowerW: Double?,
    )

    /** [value] je tempo v s/km (běh), nebo výkon ve W (kolo); [sessions] počet záznamů, ze kterých se vybíralo. */
    data class Estimate(val value: Double, val sessions: Int)

    fun thresholdPaceSPerKm(sessions: List<Session>, nowMs: Long): Estimate? {
        val speeds = usable(sessions, Sport.RUNNING, nowMs).mapNotNull { s ->
            val distance = s.distanceM?.takeIf { it >= MIN_RUN_M } ?: return@mapNotNull null
            val time = s.movingTimeS ?: return@mapNotNull null
            (distance / time).takeIf { it in RUN_SPEED_MPS }?.let { it * (time / HOUR_S).pow(RUN_EXPONENT) }
        }
        return best(speeds)?.let { Estimate(M_PER_KM / it, speeds.size) }
    }

    fun ftpW(sessions: List<Session>, nowMs: Long): Estimate? {
        val powers = usable(sessions, Sport.CYCLING, nowMs).mapNotNull { s ->
            val time = s.movingTimeS ?: return@mapNotNull null
            s.avgPowerW?.takeIf { it in RIDE_POWER_W }?.let { it * (time / HOUR_S).pow(RIDE_EXPONENT) }
        }
        return best(powers)?.let { Estimate(it, powers.size) }
    }

    private fun usable(sessions: List<Session>, sport: Sport, nowMs: Long): List<Session> = sessions.filter { s ->
        s.sport == sport &&
            s.startUtcMs in (nowMs - WINDOW_DAYS * DAY_MS)..nowMs &&
            s.movingTimeS?.let { it in MIN_DURATION_S..MAX_DURATION_S } == true
    }

    private fun best(values: List<Double>): Double? =
        values.takeIf { it.size >= MIN_SESSIONS }?.sortedDescending()?.get(MIN_SESSIONS / 2)
}
