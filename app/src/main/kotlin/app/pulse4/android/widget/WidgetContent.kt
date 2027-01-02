package app.pulse4.android.widget

import android.content.res.Resources
import androidx.compose.ui.graphics.Color
import app.pulse4.analytics.DailyTraining
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.Readiness
import app.pulse4.analytics.TrainingLevel
import app.pulse4.android.R
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.data.WidgetDetail
import app.pulse4.android.data.toDomain
import app.pulse4.android.ui.DAY_QUIET
import app.pulse4.android.ui.DailyTrainingLoader
import app.pulse4.android.ui.RunRecordsLoader
import app.pulse4.android.ui.briefReasons
import app.pulse4.android.ui.briefSuggestion
import app.pulse4.android.ui.choiceName
import app.pulse4.android.ui.dayMetricName
import app.pulse4.android.ui.dayMetricValue
import app.pulse4.android.ui.fmt
import app.pulse4.android.ui.headline
import app.pulse4.android.ui.loadReadinessInputs
import app.pulse4.android.ui.mainOption
import app.pulse4.android.ui.nearText
import app.pulse4.android.ui.nightAccent
import app.pulse4.android.ui.nightHeadline
import app.pulse4.android.ui.nightText
import app.pulse4.android.ui.progressFacts
import app.pulse4.android.ui.progressHeadline
import app.pulse4.android.ui.stepsSyncedMs
import app.pulse4.android.ui.toThresholdSession
import app.pulse4.android.ui.trainingAccent
import app.pulse4.android.ui.withStyle
import app.pulse4.domain.MetricType
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.DayProgress
import app.pulse4.ui.DayStage
import app.pulse4.ui.DaySummaries
import app.pulse4.ui.DaySummary
import app.pulse4.ui.DayVerdict
import app.pulse4.ui.HarderRun
import app.pulse4.ui.TextFit
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** Jedna část widgetu: nadpis karty, její zpráva a podrobnosti od nejdůležitější; klepnutí otevře [route]. */
internal data class WidgetSection(val title: String, val headline: String, val details: List<String>, val accent: Color, val route: String)

/** Stejný podklad, ze kterého kreslí karty „Váš den“ a „Dnešní trénink“. */
internal class WidgetState(
    val today: LocalDate,
    val summary: DaySummary,
    val progress: DayProgress?,
    val readinessLowered: Boolean,
    val training: DailyTraining.Result,
    val thresholds: AthleteThresholds,
) {
    companion object {
        /** Čte databázi; volejte mimo hlavní vlákno. */
        fun load(db: AppDatabase, settings: Settings, zone: ZoneId, nowMs: Long): WidgetState {
            val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
            val rows = (DaySummaries.TYPES + MetricType.STRESS)
                .flatMap { db.observations().forTypeInRange(it.name, DaySummaries.firstDay(today).toString(), today.toString()) }.map { it.toDomain() }
            val efforts = RunRecordsLoader.remembered(settings)
            return WidgetState(
                today = today,
                summary = DaySummaries.of(rows, today),
                progress = DayProgress.of(rows, DailyTrainingLoader.activitiesOf(db, today, zone), nowMs, zone, stepsSyncedMs(db)).takeIf { it.stage != DayStage.MORNING },
                readinessLowered = Readiness.evaluate(loadReadinessInputs(db, today)).lowered,
                training = DailyTrainingLoader.load(db, settings, zone, nowMs).training,
                thresholds = AthleteThresholds.of(settings.trainingThresholdPaceS, settings.trainingFtpW, db.activities().allSummariesNow().map { it.toThresholdSession(efforts[it.id].orEmpty()) }, nowMs, settings.equipment),
            )
        }
    }
}

/**
 * Texty widgetu. Nadpisy i čísla berou z karet v aplikaci, aby jim widget nemohl odporovat. Plochu vidí i lidé kolem,
 * proto jde ubrat: [WidgetDetail.WORDS] je bez čísel, důvodů a názvů hodnot, [WidgetDetail.TRAINING] bez zmínky o noci
 * a dni. Nemoc se jmenuje jen ve [WidgetDetail.NUMBERS], jinde je to pauza.
 */
internal class WidgetTexts(private val res: Resources, private val detail: WidgetDetail) {
    private val numbers = detail == WidgetDetail.NUMBERS

