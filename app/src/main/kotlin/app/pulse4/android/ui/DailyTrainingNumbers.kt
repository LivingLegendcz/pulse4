package app.pulse4.android.ui

import android.content.res.Resources
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import app.pulse4.analytics.RatedSession
import app.pulse4.analytics.RecoveryKind
import app.pulse4.analytics.RecoveryReading
import app.pulse4.analytics.SessionGuide
import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingOption
import app.pulse4.android.R
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.training.TargetSpec
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.HarderRun
import app.pulse4.ui.TextFit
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

private const val S_PER_MIN = 60
private const val M_PER_KM = 1000.0

private fun distance(m: Double): String = "${fmt.number(fmt.convertDistanceKm(m), 1)} ${fmt.distanceUnit()}"

@Composable
private fun distanceFact(m: Double, about: Boolean): Pair<String, String> {
    val km = distance(m)
    return stringResource(R.string.daily_fact_distance) to if (about) stringResource(R.string.daily_about, km) else km
}

@Composable
private fun paceFact(fast: Int, slow: Int): Pair<String, String> =
    stringResource(R.string.daily_fact_pace_per, fmt.distanceUnit()) to paceRange(fast, slow).substringBefore(" ")

private fun paceRange(fast: Int, slow: Int): String = "${fmt.pace(fast.toDouble()).substringBefore(" ")}–${fmt.pace(slow.toDouble())}"

@Composable
private fun lengthFact(minutes: Int, about: Boolean = false): Pair<String, String> =
    stringResource(R.string.daily_fact_length) to "$minutes min".let { if (about) stringResource(R.string.daily_about, it) else it }

/** Délka, vzdálenost a tempo návrhu do jednoho řádku sbalené karty; bez vlastních čísel prázdné. */
internal fun guideLine(res: Resources, o: TrainingOption): List<String> {
    val g = o.guide ?: return emptyList()
    val fast = g.paceFast
    val slow = g.paceSlow
    return listOfNotNull(
        // U běhu z plánu je daná vzdálenost a délka se odhaduje, jinak naopak.
        o.minutes?.let { m -> "$m min".let { if (o.planned != null) res.getString(R.string.daily_about, it) else it } },
        g.distanceM?.let { m -> distance(m).let { if (o.planned == null) res.getString(R.string.daily_about, it) else it } },
        if (fast != null && slow != null) TextFit.unbroken(paceRange(fast, slow)) else null,
    )
}

/** Čísla k navrženému volnému nebo běžnému tréninku a odkud jsou; co z vlastních dat spočítat nejde, chybí. */
@Suppress("FunctionNaming")
@Composable
internal fun GuideFacts(o: TrainingOption) {
    val g = o.guide ?: return
    val fast = g.paceFast
    val slow = g.paceSlow
    val hasPace = fast != null && slow != null
    DayFacts(
        listOfNotNull(
            o.minutes?.let { lengthFact(it, about = o.planned != null) },
            g.distanceM?.let { distanceFact(it, about = o.planned == null) },
            if (fast != null && slow != null) paceFact(fast, slow) else null,
            g.hrLow?.let { stringResource(R.string.daily_fact_hr) to "$it–${g.hrHigh}" },
        )
    )
    when {
        o.choice != TrainingChoice.RUN -> Unit
        !hasPace -> DayNote(stringResource(R.string.daily_pace_missing, SessionGuide.MIN_RUNS))
        g.paceFromHeartRate -> DayNote(stringResource(R.string.daily_pace_from_hr))
        else -> DayNote(stringResource(R.string.daily_pace_usual))
    }
}

/** Běh v tempu: celková délka, odhad vzdálenosti a tempo svižné části. */
@Suppress("FunctionNaming")
@Composable
internal fun TempoFacts(minutes: Int, thresholds: AthleteThresholds, pace: TargetSpec.Pace) = DayFacts(
    listOf(
        lengthFact(HarderRun.tempoTotalMinutes(minutes)),
        distanceFact(HarderRun.tempoDistanceM(minutes, thresholds), about = true),
        paceFact(pace.minSecPerKm, pace.maxSecPerKm),
    )
)

/** Co o proběhlé aktivitě víme: vzdálenost, tempo (na kole rychlost) a průměrný tep. */
@Composable
internal fun sessionFacts(s: RatedSession): List<Pair<String, String>> {
    val m = s.distanceM?.takeIf { it > 0.0 }
    val seconds = s.minutes * S_PER_MIN
    return listOfNotNull(
        m?.let { distanceFact(it, about = false) },
        when (s.sport) {
            Sport.RUNNING, Sport.WALKING, Sport.HIKING -> m?.let { stringResource(R.string.daily_fact_pace) to fmt.pace(seconds / it * M_PER_KM) }
            Sport.CYCLING -> m?.let { stringResource(R.string.daily_fact_speed) to fmt.speed(it / seconds) }
            else -> null
        },
        s.avgHeartRate?.let { stringResource(R.string.daily_fact_avg_hr) to "$it" },
    )
}

/** Spánek a další hodnoty regenerace: zhoršené s čísly, ostatní jen jmenovitě. */
@Composable
internal fun recoveryPoints(readings: List<RecoveryReading>): List<String> {
    val (worse, usual) = readings.partition { it.worse }
    val lines = worse.map { "${recoveryName(it.kind)}: ${stringResource(R.string.day_row, recoveryValue(it.kind, it.value), recoveryValue(it.kind, it.usual))}" }
    val names = usual.filter { it.kind != RecoveryKind.SLEEP_THREE_NIGHTS }.map { r ->
        recoveryName(r.kind).let { if (r.kind == RecoveryKind.BODY_BATTERY) it else it.replaceFirstChar(Char::lowercaseChar) }
    }
    return if (names.isEmpty()) lines else lines + stringResource(R.string.daily_recovery_fine, names.joinToString(", "))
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
    else -> stringResource(dayMetricName(METRIC_OF.getValue(kind)))
}
