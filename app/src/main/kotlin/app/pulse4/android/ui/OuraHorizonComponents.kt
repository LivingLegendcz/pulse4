package app.pulse4.android.ui

import app.pulse4.domain.ActivityKinds
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import androidx.compose.ui.res.stringResource
import androidx.annotation.DrawableRes
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.analytics.Readiness
import app.pulse4.android.R
import app.pulse4.android.data.ActivitySummaryRow
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.effectiveDurationS
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.domain.Tr
import app.pulse4.domain.czechName
import app.pulse4.domain.tr
import app.pulse4.ui.Fmt
import app.pulse4.ui.MetricSeries
import java.time.LocalTime
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.launch

/**
 * 4 klíčové pilíře holistického monitoringu s bohatými fotografickými a procedurálními světy.
 */
enum class OuraPillar(
    private val titleText: Tr,
    private val shortTitleText: Tr,
    val primaryColor: Color,
    val secondaryColor: Color,
    val glowColor: Color,
    val icon: ImageVector,
    @DrawableRes val artworkRes: Int,
    @DrawableRes val secondaryArtworkRes: Int,
    val widgetKeys: List<String>
) {
    READINESS(
        titleText = Tr("Připravenost", "Readiness"),
        shortTitleText = Tr("Připravenost", "Readiness"),
        primaryColor = Color(0xFF2DD4BF),    // Electric Opal / Teal
        secondaryColor = Color(0xFF38BDF8),  // Glacier Cyan
        glowColor = Color(0xFF0D9488),
        icon = PulseIcons.Hrv,
        artworkRes = R.drawable.img_nordic_wellness_hero,
        secondaryArtworkRes = R.drawable.img_motif_hrv_autonomic,
        widgetKeys = listOf("hrv", "rhr", "bb", "stress", "spo2", "respiration")
    ),
    SLEEP(
        titleText = Tr("Spánek", "Sleep"),
        shortTitleText = Tr("Spánek", "Sleep"),
        primaryColor = MetricPalette.SleepDuration,
        secondaryColor = Color(0xFFC084FC),  // Cosmic Violet
        glowColor = Color(0xFF4F46E5),
        icon = PulseIcons.Sleep,
        artworkRes = R.drawable.img_motif_sleep_night,
        secondaryArtworkRes = R.drawable.img_nordic_wellness_hero,
        widgetKeys = listOf("sleep", "hrv", "rhr", "spo2", "respiration")
    ),
    ACTIVITY(
        titleText = Tr("Aktivita", "Activity"),
        shortTitleText = Tr("Aktivita", "Activity"),
        primaryColor = Color(0xFFF59E0B),    // Solar Amber
        secondaryColor = Color(0xFFFB7185),  // Coral Ember
        glowColor = Color(0xFFD97706),
        icon = PulseIcons.Steps,
        artworkRes = R.drawable.img_alpine_trail_hero,
        secondaryArtworkRes = R.drawable.img_motif_running_stride,
        widgetKeys = listOf("steps", "distance", "calories", "active_calories", "floors", "ascent", "intensity", "altitude", "bb", "stress")
    ),
    BODY(
        titleText = Tr("Tělo a cévy", "Body and arteries"),
        shortTitleText = Tr("Tělo", "Body"),
        primaryColor = Color(0xFF38BDF8),    // Glacier Blue
        secondaryColor = Color(0xFF2DD4BF),  // Jade
        glowColor = Color(0xFF0284C7),
        icon = PulseIcons.BodyComposition,
        artworkRes = R.drawable.img_motif_body_water,
        secondaryArtworkRes = R.drawable.img_motif_body_silhouette,
        widgetKeys = listOf("weight", "body_fat", "muscle", "body_water", "bone", "visceral_fat", "pwv", "vascular_age", "bmr", "metabolic_age", "ecg")
    ),
    ;

    val title: String get() = titleText()
    val shortTitle: String get() = shortTitleText()
}

enum class OuraRating(private val labelText: Tr, val color: Color) {
    OPTIMAL(Tr("Optimální", "Optimal"), Color(0xFF10B981)),
    GOOD(Tr("Dobré", "Good"), Color(0xFF2DD4BF)),
    FAIR(Tr("Přijatelné", "Fair"), Color(0xFFF59E0B)),
    ATTENTION(Tr("Odpočinek", "Rest"), Color(0xFFEF4444)),
    NO_DATA(Tr("Bez dat", "No data"), MutedText),
    ;

    val label: String get() = labelText()
}

data class OuraContributor(
    val name: String,
    val value: String,
    val rating: OuraRating,
    val progress: Float,
    val metricType: MetricType? = null,
    val note: String? = null
)

data class ActivityProgressBreakdown(
    /** Body za dnešní kroky: 10 000 kroků = 60 b., nad 10 000 bonus až +10 b. (max 70 b.). */
    val stepsPoints: Int,
    /** Body za dnešní aktivity dle fyziologické náročnosti (max 50 b.; dýchání/relax max 0–1 b.). */
    val activitiesPoints: Int,
    val stepsCount: Int?,
    val activityCount: Int,
    val totalScore: Int,
)

data class OuraPillarState(
    val pillar: OuraPillar,
    val score: Int?,
    val rating: OuraRating?,
    val deltaLabel: String,
    val narrative: String,
    val contributors: List<OuraContributor>,
    /** Real measured value shown in the ring instead of a score when the pillar has no score (e.g. body weight). */
    val displayValue: String? = null,
    /** Optional pill label overriding [OuraRating.label] (e.g. Aktivita uses "Nízká" instead of "Odpočinek"). */
    val ratingLabel: String? = null,
    /** Breakdown shown as a visual progress bar under the Aktivita ring. */
    val activityProgress: ActivityProgressBreakdown? = null,
    /** How the pillar value is calculated (revealed on tap). */
    val explanation: PillarExplanation? = null,
)

/**
 * Výpočet 4 pilířů z reálných Garmin & Withings dat.
 */
object OuraScoreCalculator {
    private const val ACTIVITY_DAY_CLOSES_HOUR = 20

    private val PASSIVE_ACTIVITY_KEYWORDS = listOf(
        "dých", "dych", "breath", "meditac", "meditat", "relax", "stretching", "protaž", "protaz"
    )

