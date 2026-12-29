package app.pulse4.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.NightDeviation.Compared
import app.pulse4.android.R
import app.pulse4.domain.MetricType
import app.pulse4.ui.BusyYesterday
import app.pulse4.ui.DaySummary
import app.pulse4.ui.MetricComparisons
import app.pulse4.ui.MetricDelta
import app.pulse4.ui.UsualValue

private const val MAX_ROWS = 2

/**
 * Karta „Váš den“: jednou větou řekne, jestli je dnešek jako obvykle, a když ne, které hodnoty se liší a o kolik.
 * Jen popisuje; neradí s tréninkem ani se zdravím.
 */
@Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem
@Composable
internal fun DaySummaryCard(summary: DaySummary, readinessLowered: Boolean, lastSyncMs: Long?, onOpenMetric: (MetricType) -> Unit) {
    val night = summary.night
    val accent = when {
        night is NightDeviation.Result.Day && night.below -> DAY_BELOW
        night is NightDeviation.Result.Day -> DAY_CALM
        else -> DAY_QUIET
    }
    DayCard(stringResource(R.string.day_title), accent) {
        when (night) {
            is NightDeviation.Result.Day -> DayBody(night, summary.busyYesterday, readinessLowered, onOpenMetric)
            is NightDeviation.Result.Learning -> {
                DayHeadline(stringResource(R.string.day_learning))
                DayDetail(stringResource(R.string.day_learning_detail, night.days, NightDeviation.MIN_HISTORY))
            }
            NightDeviation.Result.WaitingForNight, NightDeviation.Result.NoData -> {
                DayHeadline(stringResource(R.string.day_waiting))
                DayDetail(
                    if (lastSyncMs != null) stringResource(R.string.day_waiting_detail, fmt.time(lastSyncMs))
                    else stringResource(R.string.day_waiting_never)
                )
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun DayBody(
    day: NightDeviation.Result.Day<MetricType>,
    busyYesterday: BusyYesterday?,
    readinessLowered: Boolean,
    onOpenMetric: (MetricType) -> Unit,
) {
    val shown = day.differing.take(MAX_ROWS)
    val hidden = day.differing.drop(MAX_ROWS)
    DayHeadline(
        stringResource(
            when {
                day.below -> R.string.day_below
                shown.isEmpty() && !readinessLowered -> R.string.day_usual
                else -> R.string.day_mostly
            }
        )
    )
    shown.forEach { DifferingRow(it, onOpenMetric) }
    if (hidden.isNotEmpty()) DayDetail(stringResource(R.string.day_more, names(hidden)))
    DayContext(day, readinessLowered)
    if (day.below && busyYesterday != null) {
        DayDetail(stringResource(R.string.day_busy, UsualValue.steps(busyYesterday.steps, fmt), UsualValue.steps(busyYesterday.usual, fmt)))
    }
    Explanation(day.compared)
}

/** Věta pod odchylkami: co je v pořádku, nebo proč jednu odchylku nebrat jako zprávu o celém dni. */
@Suppress("FunctionNaming")
@Composable
private fun DayContext(day: NightDeviation.Result.Day<MetricType>, readinessLowered: Boolean) {
    val rest = day.compared - day.differing.toSet()
    when {
        day.differing.isEmpty() ->
            DayDetail(stringResource(if (readinessLowered) R.string.day_slightly_worse else R.string.day_usual_detail))
        !day.below && day.differing.size == 1 -> DayDetail(stringResource(R.string.day_single))
        rest.isNotEmpty() -> DayDetail(stringResource(R.string.day_rest, names(rest)))
    }
}

@Suppress("FunctionNaming")
@Composable
private fun DifferingRow(item: Compared<MetricType>, onOpenMetric: (MetricType) -> Unit) {
    Column(
        Modifier.fillMaxWidth().clickable { onOpenMetric(item.key) }.heightIn(min = 48.dp).padding(vertical = 4.dp)
    ) {
        Text(dayMetricName(item.key), style = MaterialTheme.typography.labelMedium, color = DAY_QUIET)
        Text(
            stringResource(R.string.day_row, dayMetricValue(item.key, item.today), dayMetricValue(item.key, item.usual)),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
        )
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Explanation(compared: List<Compared<MetricType>>) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) {
        Spacer(Modifier.height(6.dp))
        val days = compared.maxOf { it.days }
        compared.forEach { c ->
            DayDetail(
                stringResource(
                    if (c.days == days) R.string.day_how_row else R.string.day_how_row_days,
                    dayMetricName(c.key),
                    dayMetricValue(c.key, c.today),
                    dayMetricValue(c.key, c.low.coerceAtLeast(0.0)),
                    dayMetricValue(c.key, if (c.key == MetricType.BODY_BATTERY) c.high.coerceAtMost(BODY_BATTERY_MAX) else c.high),
                    c.days,
                )
            )
        }
        Spacer(Modifier.height(4.dp))
        DayDetail(stringResource(R.string.day_how_text, days))
    }
    ExplanationToggle(open) { open = !open }
}

/** Názvy uprostřed věty: první s velkým písmenem jen tam, kde ho má i zkratka nebo značka. */
@Composable
private fun names(items: List<Compared<MetricType>>): String {
    val all = items.map { item ->
        dayMetricName(item.key).let { if (item.key == MetricType.BODY_BATTERY) it else it.replaceFirstChar(Char::lowercaseChar) }
    }
    return all.joinToString(", ")
}

@Composable
private fun dayMetricName(type: MetricType): String = stringResource(
    when (type) {
        MetricType.SLEEP_DURATION -> R.string.day_sleep
        MetricType.HRV -> R.string.day_hrv
        MetricType.RESTING_HEART_RATE -> R.string.day_rhr
        MetricType.BODY_BATTERY -> R.string.day_battery
        MetricType.RESPIRATION -> R.string.day_respiration
        else -> error("$type is not part of the day summary")
    }
)

private fun dayMetricValue(type: MetricType, value: Double): String = when (type) {
    MetricType.SLEEP_DURATION -> fmt.sleep(value)
    MetricType.HRV -> "${fmt.number(value, 0)} ms"
    MetricType.RESTING_HEART_RATE -> "${fmt.number(value, 0)} bpm"
    MetricType.RESPIRATION -> "${fmt.number(value, 1)} ${getMetricUiConfig(type).unit}"
    else -> fmt.number(value, 0)
}

/**
 * Srovnání na kartě metriky běžnou řečí: „o 1 h 5 min méně než obvykle“. Dnešní kroky a stres ještě nejsou hotové,
 * proto se u nich ukáže jen obvyklá hodnota celého dne, ne rozdíl.
 */
@Composable
internal fun usualComparison(type: MetricType, value: Double?, usual: Double?, isToday: Boolean, unit: String): String? = when {
    value == null || usual == null -> null
    isToday && type in MetricComparisons.GROWING_TODAY -> stringResource(R.string.day_delta_daily, if (type == MetricType.STEPS) UsualValue.steps(usual, fmt) else formatMetricValue(type, usual))
    else -> when (val size = MetricDelta.magnitude(type, value - usual, unit, fmt)) {
        null -> stringResource(R.string.day_delta_same)
        else -> stringResource(if (value > usual) R.string.day_delta_more else R.string.day_delta_less, size)
    }
}

private const val BODY_BATTERY_MAX = 100.0
