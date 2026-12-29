package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.analytics.DailyTraining.Result
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingLevel
import app.pulse4.android.R
import app.pulse4.domain.Sport
import app.pulse4.ui.SuggestedWorkout
import app.pulse4.ui.WorkoutDraft
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val HOUR_MS = 3_600_000L
private const val HOURS_AS_HOURS = 48L
private const val HOURS_PER_DAY = 24L
private const val S_PER_MIN = 60

/** Rozepsaný trénink z karty na Dnes; převezme si ho nově otevřená obrazovka Tréninky. */
internal object SuggestedDraft {
    private var pending: WorkoutDraft? = null
    fun offer(draft: WorkoutDraft) { pending = draft }
    fun take(): WorkoutDraft? = pending.also { pending = null }
}

/**
 * Karta „Dnešní trénink“: jeden návrh na den a proč. Pravidla a jejich zdroje jsou v [DailyTraining]; stav po noci bere
 * z Připravenosti a karty „Váš den“, takže jim nemůže odporovat.
 */
@Suppress("FunctionNaming")
@Composable
internal fun DailyTrainingCard(result: Result, zone: ZoneId, today: LocalDate, onOpenActivity: (String) -> Unit, onOpenTraining: () -> Unit) {
    val advice = result as? Result.Advice
    val accent = when {
        advice == null -> DAY_QUIET
        advice.doneToday || advice.level >= TrainingLevel.REGULAR -> DAY_CALM
        else -> DAY_BELOW
    }
    DayCard(stringResource(R.string.daily_title), accent) {
        when (result) {
            Result.NoActivities -> {
                DayHeadline(stringResource(R.string.daily_none))
                DayDetail(stringResource(R.string.daily_none_detail, DailyTraining.HISTORY_DAYS))
            }
            is Result.OldData -> {
                DayHeadline(stringResource(R.string.daily_old))
                DayDetail(stringResource(R.string.daily_old_detail, fmt.dateOf(result.lastDataMs)))
            }
            is Result.Advice -> AdviceBody(result, zone, today, onOpenActivity, onOpenTraining)
        }
        HowWeKnow()
    }
}

@Suppress("FunctionNaming")
@Composable
private fun AdviceBody(advice: Result.Advice, zone: ZoneId, today: LocalDate, onOpenActivity: (String) -> Unit, onOpenTraining: () -> Unit) {
    DayHeadline(stringResource(headline(advice)))
    if (!advice.doneToday) Suggestion(advice)
    val nowMs = System.currentTimeMillis()
    SessionRow(R.string.daily_last, advice.last, nowMs, onOpenActivity)
    val deciding = advice.reasons.firstNotNullOfOrNull { it as? Reason.Recovering }?.session?.takeIf { it.id != advice.last.id }
    deciding?.let { SessionRow(R.string.daily_deciding, it, nowMs, onOpenActivity) }
    val shown = advice.reasons.filterNot { advice.doneToday && it == Reason.Rested }
    shown.forEach { DayDetail(reasonText(it, advice.level)) }
    advice.regularFromMs?.let { ms ->
        val at = Instant.ofEpochMilli(ms).atZone(zone)
        val day = when (at.toLocalDate()) {
            today -> R.string.daily_today
            today.plusDays(1) -> R.string.daily_tomorrow
            else -> R.string.daily_after_tomorrow
        }
        DayDetail(stringResource(R.string.daily_from, stringResource(day), fmt.hourMinute(ms)))
    }
    Caveats(advice, deciding)
    val draft = SuggestedWorkout.of(advice, stringResource(R.string.daily_easy_workout))
    if (draft != null) {
        WithNote(stringResource(R.string.daily_prepare_note)) {
            OutlinedButton(onClick = { SuggestedDraft.offer(draft); onOpenTraining() }) { Text(stringResource(R.string.daily_prepare)) }
        }
    }
}