    /**
     * Ohodnotí fyziologickou náročnost jedné dnešní aktivity (0..50 bodů).
     * Dýchací/relaxační aktivity posouvají lištu minimálně (0–1 bod); náročné tréninky přidají až ~45–50 b.
     */
    internal fun scoreActivityEffort(act: ActivitySummaryRow): Double {
        val titleLow = (act.title ?: "").lowercase()
        val load = act.trainingLoad?.takeIf { it.isFinite() && it > 0.0 }
        val aero = act.aerobicTe?.takeIf { it.isFinite() && it > 0.0 }
        val anaero = act.anaerobicTe?.takeIf { it.isFinite() && it > 0.0 }
        val kcal = act.caloriesKcal?.takeIf { it.isFinite() && it > 0.0 }
        val mins = (act.effectiveDurationS() ?: 0.0).coerceAtLeast(0.0) / 60.0
        val hr = act.avgHeartRate

        val isPassive = ActivityKinds.isResting(act.kind()) || PASSIVE_ACTIVITY_KEYWORDS.any { it in titleLow }
        val isVeryLightOther = act.sport == Sport.OTHER.name &&
            (load == null || load <= 5.0) &&
            (aero == null || aero < 0.6) &&
            (kcal == null || kcal < 40.0)

        if (isPassive && (load == null || load <= 8.0) && (aero == null || aero < 0.8)) {
            return if (mins >= 5.0) 1.0 else 0.0
        }
        if (isVeryLightOther) {
            return if (mins >= 10.0) 1.0 else 0.0
        }

        val rawPoints = when {
            load != null -> (load / 2.5).coerceIn(0.0, 50.0)
            aero != null || anaero != null -> {
                val mainTe = maxOf(aero ?: 0.0, anaero ?: 0.0)
                val secTe = minOf(aero ?: 0.0, anaero ?: 0.0)
                ((mainTe + 0.35 * secTe) * 11.0).coerceIn(0.0, 48.0)
            }
            kcal != null -> (kcal / 14.0).coerceIn(0.0, 45.0)
            mins > 0.0 -> {
                val hrFactor = when {
                    hr == null -> 0.55
                    hr < 95 -> 0.20
                    hr < 120 -> 0.50
                    hr < 145 -> 0.85
                    else -> 1.15
                }
                (mins * 0.55 * hrFactor).coerceIn(0.0, 45.0)
            }
            else -> 0.0
        }

        // Chůze se už z velké části promítá v krocích, takže přidává jen mírnější bonus za delší/svižný pochod.
        val sportMultiplier = if (act.sport == Sport.WALKING.name) 0.45 else 1.0
        return (rawPoints * sportMultiplier).coerceIn(0.0, 50.0)
    }

    /**
     * Výpočet denního skóre Aktivity (0–100):
     * - 0 kroků a 0 aktivit = 0 bodů (žádné umělé minimum).
     * - 10 000 kroků = pevných 60 bodů; nad 10 000 kroků jemný bonus až +10 bodů (max 70 b. jen z kroků).
     * - Dnešní aktivity přidávají až +50 bodů podle skutečné náročnosti.
     */
    internal fun calculateActivityBreakdown(
        todaySteps: Double?,
        todayActivities: List<ActivitySummaryRow>,
    ): ActivityProgressBreakdown? {
        if (todaySteps == null && todayActivities.isEmpty()) return null
        val steps = (todaySteps ?: 0.0).coerceAtLeast(0.0)
        val baseStepsPts = (steps / 10_000.0).coerceAtMost(1.0) * 60.0
        val extraStepsPts = ((steps - 10_000.0).coerceAtLeast(0.0) / 5_000.0).coerceAtMost(1.0) * 10.0
        val stepsPts = kotlin.math.round(baseStepsPts + extraStepsPts).toInt().coerceIn(0, 70)

        val actPts = kotlin.math.round(
            todayActivities.sumOf { scoreActivityEffort(it) }.coerceAtMost(50.0)
        ).toInt().coerceIn(0, 50)

        val total = (stepsPts + actPts).coerceIn(0, 100)
        return ActivityProgressBreakdown(
            stepsPoints = stepsPts,
            activitiesPoints = actPts,
            stepsCount = todaySteps?.toInt()?.coerceAtLeast(0),
            activityCount = todayActivities.size,
            totalScore = total,
        )
    }

    /** Kroky s tvarem po číslovce (H2-09): „1 krok“, „3 kroky“, „8 432 kroků“. */
    private fun stepsText(steps: Int, fmt: Fmt): String =
        "${fmt.number(steps.toDouble(), 0)} ${app.pulse4.ui.CzechPlural.word(steps, "krok", "kroky", "kroků", "step", "steps")}"

    /** Před [ACTIVITY_DAY_CLOSES_HOUR]. hodinou se málo pohybu ještě nehodnotí jako špatný den (kroky teprve přibývají). */
    internal fun isActivityDayOpen(now: LocalTime): Boolean = now.hour < ACTIVITY_DAY_CLOSES_HOUR

