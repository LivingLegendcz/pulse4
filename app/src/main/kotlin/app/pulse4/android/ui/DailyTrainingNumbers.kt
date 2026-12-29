package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.pulse4.analytics.RecoveryKind
import app.pulse4.analytics.RecoveryReading
import app.pulse4.android.R
import app.pulse4.domain.MetricType
import kotlin.math.roundToInt

private const val PERCENT = 100
private const val SIMILAR_PERCENT = 15

/** Zátěž proti střední vlastní aktivitě za posledních 60 dní. */
@Composable
internal fun shareText(share: Double): String {
    val percent = ((share - 1) * PERCENT).roundToInt()
    return when {
        percent >= SIMILAR_PERCENT -> stringResource(R.string.daily_share_more, percent)
        percent <= -SIMILAR_PERCENT -> stringResource(R.string.daily_share_less, -percent)
        else -> stringResource(R.string.daily_share_same)
    }
}

/** Spánek a další hodnoty regenerace: zhoršené s čísly, ostatní jen jmenovitě. */
@Suppress("FunctionNaming")
@Composable
internal fun RecoveryRows(readings: List<RecoveryReading>) {
    val (worse, usual) = readings.partition { it.worse }
    worse.forEach { DayRow(recoveryName(it.kind), stringResource(R.string.day_row, recoveryValue(it.kind, it.value), recoveryValue(it.kind, it.usual))) }
    val names = usual.filter { it.kind != RecoveryKind.SLEEP_THREE_NIGHTS }.map { r ->
        recoveryName(r.kind).let { if (r.kind == RecoveryKind.BODY_BATTERY) it else it.replaceFirstChar(Char::lowercaseChar) }
    }
    if (names.isNotEmpty()) DayDetail(stringResource(R.string.daily_recovery_fine, names.joinToString(", ")))
}

private val METRIC_OF = mapOf(
    RecoveryKind.SLEEP to MetricType.SLEEP_DURATION,
    RecoveryKind.SLEEP_THREE_NIGHTS to MetricType.SLEEP_DURATION,
    RecoveryKind.HRV to MetricType.HRV,
    RecoveryKind.RESTING_HR to MetricType.RESTING_HEART_RATE,
    RecoveryKind.BODY_BATTERY to MetricType.BODY_BATTERY,
    RecoveryKind.RESPIRATION to MetricType.RESPIRATION,
    RecoveryKind.STRESS_YESTERDAY to MetricType.STRESS,
)

private fun recoveryValue(kind: RecoveryKind, value: Double): String = dayMetricValue(METRIC_OF.getValue(kind), value)

@Composable
private fun recoveryName(kind: RecoveryKind): String = when (kind) {
    RecoveryKind.SLEEP_THREE_NIGHTS -> stringResource(R.string.daily_sleep_three)
    RecoveryKind.STRESS_YESTERDAY -> stringResource(R.string.daily_stress_yesterday)
    else -> dayMetricName(METRIC_OF.getValue(kind))
}
