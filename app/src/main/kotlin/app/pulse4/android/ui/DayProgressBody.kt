package app.pulse4.android.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.RatedSession
import app.pulse4.android.R
import app.pulse4.domain.MetricType
import app.pulse4.ui.DayProgress
import app.pulse4.ui.DayVerdict
import app.pulse4.ui.StepsVsUsual
import app.pulse4.ui.UsualValue

private const val MAX_ACTIVITIES = 3

/** Karta „Váš den“ během dne a večer: co se dnes už stalo, a z noci jedna věta. */
@Suppress("FunctionNaming")
@Composable
internal fun ProgressBody(progress: DayProgress, night: NightDeviation.Result<MetricType>, readinessLowered: Boolean) {
    DayHeadline(
        stringResource(
            when (progress.verdict) {
                DayVerdict.MORE_STEPS -> R.string.day_more_steps
                DayVerdict.FEWER_STEPS -> R.string.day_fewer_steps
                DayVerdict.USUAL_STEPS -> R.string.day_as_usual
                DayVerdict.TRAINED -> R.string.day_trained
                DayVerdict.UNDERWAY -> R.string.day_so_far
            }
        )
    )
    progress.activities.takeLast(MAX_ACTIVITIES).forEach { DayDetail(activityText(it)) }
    DayFacts(
        listOfNotNull(
            progress.steps?.let { stringResource(R.string.day_fact_steps) to fmt.grouped(it.toLong()) },
            progress.battery?.let { stringResource(R.string.day_battery) to fmt.number(it.value, 0) },
            progress.stress?.let { stringResource(R.string.day_fact_stress) to fmt.number(it.value, 0) },
        )
    )
    progress.usualSteps?.takeIf { progress.steps != null }?.let { DayNote(stringResource(R.string.day_usual_steps, UsualValue.steps(it, fmt))) }
    DayDetail(nightText(night, readinessLowered))
    ProgressExplanation(progress, (night as? NightDeviation.Result.Day)?.compared.orEmpty())
}

@Composable
private fun activityText(s: RatedSession): String = listOfNotNull(
    stringResource(sportName(s.sport)),
    "${s.minutes.toInt()} min",
    s.distanceM?.takeIf { it > 0.0 }?.let { "${fmt.number(fmt.convertDistanceKm(it), 1)} ${fmt.distanceUnit()}" },
).joinToString(" · ")

@Composable
private fun nightText(night: NightDeviation.Result<MetricType>, readinessLowered: Boolean): String = when (night) {
    is NightDeviation.Result.Day -> {
        val near = night.nearWorse
        when {
            night.below -> stringResource(R.string.day_night_below, names(night.differing))
            night.differing.isNotEmpty() -> stringResource(R.string.day_night_differs, names(night.differing))
            near != null -> stringResource(R.string.day_night_near, names(listOf(near)))
            else -> stringResource(if (readinessLowered) R.string.day_night_lowered else R.string.day_night_usual)
        }
    }
    is NightDeviation.Result.Learning -> stringResource(R.string.day_night_learning, night.days, NightDeviation.MIN_HISTORY)
    NightDeviation.Result.WaitingForNight, NightDeviation.Result.NoData -> stringResource(R.string.day_night_missing)
}

@Suppress("FunctionNaming")
@Composable
private fun ProgressExplanation(progress: DayProgress, night: List<NightDeviation.Compared<MetricType>>) {
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) {
        DaySection(stringResource(R.string.day_part_day))
        progress.steps?.let { steps ->
            ValueRow(stringResource(R.string.day_steps), fmt.grouped(steps.toLong()), listOfNotNull(progress.usualSteps?.let { stringResource(R.string.day_whole_usual, UsualValue.steps(it, fmt)) }))
        }
        progress.battery?.let { now ->
            ValueRow(
                stringResource(R.string.day_battery),
                fmt.number(now.value, 0),
                listOfNotNull(
                    now.usualNow?.let { stringResource(R.string.day_same_time, fmt.number(it, 0)) },
                    progress.batteryPeak?.let { stringResource(R.string.day_peak, fmt.number(it, 0)) },
                    now.atMs?.let { stringResource(R.string.day_measured_at, fmt.hourMinute(it)) },
                ),
            )
        }
        progress.stress?.let { now ->
            ValueRow(stringResource(R.string.day_stress), fmt.number(now.value, 0), listOfNotNull(now.usualNow?.let { stringResource(R.string.day_same_time, fmt.number(it, 0)) }))
        }
        DayRule(R.string.day_how_growing_title, R.string.day_how_growing)
        DaySection(stringResource(R.string.day_how_steps_title))
        DayDetail(stringResource(R.string.day_how_steps, StepsVsUsual.TOLERANCE_PERCENT))
        if (night.isNotEmpty()) {
            DaySection(stringResource(R.string.day_part_night))
            NightRows(night)
        }
        DayNote(stringResource(R.string.day_how_not_medical))
    }
    ExplanationToggle(open) { open = !open }
}
