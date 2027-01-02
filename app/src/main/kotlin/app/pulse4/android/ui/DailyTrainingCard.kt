package app.pulse4.android.ui

import android.content.res.Resources
import androidx.annotation.StringRes
import androidx.compose.foundation.clickable
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.DirectionsWalk
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.BodyPart
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.DailyTraining.Reason
import app.pulse4.analytics.DailyTraining.Result
import app.pulse4.analytics.PersonalLoad
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.RunKind
import app.pulse4.analytics.RunStyle
import app.pulse4.analytics.Strain
import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingLevel
import app.pulse4.analytics.TrainingOption
import app.pulse4.android.R
import app.pulse4.domain.Sport
import app.pulse4.domain.tr
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.ExerciseForm
import app.pulse4.ui.HarderRun
import app.pulse4.ui.SuggestedWorkout
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutEstimate
import app.pulse4.ui.exercises
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val HOUR_MS = 3_600_000L
private const val HOURS_AS_HOURS = 48L
private const val HOURS_PER_DAY = 24L
private const val S_PER_MIN = 60

/**
 * Karta „Dnešní trénink“: návrh na den, proč, a přepínání mezi druhy pohybu, které dnes dávají smysl. Pravidla a jejich zdroje jsou v [DailyTraining]; stav po noci bere
 * z Připravenosti a karty „Váš den“, takže jim nemůže odporovat. Sbalená ukazuje jen návrh a výběr, důvody a odeslání po klepnutí.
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
    onIllness: ChangeIllness,
    onPrepare: (WorkoutDraft) -> Unit,
) {
    val advice = result as? Result.Advice
    var open by rememberSaveable { mutableStateOf(false) }
    var picked by rememberSaveable { mutableStateOf<TrainingChoice?>(null) }
    var style by rememberSaveable { mutableStateOf<RunStyle?>(null) }
    // Nabídka se přes den mění; co v ní už není, nahradí hlavní návrh.
    val kind = advice?.options?.let { all -> all.firstOrNull { it.choice == picked } ?: mainOption(all) }
    val styles = kind?.let { HarderRun.styles(it, thresholds) }.orEmpty()
    val option = kind?.withStyle(styles, style)
    // Aktivita v hodinkách vybraná na rozbalené kartě platí i pro šipku na sbalené.
    var activity by rememberSaveable(option?.choice) { mutableStateOf<WorkoutKind?>(null) }
    val draft = if (advice == null || option == null) null else SuggestedWorkout.of(advice, option, thresholds)?.let { s -> WorkoutDraft(activity?.let(s.workout::inWatchAs) ?: watch.link.usual(s.workout)) }
    val picker: @Composable () -> Unit = {
        if (advice != null && option != null && !advice.doneToday && advice.planned == null) {
            ChoicePicker(advice.options, option.choice) { picked = it }
            if (styles.size > 1) StylePicker(styles, option.styles.first()) { style = it }
        }
    }
    DayCard(stringResource(R.string.daily_title), trainingAccent(result), option?.choice.artwork(), advice?.let { DayFold(open) { open = !open } }) {
        if (advice != null && option != null && !open) return@DayCard Column {
            AdviceBrief(advice, option, draft, thresholds, watch, picker)
            if (option.choice == TrainingChoice.REST && !advice.doneToday && advice.planned == null) MarkIllness(today, onIllness)
            if (!advice.doneToday) BriefResult(watch, offered = option.choice != TrainingChoice.REST && !advice.planTooHard)
        }
        when (result) {
            is Result.Ill -> return@DayCard IllnessBody(result, zone, today, onIllness)
            Result.NoActivities -> {
                DayHeadline(stringResource(R.string.daily_none))
                DayDetail(stringResource(R.string.daily_none_detail, DailyTraining.HISTORY_DAYS))
            }
            is Result.OldData -> {
                DayHeadline(stringResource(R.string.daily_old))
                DayDetail(stringResource(R.string.daily_old_detail, fmt.dateOf(result.lastDataMs)))
            }
            is Result.Advice -> {
                val shown = option ?: result.options.first()
                DayHeadline(stringResource(headline(result)))
                picker()
                // Co je v plánu, platí; vedle něj se ukáže návrh, jen když je plán na dnešek moc náročný.
                val planned = result.planned?.takeUnless { result.doneToday }
                if (!result.doneToday && (planned == null || result.planTooHard)) Suggestion(result, shown, thresholds, zone, today)
                planned?.let { DayDetail(plannedText(it, result.planTooHard)) }
                DailyTrainingActions(result, draft, watch, { k -> activity = k; draft?.let { watch.link.onActivity(it.workout, k) } }, onPrepare)
                AdviceReasons(result, zone, today, onOpenActivity)
            }
        }
        MarkIllness(today, onIllness)
        HowWeKnow()
    }
}

internal fun trainingAccent(result: Result): Color = when {
    result is Result.Ill -> DAY_BELOW
    result !is Result.Advice -> DAY_QUIET
    result.doneToday || result.level >= TrainingLevel.REGULAR || result.reasons.all { it is Reason.ByPlan } -> DAY_CALM
    else -> DAY_BELOW
}

/** Co karta nabízí, dokud si člověk nevybere jinak; totéž ukazuje widget na ploše. */
internal fun mainOption(options: List<TrainingOption>): TrainingOption = options.firstOrNull { it.available } ?: options.first()

