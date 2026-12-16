package app.pulse4.sharing

import app.pulse4.analytics.BestEffort
import app.pulse4.analytics.RunInsights
import app.pulse4.domain.Activity
import app.pulse4.domain.TrackPoint
import kotlinx.serialization.Serializable

/** Nejlepší úsek spočítaný vlastníkem z úplné trasy. Nenese polohu ani absolutní čas. */
@Serializable
data class SharedBestEffort(
    val label: String,
    val distanceM: Double,
    val timeS: Double,
    val elevationChangeM: Double? = null,
    val startKm: Double = 0.0,
) {
    fun toBestEffort(): BestEffort =
        BestEffort(label, distanceM, timeS, timeS / (distanceM / M_PER_KM), elevationChangeM, startKm)

    private companion object {
        const val M_PER_KM = 1000.0
    }
}

/**
 * Běžecké ukazatele do projekce. Příjemce je z projekce spočítat nemůže (grafy jsou zředěné každý zvlášť, trasa
 * nenese čas), proto je posílá vlastník. Patří ke shrnutí aktivity (`ACT_SUMMARY`).
 */
internal object ActivityShareInsights {
    fun of(activity: Activity, track: List<TrackPoint>, wantsSummary: Boolean): RunInsights.Result =
        if (wantsSummary) RunInsights.of(activity.sport, track, activity.avgGradeAdjustedSpeedMps) else RunInsights.Result()

    fun efforts(result: RunInsights.Result): List<SharedBestEffort>? = result.bestEfforts
        .map { SharedBestEffort(it.label, it.distanceM, it.timeS, it.elevationChangeM, it.startKm) }
        .takeIf { it.isNotEmpty() }
}

private const val MAX_RECEIVED_EFFORTS = 8

/** Přijaté nejlepší úseky: jen smysluplné hodnoty (data jsou od protistrany) a jen u sportů, kde se počítají. */
fun ActivityProjection.receivedBestEfforts(): List<BestEffort> = bestEfforts.orEmpty()
    .filter { it.distanceM.isFinite() && it.distanceM > 0.0 && it.timeS.isFinite() && it.timeS > 0.0 }
    .take(MAX_RECEIVED_EFFORTS)
    .map { it.toBestEffort() }

fun ActivityProjection.receivedGapPaceSPerKm(): Double? = gapPaceSPerKm?.takeIf { it.isFinite() && it > 0.0 }
