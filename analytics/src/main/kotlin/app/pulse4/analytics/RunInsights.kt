package app.pulse4.analytics

import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint

/**
 * Běžecké ukazatele aktivity jen pro sporty, kde dávají smysl. GAP je model energetické náročnosti běhu, proto jen
 * pro běh (chůze má jinou rovnici, kolo a plavání žádný vztah k ní nemají). Nejlepší úseky 400 m až 10 km se hledají
 * u běhu, chůze a turistiky. Počítá je vždy vlastník záznamu z úplné trasy; příjemce sdílené aktivity je jen zobrazí.
 */
object RunInsights {
    private const val MIN_DEVICE_GAP_MPS = 0.2
    private const val M_PER_KM = 1000.0

    data class Result(
        val bestEfforts: List<BestEffort> = emptyList(),
        val gapPaceSPerKm: Double? = null,
        /** GAP je hodnota hodinek (Garmin `avgGradeAdjustedSpeed`), ne výpočet aplikace. */
        val gapFromDevice: Boolean = false,
    )

    fun supportsBestEfforts(sport: Sport): Boolean = sport == Sport.RUNNING || sport == Sport.WALKING || sport == Sport.HIKING

    fun supportsGap(sport: Sport): Boolean = sport == Sport.RUNNING

    /** [deviceGapSpeedMps] má přednost před vlastním výpočtem, aby detail neukazoval dvě různé hodnoty GAP. */
    fun of(sport: Sport, track: List<TrackPoint>, deviceGapSpeedMps: Double? = null): Result {
        val efforts = if (supportsBestEfforts(sport)) RunningDynamicsModel.findBestEfforts(track) else emptyList()
        val deviceGap = deviceGapSpeedMps?.takeIf { supportsGap(sport) && it > MIN_DEVICE_GAP_MPS }?.let { M_PER_KM / it }
        val gap = deviceGap ?: if (supportsGap(sport)) GradeAdjustedPace.averagePaceSPerKm(track) else null
        return Result(efforts, gap, gapFromDevice = deviceGap != null)
    }
}