internal fun TrainingOption.withStyle(styles: List<RunStyle>, picked: RunStyle? = null) = copy(styles = listOfNotNull(picked?.takeIf { it in styles } ?: styles.firstOrNull()))

/** Druhy pohybu na dnešek v jednom řádku, aby karta zůstala krátká; první je hlavní návrh. */
@Suppress("FunctionNaming")
@Composable
private fun ChoicePicker(options: List<TrainingOption>, selected: TrainingChoice, onPick: (TrainingChoice) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 8.dp).horizontalScroll(rememberScrollState()).selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        options.forEach { o -> KindChip(choiceName(o.choice, o.sport), choiceLook(o.choice), o.choice == selected) { onPick(o.choice) } }
    }
}

/** Podoby náročnějšího běhu; bez ikon, ať je vidět, že patří pod vybraný druh. */
@OptIn(ExperimentalLayoutApi::class)
@Suppress("FunctionNaming")
@Composable
private fun StylePicker(styles: List<RunStyle>, selected: RunStyle, onPick: (RunStyle) -> Unit) {
    val accent = choiceLook(TrainingChoice.RUN).accent
    FlowRow(Modifier.fillMaxWidth().padding(bottom = 8.dp).selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        styles.forEach { s ->
            val on = s == selected
            val shape = RoundedCornerShape(11.dp)
            Text(
                stringResource(styleName(s)),
                Modifier.clip(shape).border(1.dp, if (on) accent else Color.White.copy(alpha = 0.10f), shape).selectable(on, role = Role.RadioButton) { onPick(s) }.padding(horizontal = 12.dp, vertical = 9.dp),
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.ExtraBold, color = if (on) accent else Color(0xFFCBD5E1), maxLines = 1,
            )
        }
    }
}

@StringRes
private fun styleName(s: RunStyle): Int = when (s) {
    RunStyle.TEMPO -> R.string.daily_style_tempo
    RunStyle.INTERVALS -> R.string.daily_style_intervals
    RunStyle.SPRINTS -> R.string.daily_style_sprints
}

private val KINDS = mapOf(
    TrainingChoice.RUN to WorkoutKind.RUN, TrainingChoice.RIDE to WorkoutKind.RIDE, TrainingChoice.STRENGTH to WorkoutKind.STRENGTH,
    TrainingChoice.CARDIO to WorkoutKind.CARDIO, TrainingChoice.SWIM to WorkoutKind.SWIM, TrainingChoice.MOBILITY to WorkoutKind.MOBILITY,
)

@Composable
internal fun choiceName(c: TrainingChoice, sport: Sport = Sport.WALKING): String = choiceName(LocalResources.current, c, sport)

internal fun choiceName(res: Resources, c: TrainingChoice, sport: Sport): String =
    KINDS[c]?.title ?: res.getString(if (c == TrainingChoice.REST) R.string.daily_pause else sportName(sport))

internal fun choiceLook(c: TrainingChoice): WorkoutLook =
    KINDS[c]?.look()
        ?: if (c == TrainingChoice.REST) WorkoutLook(Icons.Outlined.Bedtime, Color(0xFF93C5FD), R.drawable.img_nordic_wellness_hero) else WorkoutLook(Icons.AutoMirrored.Outlined.DirectionsWalk, Color(0xFFA3E635), R.drawable.img_alpine_trail_hero)

