package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WithingsService
import app.pulse4.domain.MetricType
import app.pulse4.ui.MetricComparisons
import app.pulse4.ui.MetricDelta
import app.pulse4.ui.MetricPeriodComparison
import app.pulse4.ui.UsualValue
import java.time.LocalDate

private val STRONG = Color(0xFFE2E8F0)
private val QUIET = Color(0xFF94A3B8)
private val CARD_BG = Color(0xFF131722)
private val CARD_CORNER = 16.dp

private class MetricComparisonState(val main: MetricPeriodComparison, val fat: MetricPeriodComparison?)

/**
 * Karta v detailu metriky: průměr posledních [days] dní proti předchozím [days] dnům. Data si načítá sama a bez
 * dostatku měření v obou obdobích se neukáže. [revision] = změna dat, po které se má přepočítat.
 */
@Suppress("FunctionNaming")
@Composable
internal fun MetricPeriodComparisonCard(sl: ServiceLocator, type: MetricType, days: Int, today: LocalDate, revision: Any?) {
    if (type in ECG_METRIC_TYPES) return
    val state by io(listOf(type, days, today, revision)) { loadMetricComparison(sl, type, days, today) }
    val c = state?.main ?: return
    val size = when {
        c.negligible -> null
        type == MetricType.STEPS -> steps(c.diff)
        else -> MetricDelta.magnitude(type, c.diff, comparisonUnit(type), fmt)
    }
    val average = if (type == MetricType.STEPS) stringResource(R.string.period_steps, UsualValue.steps(c.average, fmt)) else formatMetricValue(type, c.average)
    Card(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(CARD_CORNER),
        colors = CardDefaults.cardColors(containerColor = CARD_BG),
    ) {
        Column(Modifier.cardArtwork(CardArt.Comparison.of(type)).padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                when {
                    size == null -> stringResource(R.string.period_metric_same, days, average)
                    c.diff > 0 -> stringResource(R.string.period_metric_more, days, average, size)
                    else -> stringResource(R.string.period_metric_less, days, average, size)
                },
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.SemiBold,
                color = Color.White,
            )
            state?.fat?.let { fat -> FatLine(fat) }
            if (size != null) Note(stringResource(if (c.withinUsualSwing) R.string.period_within_swing else R.string.period_beyond_swing))
            if (type in MetricComparisons.GROWING_TODAY) Note(stringResource(R.string.period_without_today))
        }
    }
    Spacer(Modifier.height(10.dp))
}

@Suppress("FunctionNaming")
@Composable
private fun FatLine(fat: MetricPeriodComparison) {
    val size = if (fat.negligible) null else MetricDelta.magnitude(MetricType.WEIGHT, fat.diff, "", fmt)
    Text(
        when {
            size == null -> stringResource(R.string.period_fat_same)
            fat.diff > 0 -> stringResource(R.string.period_fat_more, size)
            else -> stringResource(R.string.period_fat_less, size)
        },
        style = MaterialTheme.typography.bodyMedium,
        color = STRONG,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun Note(text: String) = Text(text, Modifier.padding(top = 2.dp), style = MaterialTheme.typography.bodySmall, color = QUIET)

@Composable
private fun steps(diff: Double): String? {
    val rounded = UsualValue.steps(kotlin.math.abs(diff), fmt)
    return if (rounded == "0") null else stringResource(R.string.period_steps, rounded)
}

/** „index“ není jednotka, se kterou by se dala říct věta. */
private fun comparisonUnit(type: MetricType) = if (type == MetricType.VISCERAL_FAT) "" else getMetricUiConfig(type).unit

private fun loadMetricComparison(sl: ServiceLocator, type: MetricType, days: Int, today: LocalDate): MetricComparisonState? {
    val body = type in WithingsService.BODY_COMPOSITION_TYPES
    val rows = if (body) {
        sl.withings.trend(type, 2 * days)
    } else {
        sl.db.observations().forTypeInRange(type.name, today.minusDays(2L * days).toString(), today.toString()).map { it.toDomain() }
    }
    val main = MetricComparisons.of(type, rows, today, days, measuredDaily = !body && type != MetricType.HRV_MORNING && type != MetricType.HR_RECOVERY) ?: return null
    val fat = if (type == MetricType.WEIGHT) MetricComparisons.fatMass(rows, sl.withings.trend(MetricType.BODY_FAT, 2 * days), today, days) else null
    return MetricComparisonState(main, fat)
}