    /** [dayStillOpen]: nízké skóre aktivity se neoznačí červeně, dokud den neskončil (viz [isActivityDayOpen]). */
    fun calculate(
        seriesByType: Map<MetricType, MetricSeries>,
        todaySleepScore: Double?,
        latestWeightObs: MetricObservation?,
        latestEcgObs: MetricObservation?,
        fmt: Fmt,
        todayActivities: List<ActivitySummaryRow> = emptyList(),
        readiness: Readiness.Inputs = Readiness.Inputs.NONE,
        dayStillOpen: Boolean = false,
    ): Map<OuraPillar, OuraPillarState> {
        val sleepSeries = seriesByType[MetricType.SLEEP_DURATION]
        val stepsSeries = seriesByType[MetricType.STEPS]

        val todaySleepS = sleepSeries?.values?.lastOrNull()
        val usualSleepS = sleepSeries?.usual?.median
        val todaySteps = stepsSeries?.values?.lastOrNull()

        // 1. PŘIPRAVENOST: odchylky od vlastní základny za pevné okno ([readiness]), nikdy z řad kreslených grafů,
        // jejichž délku si uživatel přepíná. Bez základny žádné číslo.
        val readinessState = ReadinessPillar.state(readiness, fmt)

        // 2. SPÁNEK
        val sleepScoreVal: Int? = when {
            todaySleepScore != null -> todaySleepScore.toInt()
            todaySleepS != null -> ((todaySleepS / 3600.0) / 8.0 * 88.0).coerceIn(40.0, 96.0).toInt()
            else -> null
        }
        val sleepRating = when {
            sleepScoreVal == null -> OuraRating.NO_DATA
            sleepScoreVal >= 85 -> OuraRating.OPTIMAL
            sleepScoreVal >= 70 -> OuraRating.GOOD
            sleepScoreVal >= 55 -> OuraRating.FAIR
            else -> OuraRating.ATTENTION
        }
        val sleepDeltaLabel = when {
            todaySleepS != null -> fmt.sleep(todaySleepS)
            todaySleepScore != null -> tr("Skóre ze zařízení", "Score from the device")
            else -> tr("Připojte zdroj dat", "Connect a data source")
        }
        val sleepNarrative = when {
            sleepScoreVal == null -> tr("Zatím není k dispozici žádný záznam spánku.", "No sleep record is available yet.")
            todaySleepS != null && usualSleepS != null -> {
                val diffMin = kotlin.math.round((todaySleepS - usualSleepS) / 60.0).toInt()
                when {
                    diffMin >= 15 -> tr("O ${fmt.sleep(diffMin * 60.0)} více než váš běžný spánek.", "${fmt.sleep(diffMin * 60.0)} more than your usual sleep.")
                    diffMin <= -15 -> tr("O ${fmt.sleep((-diffMin) * 60.0)} méně než váš běžný spánek.", "${fmt.sleep((-diffMin) * 60.0)} less than your usual sleep.")
                    else -> tr("V rámci vaší běžné délky spánku.", "Within your usual sleep length.")
                }
            }
            todaySleepScore != null -> tr("Kvalita poslední zaznamenané noci.", "Quality of the last recorded night.")
            else -> tr("Podle délky posledního spánku.", "Based on the length of your last sleep.")
        }
        val sleepExplanation = when {
            todaySleepScore != null -> PillarExplanation(tr("Číslo je skóre kvality spánku přímo z vašeho zařízení.", "The number is the sleep quality score directly from your device."))
            sleepScoreVal != null && todaySleepS != null -> PillarExplanation(
                lead = tr("Zařízení skóre spánku neposlalo, proto ho odhadujeme z délky spánku.", "The device did not send a sleep score, so we estimate it from sleep length."),
                rows = listOf(PillarExplanation.Row(tr("8 hodin spánku", "8 hours of sleep"), null, tr("88 b.", "88 pts"))),
                total = PillarExplanation.Row(tr("Dnešní noc", "Last night"), fmt.sleep(todaySleepS), tr("$sleepScoreVal b.", "$sleepScoreVal pts")),
            )
            else -> PillarExplanation(tr("Skóre spánku posílá vaše zařízení. Když ho nepošle, odhadne se z délky spánku.", "Your device sends the sleep score. If it does not, it is estimated from sleep length."))
        }

        // 3. AKTIVITA (kroky + dnešní aktivity dle náročnosti; 0 bez umělého základu)
        val activityBreakdown = calculateActivityBreakdown(todaySteps, todayActivities)
        val activityScore = activityBreakdown?.totalScore
        val activityRating = when {
            activityScore == null -> OuraRating.NO_DATA
            activityScore >= 85 -> OuraRating.OPTIMAL
            activityScore >= 60 -> OuraRating.GOOD
            activityScore >= 30 || dayStillOpen -> OuraRating.FAIR
            else -> OuraRating.ATTENTION
        }
        val activityRatingLabel = when {
            activityScore == null -> OuraRating.NO_DATA.label
            activityScore >= 85 -> tr("Skvělé", "Great")
            activityScore >= 60 -> tr("Dobré", "Good")
            activityScore >= 30 -> tr("Přijatelné", "Fair")
            dayStillOpen -> tr("Den ještě běží", "The day is still running")
            else -> tr("Nízká", "Low")
        }
        val activityDeltaLabel = when {
            activityBreakdown == null -> tr("Připojte zdroj dat", "Connect a data source")
            activityBreakdown.activityCount > 0 -> {
                val actTxt = app.pulse4.ui.CzechPlural.count(activityBreakdown.activityCount, "aktivita", "aktivity", "aktivit", "activity", "activities")
                val stp = activityBreakdown.stepsCount ?: 0
                "${stepsText(stp, fmt)} · $actTxt"
            }
            activityBreakdown.stepsCount != null -> stepsText(activityBreakdown.stepsCount, fmt)
            else -> tr("Dnes bez pohybu", "No movement today")
        }
        val activityNarrative = when {
            activityBreakdown == null -> tr("Zatím bez záznamu kroků a aktivit.", "No steps or activities recorded yet.")
            todayActivities.isNotEmpty() -> {
                val actSummary = todayActivities.take(2).joinToString(", ") { act ->
                    val name = act.title?.takeIf { it.isNotBlank() } ?: runCatchingCancellable { Sport.valueOf(act.sport).czechName() }.getOrDefault(tr("Aktivita", "Activity"))
                    val mins = ((act.effectiveDurationS() ?: 0.0) / 60.0).toInt()
                    if (mins > 0) "$name ($mins min)" else name
                }
                tr("Dnes: $actSummary.", "Today: ${actSummary}.")
            }
            else -> ""
        }
        val activityExplanation = PillarExplanation(
            lead = tr("Body za dnešní pohyb, dohromady nejvýš 100.", "Points for today's movement, 100 at most."),
            rows = listOf(
                PillarExplanation.Row(
                    tr("Kroky", "Steps"),
                    tr("Za 10 000 kroků 60 b., za další až 10 b.", "60 pts for 10,000 steps, up to 10 pts for more"),
                    activityBreakdown?.let { signedPoints(it.stepsPoints) } ?: "–", activityBreakdown?.stepsPoints,
                ),
                PillarExplanation.Row(
                    tr("Dnešní aktivity", "Today's activities"),
                    tr("Podle náročnosti, nejvýš 50 b.", "By how demanding they are, 50 pts at most"),
                    activityBreakdown?.let { signedPoints(it.activitiesPoints) } ?: "–", activityBreakdown?.activitiesPoints,
                ),
            ),
            total = activityScore?.let { PillarExplanation.Row(tr("Aktivita", "Activity"), null, tr("$it b.", "$it pts")) },
            note = tr("Dýchání a relaxace skóre téměř neposouvají.", "Breathing and relaxation hardly change the score."),
        )

        // 4. TĚLO & CÉVY
        val wKg = latestWeightObs?.value
        val weightUsual = seriesByType[MetricType.WEIGHT]?.usual
        val bodyFatVal = seriesByType[MetricType.BODY_FAT]?.values?.lastOrNull { it != null }
        val pwvVal = seriesByType[MetricType.PULSE_WAVE_VELOCITY]?.values?.lastOrNull { it != null }
        val hasBodyData = wKg != null || bodyFatVal != null || pwvVal != null
        val bodyScore: Int? = null
        val afibDetected = latestEcgObs?.let { obs ->
            (obs.type == MetricType.ECG_AFIB && obs.value.toInt() == 1) ||
                obs.origin?.contains(":afib=1") == true
        } == true
        val bodyRating: OuraRating? = when {
            !hasBodyData && latestEcgObs == null -> OuraRating.NO_DATA
            // Klasifikaci EKG ani PWV aplikace sama nehodnotí (žádný stav „pozor“): neutrální štítek s odkazem na lékaře.
            afibDetected -> OuraRating.NO_DATA
            wKg != null && weightUsual != null -> {
                if (wKg in (weightUsual.low - 1.0)..(weightUsual.high + 1.0)) OuraRating.GOOD else OuraRating.FAIR
            }
            else -> null
        }
        val bodyRatingLabel: String? = when {
            afibDetected -> tr("EKG: proberte s lékařem", "ECG: discuss it with a doctor")
            else -> null
        }
        val bodyDeltaLabel = buildList {
            if (afibDetected) add(tr("EKG: přístroj hlásí možnou AFib", "ECG: the device reports possible AFib"))
            if (wKg != null) add(fmt.weightUnit())
            if (bodyFatVal != null) add(tr("tuk ${fmt.number(bodyFatVal, 1)} %", "fat ${fmt.number(bodyFatVal, 1)} %"))
            if (pwvVal != null) add("PWV ${fmt.number(pwvVal, 1)} m/s")
        }.ifEmpty { listOf(tr("Zatím bez měření", "No measurement yet")) }.joinToString(" · ")
        // No invented score: the Body ring shows the latest real weight (number only, unit follows the unit setting).
        val bodyDisplayValue: String? = wKg?.takeIf { it.isFinite() && it > 0 }
            ?.let { fmt.weight(it, 1).substringBefore(' ') }
        val baseBodyNarrative = when {
            wKg != null -> {
                val datePart = latestWeightObs.let { tr("Poslední vážení ${fmt.time(it.startUtcMs)}", "Last weigh-in ${fmt.time(it.startUtcMs)}") }
                val diffPart = weightUsual?.let { usual ->
                    val diff = fmt.convertWeight(wKg - usual.median)
                    val sign = if (diff >= 0) "+" else ""
                    tr(" · $sign${fmt.number(diff, 1)} ${fmt.weightUnit()} vs běžná", " · $sign${fmt.number(diff, 1)} ${fmt.weightUnit()} vs usual")
                } ?: ""
                "$datePart$diffPart."
            }
            hasBodyData -> tr("Naměřená data složení těla.", "Measured body composition data.")
            else -> tr("Zatím nejsou naměřená data hmotnosti, tuku ani cév.", "There is no measured weight, fat or artery data yet.")
        }
        val bodyNarrative = if (afibDetected) {
            tr(
                "Poslední záznam EKG přístroj označil jako možnou fibrilaci síní (AFib). Aplikace záznam nehodnotí a nejde o lékařskou diagnózu.\n\nVýsledek proberte s lékařem.\n\n$baseBodyNarrative",
                "The device marked the latest ECG recording as possible atrial fibrillation (AFib). The app does not evaluate the recording and this is not a medical diagnosis.\n\nDiscuss the result with a doctor.\n\n$baseBodyNarrative",
            )
        } else {
            baseBodyNarrative
        }
        val bodyExplanation = PillarExplanation(tr("Číslo je poslední naměřená hmotnost, žádné dopočítané skóre.", "The number is your last measured weight, not a calculated score."))

        return mapOf(
            OuraPillar.READINESS to readinessState,
            OuraPillar.SLEEP to OuraPillarState(
                pillar = OuraPillar.SLEEP,
                score = sleepScoreVal,
                rating = sleepRating,
                deltaLabel = sleepDeltaLabel,
                narrative = sleepNarrative,
                contributors = emptyList(),
                explanation = sleepExplanation,
            ),
            OuraPillar.ACTIVITY to OuraPillarState(
                pillar = OuraPillar.ACTIVITY,
                score = activityScore,
                rating = activityRating,
                deltaLabel = activityDeltaLabel,
                narrative = activityNarrative,
                contributors = emptyList(),
                ratingLabel = activityRatingLabel,
                activityProgress = activityBreakdown,
                explanation = activityExplanation,
            ),
            OuraPillar.BODY to OuraPillarState(
                pillar = OuraPillar.BODY,
                score = bodyScore,
                rating = bodyRating,
                deltaLabel = bodyDeltaLabel,
                narrative = bodyNarrative,
                contributors = emptyList(),
                ratingLabel = bodyRatingLabel,
                displayValue = bodyDisplayValue,
                explanation = bodyExplanation,
            )
        )
    }
}