/** Sbalená karta: návrh jedním řádkem a jen to, bez čeho by zavedl (stará data, náročnější plán). */
@Suppress("FunctionNaming")
@Composable
private fun AdviceBrief(advice: Result.Advice, option: TrainingOption, draft: WorkoutDraft?, thresholds: AthleteThresholds, watch: WatchDelivery, picker: @Composable () -> Unit) {
    DayHeadline(stringResource(headline(advice)))
    picker()
    val res = LocalResources.current
    if (!advice.doneToday) {
        briefReasons(res, advice).forEach { DayDetail(it) }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Column(Modifier.weight(1f)) { DayDetail(briefSuggestion(res, advice, option, thresholds)) }
            BriefSend(advice, draft, watch)
        }
        // Jen jiná než vlastní aktivita, aby šipka neposlala trénink jinam, než člověk čeká.
        (advice.planned?.let { watch.planned?.workout } ?: draft?.workout)?.takeIf { watch.link.garmin && it.watchKind != it.kind }?.activityInWatch()
            ?.let { DayDetail(tr("V hodinkách: ${it.title}", "On the watch: ${it.title}")) }
    }
    StaleText(advice)
    advice.planned?.takeIf { advice.planTooHard && !advice.doneToday }?.let { DayDetail(plannedText(it, tooHard = true)) }
}

/** Co dnes: trénink z vlastního plánu, pokud se na dnešek hodí, jinak návrh. Přesně to pošle tlačítko vedle. */
internal fun briefSuggestion(res: Resources, advice: Result.Advice, option: TrainingOption, thresholds: AthleteThresholds): String {
    val facts = guideLine(res, option)
    val planned = advice.planned?.takeUnless { advice.planTooHard }
    return when {
        planned != null -> res.getString(R.string.daily_planned, planned.name)
        facts.isEmpty() || option.choice == TrainingChoice.CARDIO -> suggestionText(res, option, thresholds)
        else -> (listOf(res.getString(option.planned?.let { runName(it) } ?: sportName(option.sport))) + facts).joinToString(" · ")
    }
}

/** Proč dnes pauza nebo návrat po nemoci; jiné důvody na sbalené kartě nejsou. */
internal fun briefReasons(res: Resources, advice: Result.Advice): List<String> = listOfNotNull(
    if (advice.level == TrainingLevel.REST) restBecause(res, advice.reasons) else null,
    advice.reasons.firstNotNullOfOrNull { it as? Reason.AfterIllness }?.let { reasonText(res, it, advice.level) },
)

/** Proč zrovna takhle; je až pod návrhem a tlačítky. */
@Suppress("FunctionNaming")
@Composable
private fun AdviceReasons(advice: Result.Advice, zone: ZoneId, today: LocalDate, onOpenActivity: (String) -> Unit) {
    val nowMs = System.currentTimeMillis()
    val res = LocalResources.current
    Spacer(Modifier.height(8.dp))
    SessionRow(R.string.daily_last, advice.last, nowMs, onOpenActivity)
    val deciding = advice.reasons.firstNotNullOfOrNull { it as? Reason.Recovering }?.session?.takeIf { it.id != advice.last.id }
    deciding?.let { SessionRow(R.string.daily_deciding, it, nowMs, onOpenActivity) }
    val shown = advice.reasons.filterNot { advice.doneToday && it == Reason.Rested }
    DayPoints(
        stringResource(R.string.daily_decided),
        shown.map { reasonText(res, it, advice.level) } + (if (advice.doneToday) emptyList() else recoveryPoints(advice.recovery)) + uncertain(advice, deciding),
    )
    advice.regularFromMs?.let { DayDetail(whenText(R.string.daily_from, it, zone, today)) }
    StaleText(advice)
    Spacer(Modifier.height(8.dp))
}

@Composable
private fun whenText(@StringRes text: Int, ms: Long, zone: ZoneId, today: LocalDate): String {
    val day = when (Instant.ofEpochMilli(ms).atZone(zone).toLocalDate()) {
        today -> R.string.daily_today
        today.plusDays(1) -> R.string.daily_tomorrow
        else -> R.string.daily_after_tomorrow
    }
    return stringResource(text, stringResource(day), fmt.hourMinute(ms))
}

