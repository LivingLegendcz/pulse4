package app.pulse4.android.ui

import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.analytics.DailyTraining.Result
import app.pulse4.analytics.PersonalLoad
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingLevel
import app.pulse4.android.R
import app.pulse4.domain.Sport
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.SuggestedWorkout
import app.pulse4.ui.WorkoutDraft
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val HOUR_MS = 3_600_000L
private const val HOURS_AS_HOURS = 48L
private const val HOURS_PER_DAY = 24L
private const val S_PER_MIN = 60

/**
 * Karta „Dnešní trénink“: jeden návrh na den a proč. Pravidla a jejich zdroje jsou v [DailyTraining]; stav po noci bere
 * z Připravenosti a karty „Váš den“, takže jim nemůže odporovat. Sbalená ukazuje jen návrh, důvody a odeslání po klepnutí.
 */
@Suppress("FunctionNaming")
@Composable
internal fun DailyTrainingCard(
    result: Result,
    zone: ZoneId,
    today: LocalDate,
    thresholds: AthleteThresholds,
    watch: WatchDelivery,
    onOpenActivity: (String) -> Unit,
    onPrepare: (WorkoutDraft) -> Unit,
) {
    val advice = result as? Result.Advice
    val accent = when {
        advice == null -> DAY_QUIET
        advice.doneToday || advice.level >= TrainingLevel.REGULAR -> DAY_CALM
        else -> DAY_BELOW
    }
    var open by rememberSaveable { mutableStateOf(false) }
    DayCard(stringResource(R.string.daily_title), accent, advice?.let { DayFold(open) { open = !open } }) {
        if (advice != null && !open) return@DayCard Column {
            AdviceBrief(advice, thresholds)
            if (!advice.doneToday) WatchResult(watch, brief = true)
        }
        when (result) {
            Result.NoActivities -> {
                DayHeadline(stringResource(R.string.daily_none))
                DayDetail(stringResource(R.string.daily_none_detail, DailyTraining.HISTORY_DAYS))
            }
            is Result.OldData -> {
                DayHeadline(stringResource(R.string.daily_old))
                DayDetail(stringResource(R.string.daily_old_detail, fmt.dateOf(result.lastDataMs)))
            }
            is Result.Advice -> {
                AdviceBody(result, zone, today, thresholds, onOpenActivity)
                DailyTrainingActions(result, thresholds, watch, onPrepare)
            }
        }
        HowWeKnow()
    }
}

/** Sbalená karta: návrh jedním řádkem a jen to, bez čeho by zavedl (stará data, náročnější plán). */
@Suppress("FunctionNaming")
@Composable
private fun AdviceBrief(advice: Result.Advice, thresholds: AthleteThresholds) {
    DayHeadline(stringResource(headline(advice)))
    if (!advice.doneToday) {
        val facts = guideLine(advice)
        if (facts.isEmpty()) SuggestionText(advice, thresholds)
        else DayDetail((listOf(stringResource(sportName(advice.sport))) + facts).joinToString(" · "))
    }
    StaleAndPlanned(advice, onlyTooHard = true)
}