private const val HERO_SCENE_MS = 6_000
private const val HERO_GLOW_MS = 3_200

/**
 * Hlavní atmosférická karta s živou fotografickou scénou, procedurální polární září / souhvězdími / vrstevnicemi
 * a 4 fotografickými kartami pod mini-kruhy pilířů.
 */
@Composable
fun OuraHorizonHeroCard(
    sl: ServiceLocator,
    pillarStates: Map<OuraPillar, OuraPillarState>,
    selectedPillar: OuraPillar,
    onSelectPillar: (OuraPillar) -> Unit,
    onOpenMetric: (MetricType) -> Unit,
    sources: List<String>,
    modifier: Modifier = Modifier
) {
    val currentPillarState = pillarStates[selectedPillar] ?: return
    var showCircadianBar by remember { mutableStateOf(false) }

    // Scéna se rozhýbe při otevření a při změně pilíře a pak zůstane stát: nekonečná animace přes celou kartu nutila
    // telefon kreslit každý snímek, i když se na obrazovku nikdo nedíval. Hodnoty se čtou až v Canvasu (bez rekompozic).
    val wavePhase = remember { Animatable(0f) }
    val pulseGlow = remember { Animatable(1f) }
    LaunchedEffect(selectedPillar) {
        launch {
            wavePhase.snapTo(0f)
            wavePhase.animateTo((2f * PI).toFloat(), tween(HERO_SCENE_MS, easing = LinearOutSlowInEasing))
        }
        launch {
            pulseGlow.snapTo(0.75f)
            pulseGlow.animateTo(1f, tween(HERO_GLOW_MS, easing = FastOutSlowInEasing))
        }
    }

    Card(
        shape = RoundedCornerShape(30.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF050A12)),
        border = BorderStroke(
            1.4.dp,
            Brush.verticalGradient(
                listOf(
                    currentPillarState.pillar.primaryColor.copy(alpha = 0.75f),
                    currentPillarState.pillar.secondaryColor.copy(alpha = 0.35f),
                    Color(0xFF1A283B).copy(alpha = 0.5f)
                )
            )
        ),
        modifier = modifier.fillMaxWidth()
    ) {
        Box(Modifier.fillMaxWidth()) {
            // 1. ŽIVÁ FOTOGRAFICKÁ SCÉNA (Crossfade s vysokou viditelností 88 %, žádné zadusení černou plochou!)
            Crossfade(
                targetState = currentPillarState.pillar,
                animationSpec = tween(600),
                modifier = Modifier.matchParentSize(),
                label = "pillar_bg_crossfade"
            ) { pillar ->
                Box(Modifier.fillMaxSize()) {
                    ArtworkImage(
                        res = pillar.artworkRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        alpha = 0.88f
                    )
                    // Jemné prolnutí sekundární textury v dolní části pro extra hloubku
                    ArtworkImage(
                        res = pillar.secondaryArtworkRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        alpha = 0.24f
                    )
                }
            }

            // 2. AMBICIÓZNÍ PROCEDURÁLNÍ SCÉNA POD KRUHY (Polární záře, souhvězdí, alpské vrstevnice, bioluminiscence)
            Canvas(Modifier.matchParentSize()) {
                // Jemná vinětace pouze u horního a spodního okraje, střed pod kruhy zůstává jasný a průzračný!
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0x7704080E),
                        0.22f to Color(0x2604080E),
                        0.55f to Color(0x38050A12),
                        0.82f to Color(0xCC050911),
                        1.0f to Color(0xF2050911)
                    )
                )

                // Procedurální umělecká vrstva podle zvoleného pilíře
                drawAmbitiousPillarBackdrop(
                    pillar = selectedPillar,
                    primary = currentPillarState.pillar.primaryColor,
                    secondary = currentPillarState.pillar.secondaryColor,
                    glow = currentPillarState.pillar.glowColor,
                    phase = wavePhase.value,
                    pulse = pulseGlow.value
                )
            }

            // 3. OBSAH KARTY NAD SCÉNOU
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                // 4 FOTOGRAFICKÉ KARTY S MINI-KRUHY PILÍŘŮ (každý kruh má vlastní živou fototexturu a auru!)
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OuraPillar.entries.forEach { pillar ->
                        val state = pillarStates[pillar]
                        val isSelected = pillar == selectedPillar
                        PillarScoreOrb(
                            pillar = pillar,
                            score = state?.score,
                            displayValue = state?.displayValue,
                            isSelected = isSelected,
                            onClick = { onSelectPillar(pillar) },
                            modifier = Modifier.weight(1f)
                        )
                    }
                }

                Spacer(Modifier.height(16.dp))

                // Přepínání pilířů potažením prstu doleva/doprava přes velkou hodnotu a verdikt
                val latestPillar by rememberUpdatedState(selectedPillar)
                val latestOnSelect by rememberUpdatedState(onSelectPillar)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .pointerInput(Unit) {
                            val thresholdPx = 44.dp.toPx()
                            var dragAccum = 0f
                            var switched = false
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    dragAccum = 0f
                                    switched = false
                                },
                                onDragEnd = {
                                    dragAccum = 0f
                                    switched = false
                                },
                                onDragCancel = {
                                    dragAccum = 0f
                                    switched = false
                                },
                                onHorizontalDrag = { change, dragAmount ->
                                    if (switched) return@detectHorizontalDragGestures
                                    dragAccum += dragAmount
                                    if (kotlin.math.abs(dragAccum) >= thresholdPx) {
                                        val pillars = OuraPillar.entries
                                        val curIdx = pillars.indexOf(latestPillar)
                                        val nextIdx = if (dragAccum < 0f) {
                                            (curIdx + 1) % pillars.size
                                        } else {
                                            (curIdx - 1 + pillars.size) % pillars.size
                                        }
                                        latestOnSelect(pillars[nextIdx])
                                        switched = true
                                        change.consume()
                                    }
                                }
                            )
                        },
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    // Centrální Living Halo prstenec s astronomickým/horologickým ciferníkem na průhledném pozadí
                    OuraHaloGauge(
                        score = currentPillarState.score,
                        displayValue = currentPillarState.displayValue,
                        primaryColor = currentPillarState.pillar.primaryColor,
                        secondaryColor = currentPillarState.pillar.secondaryColor,
                        glowColor = currentPillarState.pillar.glowColor,
                        rating = currentPillarState.rating,
                        ratingLabel = currentPillarState.ratingLabel,
                        deltaLabel = currentPillarState.deltaLabel,
                        pillarTitle = currentPillarState.pillar.title
                    )

                    Spacer(Modifier.height(8.dp))

                    // Skleněná kapsle s přehledem dne; klepnutím nenásilně rozbalí/skryje popis výpočtu
                    var showCalcHint by remember(selectedPillar) { mutableStateOf(false) }
                    val hasHint = currentPillarState.explanation != null
                    Surface(
                        shape = RoundedCornerShape(18.dp),
                        color = Color(0x99060C15),
                        border = BorderStroke(
                            1.dp,
                            Brush.horizontalGradient(
                                listOf(
                                    currentPillarState.pillar.primaryColor.copy(alpha = 0.40f),
                                    Color(0xFF1E2D40).copy(alpha = 0.50f)
                                )
                            )
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(18.dp))
                            .clickable(enabled = hasHint) { showCalcHint = !showCalcHint }
                    ) {
                        Column(
                            Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally
                        ) {
                            currentPillarState.activityProgress?.let { prog ->
                                ActivityProgressBar(prog)
                                if (currentPillarState.narrative.isNotBlank()) {
                                    Spacer(Modifier.height(6.dp))
                                }
                            }
                            if (currentPillarState.narrative.isNotBlank()) {
                                Row(
                                    Modifier.fillMaxWidth(),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Text(
                                        text = currentPillarState.narrative,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFF1F5F9),
                                        textAlign = TextAlign.Center,
                                        lineHeight = 18.5.sp,
                                        modifier = Modifier.weight(1f, fill = false)
                                    )
                                    if (hasHint) {
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = if (showCalcHint) "▴" else "▾",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MutedText
                                        )
                                    }
                                }
                            } else if (hasHint) {
                                // Pokud pod lištou není další text, jen diskrétní šipka pro rozbalení detailu výpočtu
                                Text(
                                    text = if (showCalcHint) "▴" else "▾",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MutedText,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                            currentPillarState.explanation?.takeIf { showCalcHint }?.let {
                                PillarExplanationView(it, Modifier.padding(top = 10.dp, bottom = 4.dp))
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Rozbalovací lišta 24h biometrického horizontu + odznaky zdrojů
                FlowRow(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Color(0xAA09121E))
                        .border(BorderStroke(1.dp, Color(0xFF1B2B3E)), RoundedCornerShape(14.dp))
                        .clickable { showCircadianBar = !showCircadianBar }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.Timeline,
                            contentDescription = null,
                            tint = currentPillarState.pillar.primaryColor,
                            modifier = Modifier.size(15.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = if (showCircadianBar) tr("Skrýt průběh dne", "Hide the course of the day") else tr("Průběh dne po hodinách", "The day hour by hour"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                            color = Color(0xFFE2E8F0)
                        )
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                        sources.forEach { ProviderBadgeMini(label = it, color = if (it == "Garmin") Color(0xFF38BDF8) else Color(0xFF2DD4BF)) }
                    }
                }

                if (showCircadianBar) {
                    Spacer(Modifier.height(10.dp))
                    Oura24hBiometricHorizon(
                        selectedPillar = selectedPillar,
                        accentColor = currentPillarState.pillar.primaryColor
                    )
                }
            }
        }
    }
}