    /** Datum u prvního nadpisu prozradí, kdyby telefon widget delší dobu neobnovil. */
    fun of(state: WidgetState): List<WidgetSection> =
        listOfNotNull(if (detail == WidgetDetail.TRAINING) null else day(state), training(state))
            .mapIndexed { i, s -> if (i == 0) s.copy(title = "${s.title} · ${fmt.date(state.today)}") else s }

    /** Aplikace ještě není nastavená, čeká na rodiče nebo na obnovu klíče. */
    fun setupNeeded(): List<WidgetSection> =
        listOf(WidgetSection(res.getString(R.string.app_name), res.getString(R.string.widget_setup), listOf(res.getString(R.string.widget_setup_detail)), DAY_QUIET, ROUTE_DAY))

    private fun day(state: WidgetState): WidgetSection {
        val night = state.summary.night
        val lowered = state.readinessLowered
        val nightLine = res.getString(nightHeadline(night, lowered))
        val progress = state.progress
        val details = when {
            progress == null -> if (numbers) nightDetails(night, lowered) else emptyList()
            numbers -> listOf(
                progressFacts(res, progress).joinToString(" · ") { (name, value) -> TextFit.unbroken("$name $value") }.replaceFirstChar(Char::uppercaseChar),
                nightText(res, night, lowered),
            )
            else -> listOf(nightLine)
        }
        // „Jak zatím jde den“ bez čísel pod sebou nic neříká; dokud není co hodnotit, zůstává nadpisem noc.
        val underway = progress?.verdict == DayVerdict.UNDERWAY && (night is NightDeviation.Result.Day || !numbers)
        val headline = progress?.takeUnless { underway }?.let { res.getString(progressHeadline(it.verdict)) } ?: nightLine
        return WidgetSection(res.getString(R.string.day_title), headline, details.filter { it.isNotBlank() && it != headline }, nightAccent(night), ROUTE_DAY)
    }

    private fun nightDetails(night: NightDeviation.Result<MetricType>, lowered: Boolean): List<String> = when (night) {
        is NightDeviation.Result.Day -> {
            val rows = night.differing.map { "${res.getString(dayMetricName(it.key))}: ${res.getString(R.string.day_row, dayMetricValue(it.key, it.today), dayMetricValue(it.key, it.usual))}" }
            val near = night.nearWorse?.let { nearText(res, it) }
            (rows + listOfNotNull(near)).ifEmpty { listOf(res.getString(if (lowered) R.string.day_slightly_worse else R.string.day_usual_detail)) }
        }
        is NightDeviation.Result.Learning -> listOf(res.getString(R.string.day_learning_detail, night.days, NightDeviation.MIN_HISTORY))
        NightDeviation.Result.WaitingForNight, NightDeviation.Result.NoData -> emptyList()
    }

    private fun training(state: WidgetState): WidgetSection {
        val (headline, details) = when (val t = state.training) {
            is DailyTraining.Result.Ill -> if (numbers) R.string.daily_ill to emptyList() else R.string.daily_rest to emptyList()
            DailyTraining.Result.NoActivities -> R.string.daily_none to emptyList()
            is DailyTraining.Result.OldData -> R.string.daily_old to listOf(res.getString(R.string.daily_old_detail, fmt.dateOf(t.lastDataMs)))
            is DailyTraining.Result.Advice -> headline(t) to adviceDetails(t, state.thresholds)
        }
        return WidgetSection(res.getString(R.string.daily_title), res.getString(headline), details, trainingAccent(state.training), ROUTE_TRAINING)
    }

    private fun adviceDetails(advice: DailyTraining.Result.Advice, thresholds: AthleteThresholds): List<String> {
        val stale = advice.staleSinceMs?.let { res.getString(R.string.daily_stale, fmt.dateOf(it)) }
        if (advice.doneToday) return listOfNotNull(stale)
        val option = mainOption(advice.options).let { it.withStyle(HarderRun.styles(it, thresholds)) }
        val planned = advice.planned
        val suggestion = when {
            numbers -> listOfNotNull(briefSuggestion(res, advice, option, thresholds), planned?.takeIf { advice.planTooHard }?.let { res.getString(R.string.daily_planned_hard, it.name) }) + briefReasons(res, advice)
            planned != null && !advice.planTooHard -> listOf(res.getString(R.string.widget_planned))
            advice.level == TrainingLevel.REST -> emptyList()
            else -> listOf(choiceName(res, option.choice, option.sport))
        }
        return listOfNotNull(stale) + suggestion
    }

    private companion object {
        const val ROUTE_DAY = "today"
        const val ROUTE_TRAINING = "training"
    }
}