@StringRes
internal fun headline(advice: Result.Advice): Int = when {
    advice.doneToday -> R.string.daily_done
    else -> advice.options.firstNotNullOfOrNull { it.planned }?.let { runHeadline(it.kind) } ?: when (advice.level) {
        TrainingLevel.REST -> R.string.daily_rest
        TrainingLevel.LIGHT -> R.string.daily_light
        TrainingLevel.REGULAR -> R.string.daily_regular
        TrainingLevel.HARD -> R.string.daily_hard
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Suggestion(advice: Result.Advice, o: TrainingOption, thresholds: AthleteThresholds, zone: ZoneId, today: LocalDate) {
    DayDetail(suggestionText(LocalResources.current, o, thresholds))
    HarderRun.tempoMinutes(o, thresholds)?.let { return TempoDetails(it, thresholds) }
    o.styles.firstOrNull()?.let { return FastRunDetails(it, thresholds) }
    GuideFacts(o)
    o.maxRunM?.let { m ->
        DayNote(stringResource(R.string.daily_max_run, "${fmt.number(fmt.convertDistanceKm(m), 0)} ${fmt.distanceUnit()}"))
    }
    when (val why = o.why) {
        is TrainingOption.Why.TooSoon -> DayNote(whenText(R.string.daily_strength_from, why.fromMs, zone, today))
        is TrainingOption.Why.Alternate -> DayNote(stringResource(if (why.trained == BodyPart.UPPER) R.string.daily_strength_after_upper else R.string.daily_strength_after_legs))
        TrainingOption.Why.LegsRest -> DayNote(stringResource(R.string.daily_strength_legs_rest))
        TrainingOption.Why.NewToYou -> DayNote(stringResource(R.string.daily_new_to_you))
        TrainingOption.Why.NotRested, TrainingOption.Why.AfterIllness, null -> Unit
    }
    ExerciseList(o, thresholds)
}

/** Z jakých cviků se návrh skládá; u běhu, kola, plavání a chůze se neukáže. */
@Suppress("FunctionNaming")
@Composable
private fun ExerciseList(o: TrainingOption, thresholds: AthleteThresholds) {
    val workout = SuggestedWorkout.of(o, thresholds)?.workout ?: return
    val count = workout.nodes.firstNotNullOfOrNull { (it as? WorkoutNode.Repeat)?.count }
    val title = when {
        count == null -> stringResource(R.string.daily_exercises)
        o.choice == TrainingChoice.STRENGTH -> pluralStringResource(R.plurals.daily_sets, count, count)
        else -> pluralStringResource(R.plurals.daily_rounds, count, count)
    }
    DaySection(title)
    workout.exercises().forEach { e ->
        val name = ExerciseCatalog.title(e)
        ExerciseInfo(e) { open ->
            Row(Modifier.fillMaxWidth().clickable(onClick = open), verticalAlignment = Alignment.CenterVertically) {
                Text(listOfNotNull(name, e.weightG?.let { "${ExerciseForm.kilograms(it)} kg" }).joinToString(" · "), Modifier.weight(1f).padding(vertical = 4.dp), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFCBD5E1))
                ExerciseInfoIcon(name, open)
            }
        }
    }
    if (o.choice == TrainingChoice.STRENGTH) DayNote(stringResource(R.string.daily_strength_reserve))
}

/** Návrh jednou větou. */
private fun suggestionText(res: Resources, o: TrainingOption, thresholds: AthleteThresholds): String {
    HarderRun.tempoMinutes(o, thresholds)?.let { return tempoText(res, it, thresholds) }
    val sport = res.getString(sportName(o.sport))
    val minutes = o.minutes
    val light = o.level == TrainingLevel.LIGHT
    return when (o.choice) {
        TrainingChoice.RUN, TrainingChoice.RIDE, TrainingChoice.WALK -> when {
            o.planned?.kind == RunKind.RACE -> res.getString(R.string.run_plan_race_tip, planDistance(o.planned?.meters ?: 0))
            o.styles.isNotEmpty() -> workoutLine(o, thresholds).orEmpty()
            o.level == TrainingLevel.HARD -> res.getString(R.string.daily_do_hard, sport)
            minutes == null || o.guide != null -> res.getString(if (light) R.string.daily_do_light else R.string.daily_do_regular, sport)
            else -> res.getString(if (light) R.string.daily_do_light_min else R.string.daily_do_regular_min, sport, minutes)
        }
        TrainingChoice.REST -> res.getString(R.string.daily_do_rest)
        else -> workoutLine(o, thresholds)
            ?: res.getString(
                when (o.why) {
                    TrainingOption.Why.NotRested -> R.string.daily_strength_not_rested
                    TrainingOption.Why.AfterIllness -> R.string.daily_strength_after_illness
                    else -> R.string.daily_strength_wait
                }
            )
    }
}

private fun workoutLine(o: TrainingOption, t: AthleteThresholds): String? =
    SuggestedWorkout.of(o, t)?.workout?.let { w -> listOfNotNull(w.name, WorkoutEstimate.of(w, t).text).joinToString(" · ") }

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
private fun StaleText(advice: Result.Advice) {
    advice.eased?.takeUnless { advice.doneToday }?.let { DayDetail(stringResource(R.string.run_plan_eased, runText(it).replaceFirstChar(Char::lowercaseChar))) }
    advice.staleSinceMs?.let { DayDetail(stringResource(R.string.daily_stale, fmt.dateOf(it))) }
}

@Composable
private fun plannedText(planned: DailyTraining.Planned, tooHard: Boolean) = stringResource(if (tooHard) R.string.daily_planned_hard else R.string.daily_planned, planned.name)

@Suppress("FunctionNaming")
@Composable
private fun SessionRow(@StringRes label: Int, session: RatedSession, nowMs: Long, onOpenActivity: (String) -> Unit) {
    val minutes = session.minutes.toInt()
    val length = if (minutes < S_PER_MIN) "$minutes min" else fmt.sleep(session.minutes * S_PER_MIN)
    DayRow(
        stringResource(label, ago(LocalResources.current, (nowMs - session.endMs) / HOUR_MS)),
        stringResource(R.string.daily_session, stringResource(sportName(session.sport)), length, stringResource(strainName(session.strain))),
    ) { onOpenActivity(session.id) }
    DayFacts(sessionFacts(session))
    session.shareOfUsual?.let { DayDetail(shareText(it)) }
}

private fun ago(res: Resources, hours: Long): String = when {
    hours < 1 -> res.getString(R.string.daily_ago_now)
    hours < HOURS_AS_HOURS -> res.getQuantityString(R.plurals.daily_ago_hours, hours.toInt(), hours.toInt())
    else -> (hours / HOURS_PER_DAY).toInt().let { res.getQuantityString(R.plurals.daily_ago_days, it, it) }
}

/** Proč pauza, v jedné až dvou větách pro sbalenou kartu. */
private fun restBecause(res: Resources, reasons: List<Reason>): String = reasons.map { r ->
    if (r is Reason.Recovering) res.getString(R.string.daily_rest_after, ago(res, r.hours)) else reasonText(res, r, TrainingLevel.REST)
}.joinToString(" ")

private fun reasonText(res: Resources, reason: Reason, level: TrainingLevel): String = when (reason) {
    is Reason.Recovering -> res.getString(
        when {
            level == TrainingLevel.REGULAR -> R.string.daily_why_wait_hard
            reason.session.strain == Strain.HARD -> R.string.daily_why_hard
            else -> R.string.daily_why_moderate
        }
    )
    is Reason.BelowUsual -> res.getString(if (reason.byReadiness) R.string.daily_why_readiness else R.string.daily_why_night)
    Reason.WorseReadings -> res.getString(R.string.daily_why_recovery)
    Reason.FarBelowUsual -> res.getString(R.string.daily_why_readiness_far)
    is Reason.PoorSleep -> res.getString(if (reason.lastNight) R.string.daily_why_sleep else R.string.daily_why_sleep_three)
    Reason.HardDaysInRow -> res.getString(R.string.daily_why_hard_row)
    is Reason.AfterIllness -> res.getString(R.string.daily_why_illness, reason.progress.day, reason.progress.of)
    is Reason.NoRestDay -> res.getQuantityString(R.plurals.daily_why_streak, reason.days, reason.days)
    is Reason.LongPause -> res.getString(R.string.daily_why_pause)
    is Reason.BusyWeek -> res.getString(R.string.daily_why_busy, reason.percentMore)
    is Reason.EnoughHard -> res.getQuantityString(R.plurals.daily_why_enough, reason.count, reason.count)
    is Reason.ByPlan -> res.getString(if (reason.run == null) R.string.run_plan_why_off else R.string.run_plan_why)
    Reason.Rested -> res.getString(R.string.daily_why_rested)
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
    R.string.daily_how_pause_title to R.string.daily_how_pause,
    R.string.daily_how_less_title to R.string.daily_how_less,
    R.string.daily_how_hard_title to R.string.daily_how_hard,
)

private val RULE_DETAILS = listOf(
    R.string.daily_how_high_title to R.string.daily_how_high,
    R.string.daily_how_illness_title to R.string.daily_how_illness,
    R.string.daily_how_few_title to R.string.daily_how_few,
    R.string.daily_how_night_title to R.string.daily_how_night,
    R.string.daily_how_tempo_title to R.string.daily_how_tempo,
    R.string.daily_how_sprints_title to R.string.daily_how_sprints,
    R.string.daily_how_strength_title to R.string.daily_how_strength,
    R.string.daily_how_sources_title to R.string.daily_how_sources,
)