/**
 * Sdílená pracovní Path pro animované pozadí hero karty: kreslí se každý snímek (nekonečná animace),
 * takže se nealokuje nová Path pro každou vlnu / vrstevnici. Kreslí se jen na UI vlákně a `drawPath`
 * si obsah při záznamu zkopíruje, proto je opakované použití bezpečné.
 */
private val heroBackdropPath by lazy(LazyThreadSafetyMode.NONE) { Path() }

/**
 * Vykreslí ambiciózní procedurální uměleckou scénu přímo pod kruhy:
 * - Polární záře a autonomní harmonické vlny pro Připravenost
 * - Souhvězdí, hvězdná mlhovina a orbitální dráhy pro Spánek
 * - Topografické vrstevnice a sluneční paprsky pro Aktivitu
 * - Bioluminiscenční pulzní vlny a buněčná mřížka pro Tělo & Cévy
 */
private fun DrawScope.drawAmbitiousPillarBackdrop(
    pillar: OuraPillar,
    primary: Color,
    secondary: Color,
    glow: Color,
    phase: Float,
    pulse: Float
) {
    val w = size.width
    val h = size.height
    val haloCenter = Offset(w * 0.5f, h * 0.46f)

    // 1. Dýchající vícevrstvá světelná aura za hlavním prstencem
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(
                primary.copy(alpha = 0.34f * pulse),
                secondary.copy(alpha = 0.16f * pulse),
                Color.Transparent
            ),
            center = haloCenter,
            radius = w * 0.58f
        ),
        center = haloCenter,
        radius = w * 0.58f
    )

    // 2. Jemné orbitální elipsy / soustředné energetické prstence
    for (ringIdx in 1..3) {
        val r = (w * 0.24f) + ringIdx * (w * 0.075f)
        drawCircle(
            color = primary.copy(alpha = 0.14f / ringIdx),
            radius = r,
            center = haloCenter,
            style = Stroke(width = 1.dp.toPx())
        )
    }

    when (pillar) {
        OuraPillar.READINESS -> {
            // Proudy polární záře (Aurora Borealis ribbons)
            for (ribbon in 0..3) {
                val path = heroBackdropPath.apply { reset() }
                val baseY = h * (0.24f + ribbon * 0.10f)
                val amp = h * (0.045f + ribbon * 0.012f)
                val steps = 40
                for (s in 0..steps) {
                    val t = s.toFloat() / steps
                    val x = w * t
                    val y = baseY + sin(t * 4.5f + phase + ribbon * 0.8f) * amp +
                        cos(t * 2.2f - phase * 0.6f) * (amp * 0.5f)
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            primary.copy(alpha = 0.35f - ribbon * 0.06f),
                            secondary.copy(alpha = 0.30f - ribbon * 0.05f),
                            Color.Transparent
                        )
                    ),
                    style = Stroke(width = (3.5f - ribbon * 0.6f).dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        OuraPillar.SLEEP -> {
            // Noční souhvězdí a kosmická mlhovina kolem prstence
            val stars = listOf(
                Offset(w * 0.12f, h * 0.28f),
                Offset(w * 0.22f, h * 0.36f),
                Offset(w * 0.18f, h * 0.52f),
                Offset(w * 0.84f, h * 0.26f),
                Offset(w * 0.76f, h * 0.38f),
                Offset(w * 0.88f, h * 0.48f),
                Offset(w * 0.78f, h * 0.58f)
            )
            // Spojnice souhvězdí
            val constellation = Path().apply {
                moveTo(stars[0].x, stars[0].y)
                lineTo(stars[1].x, stars[1].y)
                lineTo(stars[2].x, stars[2].y)
                moveTo(stars[3].x, stars[3].y)
                lineTo(stars[4].x, stars[4].y)
                lineTo(stars[5].x, stars[5].y)
                lineTo(stars[6].x, stars[6].y)
            }
            drawPath(
                path = constellation,
                color = secondary.copy(alpha = 0.32f),
                style = Stroke(width = 1.dp.toPx())
            )
            stars.forEachIndexed { idx, pt ->
                val twinkle = 0.5f + 0.5f * sin(phase + idx * 1.1f)
                drawCircle(
                    color = Color.White.copy(alpha = 0.45f + 0.45f * twinkle),
                    radius = (2.2f + (idx % 2) * 1.2f).dp.toPx(),
                    center = pt
                )
                drawCircle(
                    color = primary.copy(alpha = 0.25f * twinkle),
                    radius = 7.dp.toPx(),
                    center = pt
                )
            }
        }

        OuraPillar.ACTIVITY -> {
            // Topografické vrstevnice a sluneční paprsky nad alpským hřebenem
            for (iso in 0..4) {
                val path = heroBackdropPath.apply { reset() }
                val yOffset = h * (0.28f + iso * 0.08f)
                val steps = 36
                for (s in 0..steps) {
                    val t = s.toFloat() / steps
                    val x = w * t
                    val ridge = sin(t * 3.8f + iso * 0.5f) * (h * 0.04f) -
                        kotlin.math.abs(t - 0.5f) * (h * 0.06f)
                    val y = yOffset + ridge
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            primary.copy(alpha = 0.32f - iso * 0.05f),
                            secondary.copy(alpha = 0.28f - iso * 0.04f),
                            Color.Transparent
                        )
                    ),
                    style = Stroke(width = 1.4.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }

        OuraPillar.BODY -> {
            // Bioluminiscenční cévní a bioimpedanční harmonické vlny
            for (wave in 0..3) {
                val path = heroBackdropPath.apply { reset() }
                val steps = 45
                val baseY = h * (0.32f + wave * 0.07f)
                for (s in 0..steps) {
                    val t = s.toFloat() / steps
                    val x = w * t
                    val env = sin(t * PI).toFloat()
                    val y = baseY + sin(t * 8f - phase + wave * 0.7f) * (h * 0.045f) * env
                    if (s == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color.Transparent,
                            primary.copy(alpha = 0.38f - wave * 0.06f),
                            secondary.copy(alpha = 0.34f - wave * 0.06f),
                            Color.Transparent
                        )
                    ),
                    style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
    }
}

/**
 * Fotografická karta s mini-prstencem pilíře:
 * Každý ze 4 kruhů nahoře má vlastní živé fotografické pozadí (polární záře, noční obloha, alpské štíty, vodní struktura)
 * a svítící skleněný rámeček.
 */
@Composable
private fun PillarScoreOrb(
    pillar: OuraPillar,
    score: Int?,
    displayValue: String? = null,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Box(
        modifier = modifier
            .height(86.dp)
            .clip(RoundedCornerShape(18.dp))
            .border(
                BorderStroke(
                    if (isSelected) 1.5.dp else 1.dp,
                    if (isSelected) {
                        Brush.verticalGradient(listOf(pillar.primaryColor, pillar.secondaryColor))
                    } else {
                        Brush.verticalGradient(listOf(Color(0x66334155), Color(0x331E293B)))
                    }
                ),
                RoundedCornerShape(18.dp)
            )
            .clickable { onClick() }
    ) {
        // Fotografická textura přímo pod mini-kruhem!
        ArtworkImage(
            res = pillar.artworkRes,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
            alpha = if (isSelected) 0.85f else 0.48f
        )

        // Jemný gradient a barevná aura uvnitř mini-karty
        Canvas(Modifier.matchParentSize()) {
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(
                        Color(0x44050911),
                        if (isSelected) pillar.glowColor.copy(alpha = 0.42f) else Color(0xAA060B12),
                        Color(0xCC050911)
                    )
                )
            )
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 4.dp, vertical = 6.dp)
        ) {
            Box(
                modifier = Modifier.size(44.dp),
                contentAlignment = Alignment.Center
            ) {
                Canvas(Modifier.fillMaxSize()) {
                    val stroke = 3.5.dp.toPx()
                    drawCircle(
                        color = Color(0x66050911),
                        radius = size.minDimension / 2f - stroke / 2f
                    )
                    drawCircle(
                        color = Color.White.copy(alpha = 0.16f),
                        style = Stroke(width = stroke)
                    )
                    if (score != null) {
                        drawArc(
                            brush = Brush.sweepGradient(
                                listOf(pillar.primaryColor, pillar.secondaryColor, pillar.primaryColor)
                            ),
                            startAngle = -90f,
                            sweepAngle = (score / 100f) * 360f,
                            useCenter = false,
                            style = Stroke(width = stroke, cap = StrokeCap.Round)
                        )
                    }
                }
                Text(
                    text = displayValue ?: score?.toString() ?: "—",
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    fontSize = 12.5.sp
                )
            }
            Spacer(Modifier.height(5.dp))
            FitText(
                text = pillar.shortTitle,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.SemiBold,
                ),
                color = if (isSelected) Color.White else Color(0xFFCBD5E1),
                minFontSize = 7.sp,
                maxFontSize = 10.sp,
            )
        }
    }
}

