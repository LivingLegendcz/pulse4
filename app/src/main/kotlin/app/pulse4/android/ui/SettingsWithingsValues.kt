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
import app.pulse4.domain.tr
import app.pulse4.ui.SourceHealth

/** Naposledy naměřené tělesné hodnoty; co žádné zařízení uživatele neměří, v seznamu není. */
@Composable
internal fun BodyValuesCard(latest: Map<MetricType, MetricObservation>) {
    val rows = withingsMetricLabels.mapNotNull { (type, label) -> latest[type]?.let { label to it } }
    if (rows.isEmpty()) return
    SettingsExpandableCard(
        stringResource(R.string.settings_body_values_title),
        pluralStringResource(R.plurals.ui2_metrics, rows.size, rows.size),
        artwork = metricArtwork(MetricType.BMR),
    ) {
        rows.forEach { (label, obs) ->
            SettingsValueRow(label, "${withingsValue(obs)} (${obs.localDate?.let(fmt::date) ?: fmt.time(obs.startUtcMs)})", SettingsGood)
        }
    }
}

private val withingsMetricLabels get() = listOf(
    MetricType.WEIGHT to tr("Tělesná hmotnost", "Body weight"),
    MetricType.BODY_FAT to tr("Tělesný tuk", "Body fat"),
    MetricType.MUSCLE_MASS to tr("Svalová hmota", "Muscle mass"),
    MetricType.FAT_FREE_MASS to tr("Beztuková hmota", "Fat-free mass"),
    MetricType.BODY_WATER to tr("Tělesná voda", "Body water"),
    MetricType.BONE_MASS to tr("Kostní hmota", "Bone mass"),
    MetricType.VISCERAL_FAT to tr("Viscerální tuk", "Visceral fat"),
    MetricType.VASCULAR_AGE to tr("Cévní věk", "Vascular age"),
    MetricType.PULSE_WAVE_VELOCITY to tr("Rychlost pulzní vlny", "Pulse wave velocity"),
    MetricType.BMR to tr("Bazální metabolismus", "Basal metabolic rate"),
    MetricType.METABOLIC_AGE to tr("Metabolický věk", "Metabolic age"),
    MetricType.ECG to tr("Elektrokardiogram", "Electrocardiogram"),
    MetricType.ECG_HR to tr("ECG tepová frekvence", "ECG heart rate"),
    MetricType.ECG_QTC to tr("ECG interval QTc", "ECG QTc interval"),
    MetricType.ECG_QRS to tr("ECG komplex QRS", "ECG QRS complex"),
    MetricType.ECG_AFIB to tr("ECG fibrilace síní", "ECG atrial fibrillation")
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
        MetricType.METABOLIC_AGE -> "${activeFmt.number(v, 0)} ${tr("let", "years")}"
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
