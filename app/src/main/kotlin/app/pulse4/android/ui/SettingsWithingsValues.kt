package app.pulse4.android.ui

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pulse4.android.R
import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.di.WithingsUiState
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.ui.SourceHealth

/** Naposledy naměřené tělesné hodnoty; co žádné zařízení uživatele neměří, v seznamu není. */
@Composable
internal fun BodyValuesCard(latest: Map<MetricType, MetricObservation>) {
    val rows = withingsMetricLabels.mapNotNull { (type, label) -> latest[type]?.let { label to it } }
    if (rows.isEmpty()) return
    SettingsExpandableCard(
        stringResource(R.string.settings_body_values_title),
        pluralStringResource(R.plurals.ui2_metrics, rows.size, rows.size),
    ) {
        rows.forEach { (label, obs) ->
            SettingsValueRow(label, "${withingsValue(obs)} (${obs.localDate ?: fmt.time(obs.startUtcMs)})", SettingsGood)
        }
    }
}

private val withingsMetricLabels = listOf(
    MetricType.WEIGHT to "Tělesná hmotnost",
    MetricType.BODY_FAT to "Tělesný tuk",
    MetricType.MUSCLE_MASS to "Svalová hmota",
    MetricType.FAT_FREE_MASS to "Beztuková hmota",
    MetricType.BODY_WATER to "Tělesná voda",
    MetricType.BONE_MASS to "Kostní hmota",
    MetricType.VISCERAL_FAT to "Viscerální tuk",
    MetricType.VASCULAR_AGE to "Cévní věk",
    MetricType.PULSE_WAVE_VELOCITY to "Rychlost pulzní vlny",
    MetricType.BMR to "Bazální metabolismus",
    MetricType.METABOLIC_AGE to "Metabolický věk",
    MetricType.ECG to "Elektrokardiogram",
    MetricType.ECG_HR to "ECG tepová frekvence",
    MetricType.ECG_QTC to "ECG interval QTc",
    MetricType.ECG_QRS to "ECG komplex QRS",
    MetricType.ECG_AFIB to "ECG fibrilace síní"
)

@Composable
private fun withingsValue(obs: MetricObservation): String {
    val v = obs.value
    return when (obs.type) {
        MetricType.WEIGHT,
        MetricType.MUSCLE_MASS,
        MetricType.FAT_FREE_MASS -> "${activeFmt.weight(v, 1)}"
        MetricType.BONE_MASS -> "${activeFmt.weight(v, 2)}"
        MetricType.BODY_FAT,
        MetricType.BODY_WATER -> "${activeFmt.number(v, 1)} %"
        MetricType.VISCERAL_FAT -> "${activeFmt.number(v, 1)} idx"
        MetricType.VASCULAR_AGE,
        MetricType.METABOLIC_AGE -> "${activeFmt.number(v, 0)} let"
        MetricType.PULSE_WAVE_VELOCITY -> "${activeFmt.number(v, 2)} m/s"
        MetricType.BMR -> "${activeFmt.number(v, 0)} kcal"
        MetricType.ECG -> "${activeFmt.number(v, 0)} ${if (v >= 200.0) "ms" else "bpm"}"
        MetricType.ECG_HR -> "${activeFmt.number(v, 0)} bpm"
        MetricType.ECG_QTC,
        MetricType.ECG_QRS -> "${activeFmt.number(v, 0)} ms"
        MetricType.ECG_AFIB -> stringResource(ecgAfibLabelRes(v))
        else -> activeFmt.number(v, 1)
    }
}

/** Stav účtu Withings pro přehled i stránku. */
internal fun withingsHealth(state: WithingsUiState, sessionConnected: Boolean, row: AreaStateRow?): SourceHealth = SourceHealth.of(
    connected = state is WithingsUiState.Connected || sessionConnected,
    signInExpired = state is WithingsUiState.Failed,
    errors = listOfNotNull(row?.lastError?.takeIf { it.isNotBlank() }),
    lastSuccessMs = row?.lastSuccessMs,
)
