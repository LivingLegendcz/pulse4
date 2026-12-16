package app.pulse4.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.domain.MetricObservation
import app.pulse4.garmin.GarminOrigin
import app.pulse4.ui.BodyBatteryBand
import app.pulse4.ui.Fmt

/**
 * Co o řádku Body Battery víme: zařazení výrobce a u denního řádku z Garmin Connect (hodnota = denní maximum) také
 * minimum dne a stav při poslední synchronizaci. Starší řádky a vzorky přímo z hodinek doplňující čísla nemají.
 */
internal data class BodyBatteryDayInfo(val band: BodyBatteryBand, val isDayPeak: Boolean, val min: Double?, val latest: Double?) {
    companion object {
        fun of(obs: MetricObservation): BodyBatteryDayInfo {
            val isDayPeak = GarminOrigin.valueField(obs.origin) == "maxValue"
            return BodyBatteryDayInfo(
                band = BodyBatteryBand.of(obs.value),
                isDayPeak = isDayPeak,
                min = GarminOrigin.number(obs.origin, "min").takeIf { isDayPeak },
                latest = GarminOrigin.number(obs.origin, "latest").takeIf { isDayPeak },
            )
        }
    }
}

/** Řádek pod hodnotou Body Battery: zařazení výrobce místo vlastních tréninkových rad. */
@Composable
internal fun BodyBatteryDayNote(obs: MetricObservation, fmt: Fmt) {
    val info = BodyBatteryDayInfo.of(obs)
    val band = stringResource(
        when (info.band) {
            BodyBatteryBand.HIGH -> R.string.physio_bb_band_high
            BodyBatteryBand.MEDIUM -> R.string.physio_bb_band_medium
            BodyBatteryBand.LOW -> R.string.physio_bb_band_low
            BodyBatteryBand.VERY_LOW -> R.string.physio_bb_band_very_low
        }
    )
    val parts = buildList {
        if (info.isDayPeak) add(stringResource(R.string.physio_bb_day_peak))
        add(band)
        if (info.min != null && info.latest != null) {
            add(stringResource(R.string.physio_bb_day_min_latest, fmt.number(info.min, 0), fmt.number(info.latest, 0)))
        }
    }
    Text(parts.joinToString(" "), style = MaterialTheme.typography.labelSmall, color = Color(0xFFE2E8F0))
}