@StringRes
private fun headline(advice: Result.Advice): Int = when {
    advice.doneToday -> R.string.daily_done
    else -> when (advice.level) {
        TrainingLevel.REST -> R.string.daily_rest
        TrainingLevel.LIGHT -> R.string.daily_light
        TrainingLevel.REGULAR -> R.string.daily_regular
        TrainingLevel.HARD -> R.string.daily_hard
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Suggestion(advice: Result.Advice) {
    val sport = stringResource(sportName(advice.sport))
    val minutes = advice.minutes
    DayDetail(
        when (advice.level) {
            TrainingLevel.REST -> stringResource(R.string.daily_do_rest)
            TrainingLevel.LIGHT ->
                if (minutes == null) stringResource(R.string.daily_do_light, sport) else stringResource(R.string.daily_do_light_min, sport, minutes)
            TrainingLevel.REGULAR ->
                if (minutes == null) stringResource(R.string.daily_do_regular, sport) else stringResource(R.string.daily_do_regular_min, sport, minutes)
            TrainingLevel.HARD ->
                if (advice.sport == Sport.STRENGTH) stringResource(R.string.daily_do_hard_strength) else stringResource(R.string.daily_do_hard, sport)
        }
    )
    advice.maxRunM?.let { m ->
        DayDetail(stringResource(R.string.daily_max_run, "${fmt.number(fmt.convertDistanceKm(m), 0)} ${fmt.distanceUnit()}"))
    }
}

/** Co o návrhu nevíme jistě a co je na dnešek v plánu. */
@Suppress("FunctionNaming")
@Composable
private fun Caveats(advice: Result.Advice, deciding: RatedSession?) {
    if (!(deciding ?: advice.last).measured) DayDetail(stringResource(R.string.daily_estimated))
    advice.staleSinceMs?.let { DayDetail(stringResource(R.string.daily_stale, fmt.dateOf(it))) }
    if (!advice.nightKnown && !advice.doneToday) DayDetail(stringResource(R.string.daily_no_night))
    advice.planned?.takeUnless { advice.doneToday }?.let {
        DayDetail(stringResource(if (advice.planTooHard) R.string.daily_planned_hard else R.string.daily_planned, it.name))
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SessionRow(@StringRes label: Int, session: RatedSession, nowMs: Long, onOpenActivity: (String) -> Unit) {
    Column(Modifier.fillMaxWidth().clickable { onOpenActivity(session.id) }.heightIn(min = 48.dp).padding(vertical = 4.dp)) {
        Text(stringResource(label, ago((nowMs - session.endMs) / HOUR_MS)), style = MaterialTheme.typography.labelMedium, color = DAY_QUIET)
        val minutes = session.minutes.toInt()
        Text(
            stringResource(
                R.string.daily_session,
                stringResource(sportName(session.sport)),
                if (minutes < S_PER_MIN) "$minutes min" else fmt.sleep(session.minutes * S_PER_MIN),
                stringResource(strainName(session.strain)),
            ),
            style = MaterialTheme.typography.bodyLarge,
            fontWeight = FontWeight.SemiBold,
            color = Color.White,
        )
    }
}

@Composable
private fun ago(hours: Long): String = when {
    hours < 1 -> stringResource(R.string.daily_ago_now)
    hours < HOURS_AS_HOURS -> pluralStringResource(R.plurals.daily_ago_hours, hours.toInt(), hours.toInt())
    else -> (hours / HOURS_PER_DAY).toInt().let { pluralStringResource(R.plurals.daily_ago_days, it, it) }
}

@Composable
private fun reasonText(reason: Reason, level: TrainingLevel): String = when (reason) {
    is Reason.Recovering -> stringResource(
        when {
            level == TrainingLevel.REGULAR -> R.string.daily_why_wait_hard
            reason.session.strain == Strain.HARD -> R.string.daily_why_hard
            else -> R.string.daily_why_moderate
        }
    )
    is Reason.BelowUsual -> stringResource(if (reason.byReadiness) R.string.daily_why_readiness else R.string.daily_why_night)
    Reason.FarBelowUsual -> stringResource(R.string.daily_why_readiness_far)
    is Reason.NoRestDay -> pluralStringResource(R.plurals.daily_why_streak, reason.days, reason.days)
    is Reason.LongPause -> stringResource(R.string.daily_why_pause)
    is Reason.BusyWeek -> stringResource(R.string.daily_why_busy, reason.percentMore)
    is Reason.EnoughHard -> pluralStringResource(R.plurals.daily_why_enough, reason.count, reason.count)
    Reason.Rested -> stringResource(R.string.daily_why_rested)
}

@StringRes
private fun sportName(sport: Sport): Int = when (sport) {
    Sport.RUNNING -> R.string.daily_sport_run
    Sport.CYCLING -> R.string.daily_sport_ride
    Sport.WALKING -> R.string.daily_sport_walk
    Sport.HIKING -> R.string.daily_sport_hike
    Sport.SWIMMING -> R.string.daily_sport_swim
    Sport.STRENGTH -> R.string.daily_sport_strength
    Sport.OTHER -> R.string.daily_sport_other
}

@StringRes
private fun strainName(strain: Strain): Int = when (strain) {
    Strain.LIGHT -> R.string.daily_strain_light
    Strain.MODERATE -> R.string.daily_strain_moderate
    Strain.HARD -> R.string.daily_strain_hard
}

@Suppress("FunctionNaming")
@Composable
private fun HowWeKnow() {
    var open by rememberSaveable { mutableStateOf(false) }
    if (open) {
        DayDetail(stringResource(R.string.daily_how_text))
        DayDetail(stringResource(R.string.daily_how_sources))
    }
    ExplanationToggle(open) { open = !open }
}