@Composable
private fun ActivityProgressBar(progress: ActivityProgressBreakdown) {
    val stepsFrac = (progress.stepsPoints / 100f).coerceIn(0f, 1f)
    val actsFrac = (progress.activitiesPoints / 100f).coerceIn(0f, (1f - stepsFrac).coerceAtLeast(0f))
    val stepsColor = Color(0xFFF59E0B)
    val actsColor = Color(0xFFFB7185)

    Column(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp))
                .background(Color(0xFF141C27))
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val stepsW = size.width * stepsFrac
                val actsW = size.width * actsFrac
                if (stepsW > 0f) {
                    drawRect(color = stepsColor, topLeft = Offset.Zero, size = Size(stepsW, size.height))
                }
                if (actsW > 0f) {
                    drawRect(color = actsColor, topLeft = Offset(stepsW, 0f), size = Size(actsW, size.height))
                }
                // Ryska 60 b. = splnění 10 000 kroků
                val markX = size.width * 0.60f
                drawLine(
                    color = Color.White.copy(alpha = 0.45f),
                    start = Offset(markX, 0f),
                    end = Offset(markX, size.height),
                    strokeWidth = 1.5.dp.toPx()
                )
            }
        }
        Spacer(Modifier.height(5.dp))
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(stepsColor))
                Text(
                    tr("Kroky +${progress.stepsPoints} b.", "Steps +${progress.stepsPoints} pts"),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFE2E8F0),
                    fontSize = 10.sp
                )
            }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                Box(Modifier.size(7.dp).clip(CircleShape).background(actsColor))
                Text(
                    tr("Aktivity +${progress.activitiesPoints} b.", "Activities +${progress.activitiesPoints} pts"),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFE2E8F0),
                    fontSize = 10.sp
                )
            }
        }
    }
}

/**
 * Hlavní světelný prstenec (Living Halo Gauge) s jemným chronografickým ciferníkem
 * a průhledným středem, kterým prosvítá živá fotografická a procedurální scéna.
 */
