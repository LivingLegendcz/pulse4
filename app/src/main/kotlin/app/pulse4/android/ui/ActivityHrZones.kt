package app.pulse4.android.ui

import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.domain.TrackPoint
import app.pulse4.physio.HrMaxReference
import app.pulse4.physio.HrMaxSource
import app.pulse4.physio.HrZones

/**
 * Čas v tepových zónách pro detail aktivity. [estimate] je `null`, když zóny dodaly hodinky nebo Garmin Connect
 * (podle uživatelových zón); jinak jsou odhadnuté z tepu aktivity a osobního maxima a karta to musí říct.
 */
data class ResolvedHrZones(val timesS: List<Double>, val estimate: HrMaxReference?)

/**
 * Jeden zdroj tepových zón pro kartu zón, relativní úsilí a barvy tepu na mapě (F-06, H1-15). Pořadí: zóny ze
 * zařízení, jinak odhad z osobního maxima tepu (Nastavení nebo věk), jinak žádné zóny. Maximum samotné aktivity
 * se jako reference nepoužije nikdy.
 */
internal object ActivityHrZones {
    fun resolve(vendorTimesS: List<Double>?, track: List<TrackPoint>, reference: HrMaxReference?): ResolvedHrZones? {
        val vendor = resolveHrZonesForUi(vendorTimesS.orEmpty())
        return when {
            vendor.isNotEmpty() -> ResolvedHrZones(vendor, estimate = null)
            reference == null -> null
            else -> estimated(track, reference)
        }
    }

    private fun estimated(track: List<TrackPoint>, reference: HrMaxReference): ResolvedHrZones? {
        val samples = track.mapNotNull { p -> p.heartRate?.let { p.tMs to it.toDouble() } }
        val times = HrZones.timeInZones(samples, HrZones.lowerBoundsBpm(reference.bpm))
        return times.takeIf { it.isNotEmpty() }?.let { ResolvedHrZones(it, estimate = reference) }
    }

    /** Spodní hranice Z1–Z5 pro barvy tepu na mapě; `null` bez osobního maxima (trasa se pak zónami nebarví). */
    fun mapLowerBounds(reference: HrMaxReference?): List<Int>? = reference?.let { HrZones.lowerBoundsBpm(it.bpm) }
}

/**
 * Barvy tepu na mapě (F-06, H1-15). S hranicemi zón z osobního maxima barví Z1–Z5 stejně jako karta zón (čas pod
 * Z1 má barvu Z1). Bez nich jen relativní škála „nižší → vyšší“ podle pětin tepu této aktivity: legenda pak zóny
 * neuvádí, protože maximum aktivity není maximum uživatele.
 */
internal object HeartRateMapColors {
    /** Z1 … Z5, stejné barvy jako legenda mapy. */
    val COLORS = listOf("#38BDF8", "#22C55E", "#EAB308", "#F97316", "#EF4444")
    const val NO_HEART_RATE = "#94A3B8"
    private val QUANTILES = listOf(0.2, 0.4, 0.6, 0.8)

    /** Funkce tep → barva pro jednu trasu; [heartRates] jsou všechny tepy trasy (pro relativní škálu). */
    fun scale(heartRates: List<Int>, zoneLowerBounds: List<Int>?): (Int?) -> String {
        val bounds = zoneLowerBounds?.takeIf { it.size == HrZones.COUNT }
        return if (bounds != null) zoneScale(bounds) else relativeScale(heartRates)
    }

    private fun zoneScale(bounds: List<Int>): (Int?) -> String =
        { hr -> hr?.let { COLORS[HrZones.zoneIndex(it.toDouble(), bounds) ?: 0] } ?: NO_HEART_RATE }

    private fun relativeScale(heartRates: List<Int>): (Int?) -> String {
        val sorted = heartRates.filter { it > 0 }.sorted()
        if (sorted.isEmpty()) return { NO_HEART_RATE }
        val thresholds = QUANTILES.map { q -> sorted[(sorted.size * q).toInt().coerceIn(0, sorted.size - 1)] }
        // Ostře větší: aktivita se stálým tepem zůstane v nejnižší barvě, ne celá v nejvyšší.
        return { hr -> hr?.let { value -> COLORS[thresholds.count { value > it }] } ?: NO_HEART_RATE }
    }
}

/** Poznámka pod nadpisem karty zón: zóny jsou odhad a z jakého maxima. */
@Composable
internal fun HrZonesEstimateNote(estimate: HrMaxReference) {
    val text = when (estimate.source) {
        HrMaxSource.USER -> stringResource(R.string.misc_hrzones_estimated_user, estimate.bpm)
        HrMaxSource.AGE_ESTIMATE -> stringResource(R.string.misc_hrzones_estimated_age, estimate.bpm)
    }
    Text(text, style = MaterialTheme.typography.bodySmall, color = EstimateNoteColor, modifier = Modifier.padding(top = EstimateNoteTopPadding))
}

private val EstimateNoteColor = Color(0xFFCBD5E1)
private val EstimateNoteTopPadding = 6.dp