@Suppress("FunctionNaming")
@Composable
private fun AdviceBody(advice: Result.Advice, zone: ZoneId, today: LocalDate, thresholds: AthleteThresholds, onOpenActivity: (String) -> Unit) {
    DayHeadline(stringResource(headline(advice)))
    if (!advice.doneToday) Suggestion(advice, thresholds)
    val nowMs = System.currentTimeMillis()
    Spacer(Modifier.height(8.dp))
    SessionRow(R.string.daily_last, advice.last, nowMs, onOpenActivity)
    val deciding = advice.reasons.firstNotNullOfOrNull { it as? Reason.Recovering }?.session?.takeIf { it.id != advice.last.id }
    deciding?.let { SessionRow(R.string.daily_deciding, it, nowMs, onOpenActivity) }
    val shown = advice.reasons.filterNot { advice.doneToday && it == Reason.Rested }
    DayPoints(
        stringResource(R.string.daily_decided),
        shown.map { reasonText(it, advice.level) } + (if (advice.doneToday) emptyList() else recoveryPoints(advice.recovery)) + uncertain(advice, deciding),
    )
    advice.regularFromMs?.let { DayDetail(regularFrom(it, zone, today)) }
    StaleAndPlanned(advice, onlyTooHard = false)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun regularFrom(ms: Long, zone: ZoneId, today: LocalDate): String {
    val day = when (Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()) {
        today -> R.string.daily_today
        today.plusDays(1) -> R.string.daily_tomorrow
        else -> R.string.daily_after_tomorrow
    }
    return stringResource(R.string.daily_from, stringResource(day), fmt.hourMinute(ms))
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
private fun Suggestion(advice: Result.Advice, thresholds: AthleteThresholds) {
    SuggestionText(advice, thresholds)
    SuggestedWorkout.tempoMinutes(advice, thresholds)?.let { return TempoDetails(it, thresholds) }
    GuideFacts(advice)
    advice.maxRunM?.let { m ->
        DayNote(stringResource(R.string.daily_max_run, "${fmt.number(fmt.convertDistanceKm(m), 0)} ${fmt.distanceUnit()}"))
    }
}

/** Návrh jednou větou. */
@Suppress("FunctionNaming")
@Composable
private fun SuggestionText(advice: Result.Advice, thresholds: AthleteThresholds) {
    SuggestedWorkout.tempoMinutes(advice, thresholds)?.let { return DayDetail(tempoText(it, thresholds)) }
    val sport = stringResource(sportName(advice.sport))
    val minutes = advice.minutes
    DayDetail(
        when (advice.level) {
            TrainingLevel.REST -> stringResource(R.string.daily_do_rest)
            TrainingLevel.LIGHT ->
                if (minutes == null || advice.guide != null) stringResource(R.string.daily_do_light, sport)
                else stringResource(R.string.daily_do_light_min, sport, minutes)
            TrainingLevel.REGULAR ->
                if (minutes == null || advice.guide != null) stringResource(R.string.daily_do_regular, sport)
                else stringResource(R.string.daily_do_regular_min, sport, minutes)
            TrainingLevel.HARD ->
                if (advice.sport == Sport.STRENGTH) stringResource(R.string.daily_do_hard_strength) else stringResource(R.string.daily_do_hard, sport)
        }
    )
}

/** Co o návrhu nevíme jistě. */
@Composable
private fun uncertain(advice: Result.Advice, deciding: RatedSession?): List<String> {
    val shown = deciding ?: advice.last
    return listOfNotNull(
        if (!shown.measured) stringResource(R.string.daily_estimated) else null,
        if (shown.shareOfUsual == null && !shown.ownRating) stringResource(R.string.daily_share_none, PersonalLoad.MIN_HISTORY + 1) else null,
        if (!advice.nightKnown && !advice.doneToday) stringResource(R.string.daily_no_night) else null,
    )
}

@Suppress("FunctionNaming")
@Composable
private fun StaleAndPlanned(advice: Result.Advice, onlyTooHard: Boolean) {
    advice.staleSinceMs?.let { DayDetail(stringResource(R.string.daily_stale, fmt.dateOf(it))) }
    advice.planned?.takeUnless { advice.doneToday || (onlyTooHard && !advice.planTooHard) }?.let {
        DayDetail(stringResource(if (advice.planTooHard) R.string.daily_planned_hard else R.string.daily_planned, it.name))
    }
}

@Suppress("FunctionNaming")
@Composable
private fun SessionRow(@StringRes label: Int, session: RatedSession, nowMs: Long, onOpenActivity: (String) -> Unit) {
    val minutes = session.minutes.toInt()
    val length = if (minutes < S_PER_MIN) "$minutes min" else fmt.sleep(session.minutes * S_PER_MIN)
    DayRow(
        stringResource(label, ago((nowMs - session.endMs) / HOUR_MS)),
        stringResource(R.string.daily_session, stringResource(sportName(session.sport)), length, stringResource(strainName(session.strain))),
    ) { onOpenActivity(session.id) }
    DayFacts(sessionFacts(session))
    session.shareOfUsual?.let { DayDetail(shareText(it)) }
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
    Reason.WorseReadings -> stringResource(R.string.daily_why_recovery)
    Reason.FarBelowUsual -> stringResource(R.string.daily_why_readiness_far)
    is Reason.NoRestDay -> pluralStringResource(R.plurals.daily_why_streak, reason.days, reason.days)
    is Reason.LongPause -> stringResource(R.string.daily_why_pause)
    is Reason.BusyWeek -> stringResource(R.string.daily_why_busy, reason.percentMore)
    is Reason.EnoughHard -> pluralStringResource(R.plurals.daily_why_enough, reason.count, reason.count)
    Reason.Rested -> stringResource(R.string.daily_why_rested)
}

@StringRes
internal fun sportName(sport: Sport): Int = when (sport) {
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

/** Pravidla po krátkých oddílech; výjimky a studie až na další klepnutí. */
@Suppress("FunctionNaming")
@Composable
private fun HowWeKnow() {
    var open by rememberSaveable { mutableStateOf(false) }
    var more by rememberSaveable { mutableStateOf(false) }
    if (open) {
        HorizontalDivider(Modifier.padding(top = 12.dp), color = DAY_QUIET.copy(alpha = 0.3f))
        RULES.forEach { (title, text) -> DayRule(title, text) }
        if (more) RULE_DETAILS.forEach { (title, text) -> DayRule(title, text) }
        Spacer(Modifier.height(8.dp))
        DayNote(stringResource(R.string.daily_how_not_medical))
        if (!more) DayLink(R.string.daily_how_more) { more = true }
    }
    ExplanationToggle(open) {
        open = !open
        more = false
    }
}

private val RULES = listOf(
    R.string.daily_how_effort_title to R.string.daily_how_effort,
    R.string.daily_how_rest_title to R.string.daily_how_rest,
    R.string.daily_how_less_title to R.string.daily_how_less,
    R.string.daily_how_hard_title to R.string.daily_how_hard,
)

private val RULE_DETAILS = listOf(
    R.string.daily_how_high_title to R.string.daily_how_high,
    R.string.daily_how_few_title to R.string.daily_how_few,
    R.string.daily_how_night_title to R.string.daily_how_night,
    R.string.daily_how_tempo_title to R.string.daily_how_tempo,
    R.string.daily_how_sources_title to R.string.daily_how_sources,
)