@Composable
fun OuraHaloGauge(
    score: Int?,
    displayValue: String? = null,
    primaryColor: Color,
    secondaryColor: Color,
    glowColor: Color,
    rating: OuraRating?,
    deltaLabel: String,
    pillarTitle: String = "",
    wavePhase: Float = 0f,
    ratingLabel: String? = null,
    modifier: Modifier = Modifier
) {
    val animatedProgress = remember { Animatable(0f) }
    LaunchedEffect(score, pillarTitle) {
        animatedProgress.animateTo(
            targetValue = (score ?: 0) / 100f,
            animationSpec = tween(durationMillis = 900, easing = FastOutSlowInEasing)
        )
    }

    Box(
        modifier = modifier
            .fillMaxWidth()
            .height(210.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.size(204.dp)) {
            val strokeW = 14.dp.toPx()
            val arcSize = size.width - strokeW * 1.6f
            val topLeft = Offset(strokeW * 0.8f, strokeW * 0.8f)

            // Vnější chronografická stupnice (60 jemných rysů kolem prstence)
            val outerR = size.width / 2f - 2.dp.toPx()
            for (tick in 0 until 60) {
                val angleDeg = tick * 6f
                val angleRad = Math.toRadians(angleDeg.toDouble())
                val isMajor = tick % 5 == 0
                val tickLen = if (isMajor) 6.dp.toPx() else 3.dp.toPx()
                val p1 = Offset(
                    center.x + (outerR * cos(angleRad)).toFloat(),
                    center.y + (outerR * sin(angleRad)).toFloat()
                )
                val p2 = Offset(
                    center.x + ((outerR - tickLen) * cos(angleRad)).toFloat(),
                    center.y + ((outerR - tickLen) * sin(angleRad)).toFloat()
                )
                drawLine(
                    color = if (isMajor) primaryColor.copy(alpha = 0.45f) else Color.White.copy(alpha = 0.16f),
                    start = p1,
                    end = p2,
                    strokeWidth = if (isMajor) 1.5.dp.toPx() else 0.8.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }

            // Jemný poloprůhledný optický závoj uprostřed (aby vynikla číslice, ale stále prosvítala fotka a polární záře!)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color(0x66040810),
                        glowColor.copy(alpha = 0.22f),
                        Color.Transparent
                    ),
                    center = center,
                    radius = arcSize / 2f
                ),
                radius = arcSize / 2f,
                center = center
            )

            // Vnitřní jemný kompasový kruh
            drawCircle(
                color = primaryColor.copy(alpha = 0.22f),
                radius = (arcSize / 2f) - strokeW * 0.9f,
                center = center,
                style = Stroke(width = 1.dp.toPx())
            )

            val startAngle = 140f
            val maxSweep = 260f

            // Podkladová dráha prstence (poloprůhledné sklo)
            drawArc(
                color = Color.White.copy(alpha = 0.14f),
                startAngle = startAngle,
                sweepAngle = maxSweep,
                useCenter = false,
                topLeft = topLeft,
                size = Size(arcSize, arcSize),
                style = Stroke(width = strokeW, cap = StrokeCap.Round)
            )

            val activeSweep = maxSweep * animatedProgress.value
            if (activeSweep > 0f) {
                // Měkká vnější záře aktivního oblouku
                drawArc(
                    brush = Brush.sweepGradient(
                        0.0f to primaryColor.copy(alpha = 0.38f),
                        0.5f to secondaryColor.copy(alpha = 0.38f),
                        1.0f to primaryColor.copy(alpha = 0.38f)
                    ),
                    startAngle = startAngle,
                    sweepAngle = activeSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(arcSize, arcSize),
                    style = Stroke(width = strokeW * 1.55f, cap = StrokeCap.Round)
                )

                // Hlavní svítící oblouk
                drawArc(
                    brush = Brush.sweepGradient(
                        0.0f to primaryColor,
                        0.5f to secondaryColor,
                        1.0f to primaryColor
                    ),
                    startAngle = startAngle,
                    sweepAngle = activeSweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = Size(arcSize, arcSize),
                    style = Stroke(width = strokeW, cap = StrokeCap.Round)
                )

                val endAngleDeg = startAngle + activeSweep
                val endAngleRad = Math.toRadians(endAngleDeg.toDouble())
                val rMid = arcSize / 2f
                val tipCenter = Offset(
                    center.x + (rMid * cos(endAngleRad)).toFloat(),
                    center.y + (rMid * sin(endAngleRad)).toFloat()
                )
                drawCircle(color = Color.White, radius = 4.2.dp.toPx(), center = tipCenter)
            }
        }

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            if (pillarTitle.isNotBlank()) {
                Text(
                    text = pillarTitle.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = primaryColor,
                    letterSpacing = 1.6.sp,
                    fontSize = 10.sp
                )
            }
            Text(
                text = displayValue ?: score?.toString() ?: "—",
                style = MaterialTheme.typography.displayMedium,
                fontWeight = FontWeight.ExtraBold,
                color = Color.White,
                fontSize = 52.sp,
                letterSpacing = (-1.5).sp
            )
            if (rating != null) {
                Box(
                    Modifier
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0x99060C14))
                        .border(BorderStroke(1.dp, rating.color.copy(alpha = 0.70f)), RoundedCornerShape(8.dp))
                        .padding(horizontal = 9.dp, vertical = 2.5.dp)
                ) {
                    Text(
                        text = (ratingLabel ?: rating.label).uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = rating.color,
                        fontSize = 10.sp,
                        letterSpacing = 0.8.sp
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            Text(
                text = deltaLabel,
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.SemiBold,
                color = Color(0xFFE2E8F0),
                fontSize = 11.sp
            )
        }
    }
}

/**
 * 24hodinový biometrický horizont (rozbalovací na vyžádání).
 */
@Composable
fun Oura24hBiometricHorizon(
    selectedPillar: OuraPillar,
    accentColor: Color,
    modifier: Modifier = Modifier
) {
    val curHour = LocalTime.now().hour

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Color(0xCC090F17))
            .border(BorderStroke(1.dp, Color(0xFF1E293B)), RoundedCornerShape(14.dp))
            .padding(10.dp)
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(24.dp)
                .clip(RoundedCornerShape(7.dp))
                .background(Color(0xFF141C27))
        ) {
            Row(Modifier.fillMaxSize()) {
                Box(
                    Modifier
                        .weight(7f)
                        .fillMaxSize()
                        .background(Brush.horizontalGradient(listOf(Color(0xFF4338CA), Color(0xFF818CF8)))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.ui_spanek), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White)
                }
                Box(
                    Modifier
                        .weight(5f)
                        .fillMaxSize()
                        .background(Brush.horizontalGradient(listOf(Color(0xFF0F766E), Color(0xFF2DD4BF)))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.ui_hrv_vrchol), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF042F2E))
                }
                Box(
                    Modifier
                        .weight(6f)
                        .fillMaxSize()
                        .background(Brush.horizontalGradient(listOf(Color(0xFFB45309), Color(0xFFF59E0B)))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.ui_aktivita), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFF3B1D00))
                }
                Box(
                    Modifier
                        .weight(6f)
                        .fillMaxSize()
                        .background(Brush.horizontalGradient(listOf(Color(0xFF1E293B), Color(0xFF334155)))),
                    contentAlignment = Alignment.Center
                ) {
                    Text(stringResource(R.string.ui_zklidneni), fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color(0xFFCBD5E1))
                }
            }

            val currentProgress = (curHour / 24f).coerceIn(0f, 1f)
            Canvas(modifier = Modifier.fillMaxSize()) {
                val markerX = size.width * currentProgress
                drawLine(
                    color = Color.White,
                    start = Offset(markerX, 0f),
                    end = Offset(markerX, size.height),
                    strokeWidth = 2.dp.toPx()
                )
            }
        }
        Spacer(Modifier.height(4.dp))
        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text("00:00", fontSize = 10.sp, color = Color(0xFF94A3B8))
            Text("06:00", fontSize = 10.sp, color = Color(0xFF94A3B8))
            Text("12:00", fontSize = 10.sp, color = Color(0xFF94A3B8))
            Text("18:00", fontSize = 10.sp, color = Color(0xFF94A3B8))
            Text("24:00", fontSize = 10.sp, color = Color(0xFF94A3B8))
        }
    }
}

/**
 * Horizontální lišta „Kruh Důvěry · P2P Mesh“ s fotografickým pozadím pod kartami přátel.
 */
@Composable
fun OuraCirclesMeshSection(
    sl: ServiceLocator,
    onOpenGroups: () -> Unit,
    onInvite: () -> Unit,
    modifier: Modifier = Modifier
) {
    val contactsList: List<ContactRow> by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(initialValue = emptyList())

    Surface(
        shape = RoundedCornerShape(22.dp),
        color = Color(0xFF080F18),
        border = BorderStroke(1.dp, Color(0xFF1D2E42)),
        modifier = modifier.fillMaxWidth()
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_nordic_wellness_hero,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.32f
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp)
            ) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.Security,
                            contentDescription = null,
                            tint = Color(0xFF2DD4BF),
                            modifier = Modifier.size(14.dp)
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_kruh_duvery_reticulum_p2p),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFCBD5E1),
                            letterSpacing = 1.1.sp
                        )
                    }
                    Text(stringResource(R.string.ui_kruhy_qr),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF38BDF8),
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clickable { onOpenGroups() }
                    )
                }

                Spacer(Modifier.height(10.dp))

                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    if (contactsList.isEmpty()) {
                        Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = Color(0xCC111B29),
                            border = BorderStroke(1.dp, Color(0xFF1F3044)),
                            modifier = Modifier.clickable { onOpenGroups() }
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Outlined.People, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.ui_sparovat_prvniho_clena_pres_qr), style = MaterialTheme.typography.labelMedium, color = Color.White)
                            }
                        }
                    } else {
                        val stripToday by rememberToday(sl)
                        for ((idx, contact) in contactsList.withIndex()) {
                            val haloColors = listOf(
                                Color(0xFF2DD4BF) to Color(0xFF38BDF8),
                                Color(0xFF818CF8) to Color(0xFFA855F7),
                                Color(0xFFF59E0B) to Color(0xFFFB7185)
                            )
                            val (c1, c2) = haloColors[idx % haloColors.size]
                            // Den nejnovějších sdílených dat, ne poslední přijatá zpráva: potvrzení mých zpráv nebo
                            // odebrání dat nejsou „sdílení“ (H1-V04). Text se přepne i o půlnoci (stripToday).
                            val freshness = rememberSharedFreshness(sl, contact.identity, stripToday)
                            val bgArt = if (idx % 2 == 0) R.drawable.img_alpine_trail_hero else R.drawable.img_motif_body_water

                            CompactMemberAuraPill(
                                name = contact.displayName.ifBlank { tr("Člen", "Member") },
                                scoreText = freshness.badge,
                                deviceTag = freshness.text,
                                artworkRes = bgArt,
                                haloColor1 = c1,
                                haloColor2 = c2,
                                onClick = onOpenGroups
                            )
                        }

                        // Kompaktní tlačítko + QR
                        Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xCC0E1724),
                            border = BorderStroke(1.dp, Color(0xFF263B54)),
                            modifier = Modifier
                                .height(56.dp)
                                .clickable { onInvite() }
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(Icons.Outlined.QrCode, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_parovat), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun CompactMemberAuraPill(
    name: String,
    scoreText: String,
    deviceTag: String,
    @DrawableRes artworkRes: Int,
    haloColor1: Color,
    haloColor2: Color,
    onClick: () -> Unit
) {
    Box(
        modifier = Modifier
            .height(56.dp)
            .clip(RoundedCornerShape(16.dp))
            .border(BorderStroke(1.dp, haloColor1.copy(alpha = 0.45f)), RoundedCornerShape(16.dp))
            .clickable { onClick() }
    ) {
        ArtworkImage(
            res = artworkRes,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize(),
            alpha = 0.55f
        )
        Box(
            Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        listOf(Color(0xD908101A), Color(0x990A1422))
                    )
                )
        )
        Row(
            Modifier
                .fillMaxHeight()
                .padding(horizontal = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(Modifier.size(38.dp), contentAlignment = Alignment.Center) {
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(
                        color = Color(0x88050911)
                    )
                    drawCircle(
                        brush = Brush.sweepGradient(listOf(haloColor1, haloColor2, haloColor1)),
                        style = Stroke(width = 3.dp.toPx(), cap = StrokeCap.Round)
                    )
                }
                Text(
                    scoreText,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    fontSize = 11.sp
                )
            }
            Spacer(Modifier.width(9.dp))
            Column(verticalArrangement = Arrangement.Center) {
                Text(
                    name,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    maxLines = 1
                )
                Text(
                    deviceTag,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFE2E8F0),
                    fontSize = 10.sp,
                    maxLines = 1
                )
            }
        }
    }
}

/**
 * Atmosférická karta poslední sportovní aktivity (Garmin FIT) přímo na obrazovce Dnes.
 */
@Composable
fun OuraFeaturedActivityBanner(
    activity: ActivitySummaryRow,
    fmt: Fmt,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val sportEnum = runCatchingCancellable { Sport.valueOf(activity.sport) }.getOrDefault(Sport.RUNNING)
    val title = activity.title?.takeIf { it.isNotBlank() } ?: sportEnum.czechName()
    val atmo = sportEnum.atmosphere(title, activity.garminType)

    Card(
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0B131E)),
        border = BorderStroke(1.dp, atmo.primaryColor.copy(alpha = 0.55f)),
        modifier = modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = atmo.artworkRes,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.75f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color(0xE6050911),
                            Color(0xB3070D17),
                            Color(0x4D070D17)
                        )
                    )
                )
                drawSportTelemetryOverlay(
                    sport = sportEnum,
                    primary = atmo.primaryColor,
                    secondary = atmo.secondaryColor
                )
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 18.dp, vertical = 15.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(atmo.primaryColor)
                        )
                        Text(
                            tr("POSLEDNÍ AKTIVITA · ${atmo.disciplineTag}", "LATEST ACTIVITY · ${atmo.disciplineTag}"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = atmo.secondaryColor,
                            fontSize = 10.sp,
                            letterSpacing = 1.sp
                        )
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        title,
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Spacer(Modifier.height(2.dp))
                    val distStr = activity.distanceM?.let { fmt.km(it, activity.distanceEstimated) } ?: ""
                    val durStr = activity.effectiveDurationS()?.takeIf { it > 0.0 }?.let { fmt.duration(it) } ?: ""
                    val hrStr = activity.avgHeartRate?.let { "$it bpm" } ?: ""
                    val summaryLine = listOf(distStr, durStr, hrStr).filter { it.isNotBlank() }.joinToString(" · ")
                    Text(
                        summaryLine,
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFF1F5F9)
                    )
                }
                Icon(
                    imageVector = Icons.Outlined.ChevronRight,
                    contentDescription = tr("Detail aktivity", "Activity detail"),
                    tint = Color.White
                )
            }
        }
    }
}

@Composable
private fun ProviderBadgeMini(label: String, color: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(6.dp))
            .background(color.copy(alpha = 0.18f))
            .border(BorderStroke(0.8.dp, color.copy(alpha = 0.55f)), RoundedCornerShape(6.dp))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    ) {
        Text(
            label,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = color,
            fontSize = 10.sp
        )
    }
}
