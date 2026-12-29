@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import app.pulse4.domain.runCatchingCancellable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.derivedStateOf
import androidx.compose.material3.Button
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.ShowChart
import androidx.compose.material.icons.outlined.Assessment
import androidx.compose.material.icons.outlined.Bedtime
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Crop
import androidx.compose.material.icons.outlined.FamilyRestroom
import androidx.compose.material.icons.outlined.Favorite
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Landscape
import androidx.compose.material.icons.outlined.LocalFireDepartment
import androidx.compose.material.icons.outlined.Map
import androidx.compose.material.icons.outlined.MonitorHeart
import androidx.compose.material.icons.outlined.Nightlight
import androidx.compose.material.icons.outlined.PlayArrow
import androidx.compose.material.icons.outlined.Scale
import androidx.compose.material.icons.outlined.Stairs
import androidx.compose.material.icons.outlined.Star
import androidx.compose.material.icons.outlined.Straighten
import androidx.compose.material.icons.outlined.Sync
import androidx.compose.material.icons.outlined.Terrain
import androidx.compose.material.icons.outlined.Timeline
import androidx.compose.material.icons.outlined.Timer
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material.icons.outlined.WaterDrop
import androidx.compose.material.icons.outlined.WbSunny
import androidx.compose.material.icons.outlined.Whatshot
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.IconButton
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Close
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.graphics.Brush
import app.pulse4.android.R
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.ui.theme.MetricMotifKind
import app.pulse4.android.ui.theme.MetricAtmosphereCatalog
import app.pulse4.android.ui.theme.drawMetricMotifIllustration
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.foundation.Canvas
import androidx.compose.material.icons.outlined.HelpOutline
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import app.pulse4.android.data.MapProvider
import app.pulse4.android.data.effectiveMovingTimeS
import app.pulse4.android.data.toRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.FitImportResult
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.security.SecretStore
import app.pulse4.android.di.ImportService
import app.pulse4.android.di.WithingsService
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.Reading
import app.pulse4.domain.Sport
import app.pulse4.domain.Tr
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.tr
import app.pulse4.provider.SyncArea
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.receivedBestEfforts
import app.pulse4.sharing.receivedGapPaceSPerKm
import app.pulse4.sync.Wire
import app.pulse4.ui.ActivityView
import app.pulse4.ui.Axis
import app.pulse4.ui.Channel
import app.pulse4.ui.ChartInfoTexts
import app.pulse4.ui.ChartKey
import app.pulse4.ui.MetricDirection
import app.pulse4.ui.MetricSeries
import app.pulse4.ui.MetricStatuses
import app.pulse4.ui.TodayCards
import app.pulse4.ui.UnitSystem
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer

internal val ECG_METRIC_TYPES = listOf(
    MetricType.ECG_QTC,
    MetricType.ECG_HR,
    MetricType.ECG_AFIB,
    MetricType.ECG_QRS,
    MetricType.ECG,
)

internal fun pickLatestEcgObservation(rows: List<MetricObservation>): MetricObservation? =
    rows.filter { !it.deleted && it.type in ECG_METRIC_TYPES }
        .maxWithOrNull(compareBy<MetricObservation> { it.startUtcMs }.thenBy { -ECG_METRIC_TYPES.indexOf(it.type) })

internal fun mergeEcgHistoryObservations(rows: List<MetricObservation>): List<MetricObservation> =
    rows.filter { !it.deleted && it.type in ECG_METRIC_TYPES }
        .groupBy { obs ->
            parseEcgOrigin(obs.origin, obs.value).signalId?.let { "sig:$it" } ?: "ts:${obs.startUtcMs}"
        }
        .values
        .mapNotNull { group -> pickLatestEcgObservation(group) }
        .sortedWith(compareByDescending<MetricObservation> { it.startUtcMs }.thenBy { ECG_METRIC_TYPES.indexOf(it.type) })

internal fun filterTopLevelActivities(
    rows: List<app.pulse4.android.data.ActivitySummaryRow>,
): List<app.pulse4.android.data.ActivitySummaryRow> =
    rows.filterNot { row ->
        ImportService.isMultisportLegId(row.id) || hasMultisportChildTagInJson(row.json)
    }

/**
 * Přijaté (sdílené) aktivity bez samostatných úseků multisportu `-sN` (R3-6 zbytek): úsek se sdílí jen jako
 * součást rodiče, starší verze aplikace ho ale mohly poslat samostatně. Filtr platí pro seznam i týdenní souhrn.
 */
internal fun isSharedMultisportLeg(objectId: String, projectionActivityId: String? = null): Boolean =
    ImportService.isMultisportLegId(objectId) ||
        (projectionActivityId != null && ImportService.isMultisportLegId(projectionActivityId))

internal fun filterTopLevelReceivedActivities(
    rows: List<app.pulse4.android.data.ReceivedRow>,
): List<app.pulse4.android.data.ReceivedRow> = rows.filterNot { isSharedMultisportLeg(it.objectId) }

private fun hasMultisportChildTagInJson(rawJson: String?): Boolean {
    if (rawJson.isNullOrBlank()) return false
    val act = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), rawJson) }.getOrNull() ?: return false
    return "multisport-leg" in act.tags || act.tags.any { it.startsWith("parent:") }
}

internal fun pickLatestTopLevelActivity(
    rows: List<app.pulse4.android.data.ActivitySummaryRow>,
): app.pulse4.android.data.ActivitySummaryRow? =
    filterTopLevelActivities(rows).firstOrNull()

internal fun resolveHrZonesForUi(domHrZones: List<Double>): List<Double> =
    if (domHrZones.size == 5 && domHrZones.any { it > 0.0 }) domHrZones else emptyList()

data class EcgParsed(
    val signalId: Long?,
    val afibClassification: Int?,
    val heartRate: Int?,
    val qtcMs: Double?,
)

fun parseEcgOrigin(origin: String?, value: Double?): EcgParsed {
    if (origin == null || !origin.startsWith("withings:ecg:")) {
        return EcgParsed(null, null, null, value)
    }
    val parts = origin.split(":")
    var sig: Long? = null
    var afib: Int? = null
    var hr: Int? = null
    for (p in parts) {
        if (p.startsWith("sig=")) sig = p.removePrefix("sig=").toLongOrNull()
        if (p.startsWith("afib=")) afib = p.removePrefix("afib=").toIntOrNull()
        if (p.startsWith("hr=")) hr = p.removePrefix("hr=").toIntOrNull()
    }
    return EcgParsed(sig, afib, hr, value)
}

data class MetricUiConfig(
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
    val title: String,
    val shortLabel: String,
    val unit: String,
    val color: Color,
    val explanation: String
)

fun getMetricUiConfig(type: MetricType): MetricUiConfig = when (type) {
    MetricType.HRV -> MetricUiConfig(
        icon = PulseIcons.Hrv,
        title = tr("Variabilita tepu (HRV)", "Heart rate variability (HRV)"),
        shortLabel = "HRV",
        unit = "ms",
        color = MetricPalette.of(type),
        explanation = tr(
            "Noční HRV (proměnlivost tepu) odráží rovnováhu autonomního nervového systému. Vyšší hodnoty v rámci vašeho pásma značí vysokou připravenost na zátěž a efektivní regeneraci.",
            "Nightly HRV (heart rate variability) reflects the balance of the autonomic nervous system. Higher values within your range mean high readiness for load and effective recovery.",
        )
    )
    MetricType.HRV_MORNING -> MetricUiConfig(
        icon = PulseIcons.Hrv,
        title = tr("Ranní HRV (Bluetooth)", "Morning HRV (Bluetooth)"),
        shortLabel = tr("Ranní HRV", "Morning HRV"),
        unit = "ms",
        color = MetricPalette.of(type),
        explanation = tr(
            "Krátký ranní test vleže (2–5 min) z RR intervalů hrudního pásu nebo hodinek ve vysílání tepu. Hodnotí se 7denní průměr RMSSD vůči osobnímu pásmu z posledních 60 dní, jedno ráno je jen orientační; s noční HRV ho přímo nesrovnávejte.",
            "A short morning test lying down (2–5 min) from the RR intervals of a chest strap or a watch broadcasting heart rate. The 7-day RMSSD average is compared with your personal range from the last 60 days, a single morning is only approximate; do not compare it directly with nightly HRV.",
        )
    )
    MetricType.RESTING_HEART_RATE, MetricType.HEART_RATE -> MetricUiConfig(
        icon = PulseIcons.HeartRate,
        title = if (type == MetricType.HEART_RATE) tr("Srdeční frekvence", "Heart rate") else tr("Klidový tep (RHR)", "Resting heart rate (RHR)"),
        shortLabel = if (type == MetricType.HEART_RATE) tr("Tep", "Heart rate") else tr("Klidový tep", "Resting heart rate"),
        unit = "bpm",
        color = MetricPalette.of(type),
        explanation = tr(
            "Klidová srdeční frekvence tak, jak ji určil zdroj (u Garminu nejnižší klidový průměr dne). Dlouhodobý pokles obvykle provází růst aerobní kondice; výrazný vzestup proti vašemu pásmu může souviset s únavou, nemocí či alkoholem.",
            "Resting heart rate as determined by the source (for Garmin the lowest resting average of the day). A long-term drop usually goes with growing aerobic fitness; a marked rise above your range may be related to fatigue, illness or alcohol.",
        )
    )
    MetricType.SLEEP_DURATION, MetricType.SLEEP_SCORE,
    MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
    MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_NAP -> MetricUiConfig(
        icon = PulseIcons.Sleep,
        title = when (type) {
            MetricType.SLEEP_SCORE -> tr("Skóre spánku", "Sleep score")
            MetricType.SLEEP_DEEP -> tr("Hluboký spánek", "Deep sleep")
            MetricType.SLEEP_LIGHT -> tr("Lehký spánek", "Light sleep")
            MetricType.SLEEP_REM -> tr("REM spánek", "REM sleep")
            MetricType.SLEEP_AWAKE -> tr("Doba bdění v noci", "Time awake at night")
            MetricType.SLEEP_AWAKE_COUNT -> tr("Probuzení v noci", "Awakenings at night")
            MetricType.SLEEP_NAP -> tr("Zdřímnutí", "Nap")
            else -> tr("Doba spánku", "Sleep duration")
        },
        shortLabel = when (type) {
            MetricType.SLEEP_SCORE -> tr("Skóre spánku", "Sleep score")
            MetricType.SLEEP_AWAKE_COUNT -> tr("Probuzení", "Awakenings")
            else -> tr("Spánek", "Sleep")
        },
        unit = when (type) {
            MetricType.SLEEP_SCORE -> "/ 100"
            MetricType.SLEEP_AWAKE_COUNT -> "×"
            else -> "hod"
        },
        color = MetricPalette.of(type),
        explanation = tr(
            "Celková doba nočního spánku. Dlouhodobý spánek 7–9 hodin je klíčový pro buněčnou a svalovou obnovu, syntézu růstového hormonu a konsolidaci paměti.",
            "Total length of night sleep. Sleeping 7–9 hours in the long term is key to cell and muscle repair, growth hormone synthesis and memory consolidation.",
        )
    )
    MetricType.BODY_BATTERY -> MetricUiConfig(
        icon = PulseIcons.BodyBattery,
        title = "Body Battery",
        shortLabel = "B.Battery",
        unit = "/ 100",
        color = MetricPalette.of(type),
        explanation = tr(
            "Energetické skóre Garminu (0–100) počítané z HRV, stresu, spánku a aktivity. Jako hodnota dne se ukládá denní maximum, obvykle nabití po nočním spánku; graf i obvyklé pásmo tedy srovnávají rána, ne zbytek energie před usnutím.",
            "Garmin's energy score (0–100) calculated from HRV, stress, sleep and activity. The daily maximum is stored as the value of the day, usually the charge after a night's sleep; the chart and the usual range therefore compare mornings, not the energy left before you fall asleep.",
        )
    )
    MetricType.STRESS -> MetricUiConfig(
        icon = PulseIcons.Stress,
        title = tr("Hladina stresu", "Stress level"),
        shortLabel = tr("Stres", "Stress"),
        unit = "/ 100",
        color = MetricPalette.of(type),
        explanation = tr(
            "Fyziologický stres měřený z odchylek intervalů tepu (0–25 odpočinek, 26–50 mírný, 51–75 střední, 76–100 vysoký stres). Zobrazuje aktivaci sympatiku.",
            "Physiological stress measured from variations in heartbeat intervals (0–25 rest, 26–50 mild, 51–75 medium, 76–100 high stress). Shows sympathetic activation.",
        )
    )
    MetricType.STEPS -> MetricUiConfig(
        icon = PulseIcons.Steps,
        title = tr("Denní kroky", "Daily steps"),
        shortLabel = tr("Kroky", "Steps"),
        unit = tr("kroků", "steps"),
        color = MetricPalette.of(type),
        explanation = tr(
            "Počet kroků za den jako ukazatel spontánní neúmyslné fyzické aktivity (NEAT). Pravidelný pohyb podporuje kardiovaskulární zdraví a inzulinovou senzitivitu.",
            "Number of steps per day as an indicator of spontaneous everyday activity (NEAT). Regular movement supports cardiovascular health and insulin sensitivity.",
        )
    )
    MetricType.CALORIES -> MetricUiConfig(
        icon = Icons.Outlined.LocalFireDepartment,
        title = tr("Spálené kalorie", "Calories burned"),
        shortLabel = tr("Kalorie", "Calories"),
        unit = "kcal",
        color = MetricPalette.of(type),
        explanation = tr(
            "Celkový výdej energie od půlnoci: klidový výdej i pohyb. Je to odhad hodinek podle tepu, pohybu a údajů o vašem těle.",
            "Total energy burned since midnight: at rest and by moving. It is the watch's estimate based on heart rate, movement and your body details.",
        )
    )
    MetricType.ACTIVE_CALORIES -> MetricUiConfig(
        icon = Icons.Outlined.Whatshot,
        title = tr("Aktivní kalorie", "Active calories"),
        shortLabel = tr("Aktivní kcal", "Active kcal"),
        unit = "kcal",
        color = MetricPalette.of(type),
        explanation = tr(
            "Energie spálená pohybem od půlnoci, bez klidového výdeje. Je to odhad hodinek podle tepu, pohybu a údajů o vašem těle.",
            "Energy burned by moving since midnight, without resting burn. It is the watch's estimate based on heart rate, movement and your body details.",
        )
    )
    MetricType.DISTANCE -> MetricUiConfig(
        icon = Icons.Outlined.Straighten,
        title = tr("Vzdálenost", "Distance"),
        shortLabel = tr("Vzdálenost", "Distance"),
        unit = fmt.distanceUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Kolik jste od půlnoci ušli a uběhli. Zařízení ji počítá z kroků, délky kroku a z tréninků s GPS.",
            "How far you have walked and run since midnight. The device calculates it from steps, stride length and GPS workouts.",
        )
    )
    MetricType.ASCENT -> MetricUiConfig(
        icon = Icons.Outlined.Landscape,
        title = tr("Nastoupané metry", "Metres climbed"),
        shortLabel = tr("Nastoupáno", "Climbed"),
        unit = fmt.elevationUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Součet výškových metrů, které jste od půlnoci vystoupali, podle výškoměru hodinek.",
            "Total metres climbed since midnight according to the watch altimeter.",
        )
    )
    MetricType.ALTITUDE -> MetricUiConfig(
        icon = Icons.Outlined.Terrain,
        title = tr("Nadmořská výška", "Elevation"),
        shortLabel = tr("Výška", "Elevation"),
        unit = fmt.elevationUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Nadmořská výška podle výškoměru hodinek. Vychází z tlaku vzduchu, a tak se může trochu měnit i s počasím.",
            "Elevation above sea level according to the watch altimeter. It is based on air pressure, so it may change a little with the weather.",
        )
    )
    MetricType.FLOORS -> MetricUiConfig(
        icon = Icons.Outlined.Stairs,
        title = tr("Vystoupaná patra", "Floors climbed"),
        shortLabel = tr("Patra", "Floors"),
        unit = "",
        color = MetricPalette.of(type),
        explanation = tr(
            "Kolik pater jste od půlnoci vyšli. Zařízení je počítá z výškoměru, jedno patro jsou asi 3 metry chůze nahoru.",
            "How many floors you have climbed since midnight. The device counts them with its altimeter, one floor is about 3 metres of walking up.",
        )
    )
    MetricType.INTENSITY_MINUTES -> MetricUiConfig(
        icon = Icons.Outlined.Timer,
        title = tr("Minuty intenzity tento týden", "Intensity minutes this week"),
        shortLabel = tr("Minuty intenzity", "Intensity minutes"),
        unit = "min",
        color = MetricPalette.of(type),
        explanation = tr(
            "Součet minut s vyšší zátěží od pondělí, jak ho ukazuje vaše zařízení. V grafu proto během týdne roste a v pondělí začíná znovu od nuly.",
            "Total minutes of higher load since Monday as shown by your device. In the chart it therefore grows during the week and starts from zero again on Monday.",
        )
    )
    MetricType.WEIGHT -> MetricUiConfig(
        icon = PulseIcons.Weight,
        title = tr("Tělesná hmotnost", "Body weight"),
        shortLabel = tr("Váha", "Weight"),
        unit = fmt.weightUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Dlouhodobý trend tělesné hmotnosti sloučený ze všech připojených zdrojů a ručních zápisů. Jednotlivá vážení se nevyhlazují, krátkodobé výkyvy vody jsou v grafu vidět.",
            "Long-term body weight trend merged from all connected sources and manual entries. Individual weigh-ins are not smoothed, short-term water swings are visible in the chart.",
        )
    )
    MetricType.BODY_FAT -> MetricUiConfig(
        icon = PulseIcons.BodyFat,
        title = tr("Tělesný tuk", "Body fat"),
        shortLabel = tr("Tuk", "Fat"),
        unit = "%",
        color = MetricPalette.of(type),
        explanation = tr(
            "Procentuální podíl tělesné tukové tkáně. Pro sledování sportovní formy a složení těla je spolehlivějším ukazatelem než samotné BMI.",
            "Percentage of body fat. A more reliable indicator than BMI alone for following athletic form and body composition.",
        )
    )
    MetricType.MUSCLE_MASS -> MetricUiConfig(
        icon = PulseIcons.Muscle,
        title = tr("Svalová hmota", "Muscle mass"),
        shortLabel = tr("Svaly", "Muscle"),
        unit = fmt.weightUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Svalová hmota podle Withings (odhad z bioimpedance: beztuková hmota bez kostí). Vhodná ke sledování vlastního dlouhodobého trendu.",
            "Muscle mass according to Withings (bioimpedance estimate: fat-free mass without bone). Suitable for following your own long-term trend.",
        )
    )
    MetricType.BODY_WATER -> MetricUiConfig(
        icon = PulseIcons.BodyWater,
        title = tr("Tělesná voda", "Body water"),
        shortLabel = tr("Voda", "Water"),
        unit = "%",
        color = MetricPalette.of(type),
        explanation = tr(
            "Procentuální podíl vody v těle odrážející celkovou hydrataci organismu. Zdravé rozmezí u dospělých je obvykle 50–65 %.",
            "Percentage of water in the body, reflecting overall hydration. The healthy range for adults is usually 50–65 %.",
        )
    )
    MetricType.BONE_MASS -> MetricUiConfig(
        icon = PulseIcons.BoneMass,
        title = tr("Kostní hmota", "Bone mass"),
        shortLabel = tr("Kosti", "Bone"),
        unit = fmt.weightUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Minerální hmotnost kosterní soustavy. Pomáhá sledovat stabilitu a denzitu kostní tkáně v průběhu času.",
            "Mineral mass of the skeleton. Helps follow the stability and density of bone tissue over time.",
        )
    )
    MetricType.FAT_FREE_MASS -> MetricUiConfig(
        icon = PulseIcons.FatFreeMass,
        title = tr("Beztuková hmota (FFM)", "Fat-free mass (FFM)"),
        shortLabel = "FFM",
        unit = fmt.weightUnit(),
        color = MetricPalette.of(type),
        explanation = tr(
            "Celková beztuková tělesná hmota (Lean Body Mass) zahrnující svalstvo, vnitřní orgány, kosti a tělesnou tekutinu.",
            "Total fat-free body mass (Lean Body Mass) including muscles, internal organs, bones and body fluids.",
        )
    )
    MetricType.VISCERAL_FAT -> MetricUiConfig(
        icon = PulseIcons.VisceralFat,
        title = tr("Viscerální tuk", "Visceral fat"),
        shortLabel = tr("Viscerální tuk", "Visceral fat"),
        unit = "index",
        color = MetricPalette.of(type),
        explanation = tr(
            "Tuk obklopující vnitřní orgány v dutině břišní. Withings jej udává jako index 0–20 a hodnoty 0–5 včetně označuje za normální, vyšší za vysoké. Jde o odhad z bioimpedance, ne o lékařskou diagnózu.",
            "Fat surrounding the internal organs in the abdominal cavity. Withings gives it as an index of 0–20 and calls values of 0–5 inclusive normal and higher ones high. It is a bioimpedance estimate, not a medical diagnosis.",
        )
    )
    MetricType.VASCULAR_AGE -> MetricUiConfig(
        icon = PulseIcons.VascularAge,
        title = tr("Cévní věk", "Vascular age"),
        shortLabel = tr("Cévní věk", "Vascular age"),
        unit = "let",
        color = MetricPalette.of(type),
        explanation = tr(
            "Orientační biologické stáří tepen vypočtené z rychlosti pulzní vlny v porovnání s vaší věkovou skupinou.",
            "Approximate biological age of your arteries calculated from pulse wave velocity compared with your age group.",
        )
    )
    MetricType.PULSE_WAVE_VELOCITY -> MetricUiConfig(
        icon = PulseIcons.PulseWaveVelocity,
        title = tr("Rychlost pulzní vlny (PWV)", "Pulse wave velocity (PWV)"),
        shortLabel = "PWV",
        unit = "m/s",
        color = MetricPalette.of(type),
        explanation = tr(
            "Rychlost šíření pulzní vlny v cévách (m/s). Nižší hodnoty ukazují na pružné, zdravé cévy.",
            "The speed at which the pulse wave travels through the arteries (m/s). Lower values point to elastic, healthy arteries.",
        )
    )
    MetricType.BMR -> MetricUiConfig(
        icon = PulseIcons.Bmr,
        title = tr("Bazální metabolismus (BMR)", "Basal metabolic rate (BMR)"),
        shortLabel = "BMR",
        unit = "kcal",
        color = MetricPalette.of(type),
        explanation = tr("Denní energetický výdej organismu v úplném klidovém stavu.", "The body's daily energy expenditure at complete rest.")
    )
    MetricType.METABOLIC_AGE -> MetricUiConfig(
        icon = PulseIcons.MetabolicAge,
        title = tr("Metabolický věk", "Metabolic age"),
        shortLabel = tr("Metab. věk", "Metab. age"),
        unit = "let",
        color = MetricPalette.of(type),
        explanation = tr(
            "Srovnání vašeho bazálního metabolismu s průměrnými hodnotami populace stejného věku.",
            "Your basal metabolism compared with the average values of people of the same age.",
        )
    )
    MetricType.SPO2 -> MetricUiConfig(
        icon = PulseIcons.SpO2,
        title = tr("Okysličení krve (SpO2)", "Blood oxygen (SpO2)"),
        shortLabel = "SpO2",
        unit = "%",
        color = MetricPalette.of(type),
        explanation = tr(
            "Procento nasycení periferní krve kyslíkem. Běžné noční hodnoty u zdravého člověka se pohybují v rozmezí 95–100 %.",
            "Percentage of oxygen saturation in peripheral blood. Normal nightly values in a healthy person are 95–100 %.",
        )
    )
    MetricType.RESPIRATION -> MetricUiConfig(
        icon = PulseIcons.Respiration,
        title = tr("Dechová frekvence", "Respiration rate"),
        shortLabel = tr("Dech", "Breathing"),
        unit = "d/min",
        color = MetricPalette.of(type),
        explanation = tr("Průměrná dechová frekvence za minutu během spánku a klidového režimu.", "Average breaths per minute during sleep and rest.")
    )
    MetricType.ECG -> MetricUiConfig(
        icon = PulseIcons.Ecg,
        title = tr("Elektrokardiogram (ECG)", "Electrocardiogram (ECG)"),
        shortLabel = "ECG",
        unit = "ms",
        color = MetricPalette.of(type),
        explanation = tr(
            "Orientační záznam elektrické aktivity srdce ze zařízení, které umí EKG (některé váhy a hodinky). Sleduje rytmus, může upozornit na podezření na fibrilaci síní (AFib) a měří korigovaný interval QTc. Aplikace ukazuje klasifikaci a hodnoty přístroje a sama je neposuzuje. Nevylučuje arytmie ani srdeční onemocnění a nenahrazuje lékařské vyšetření.",
            "An indicative recording of the heart's electrical activity from a device that can do ECG (some scales and watches). It follows the rhythm, can flag suspected atrial fibrillation (AFib) and measures the corrected QTc interval. The app shows the device's classification and values and does not assess them itself. It does not rule out arrhythmia or heart disease and does not replace a medical examination.",
        )
    )
    else -> MetricUiConfig(
        icon = Icons.Outlined.Timeline,
        title = type.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() },
        shortLabel = type.name.lowercase().replace('_', ' '),
        unit = type.unit,
        color = MetricPalette.of(type),
        explanation = tr("Hodnota naměřená vaším zařízením.", "A value measured by your device.")
    )
}

private const val DASHBOARD_REFRESH_DEBOUNCE_MS = 250L

/** Observation types behind the Today series cards (WEIGHT and body composition come from `withings.trend`). */
internal val TODAY_SERIES_TYPES = listOf(
    MetricType.SLEEP_DURATION,
    MetricType.BODY_BATTERY,
    MetricType.HRV,
    MetricType.RESTING_HEART_RATE,
    MetricType.STRESS,
    MetricType.STEPS,
    MetricType.CALORIES,
    MetricType.ACTIVE_CALORIES,
    MetricType.DISTANCE,
    MetricType.FLOORS,
    MetricType.ASCENT,
    MetricType.INTENSITY_MINUTES,
    MetricType.ALTITUDE,
    MetricType.SPO2,
    MetricType.RESPIRATION,
)

private val EXTENDED_BODY_WIDGET_TYPES: Map<String, MetricType> = linkedMapOf(
    "body_fat" to MetricType.BODY_FAT,
    "muscle" to MetricType.MUSCLE_MASS,
    "body_water" to MetricType.BODY_WATER,
    "bone" to MetricType.BONE_MASS,
    "visceral_fat" to MetricType.VISCERAL_FAT,
    "pwv" to MetricType.PULSE_WAVE_VELOCITY,
    "vascular_age" to MetricType.VASCULAR_AGE,
    "bmr" to MetricType.BMR,
    "metabolic_age" to MetricType.METABOLIC_AGE,
)

internal val DEFAULT_TODAY_WIDGET_ORDER: List<String> = listOf(
    "sleep", "bb", "hrv", "rhr", "stress", "steps", "distance", "calories", "active_calories", "floors", "ascent", "intensity", "spo2", "respiration", "altitude",
    "weight", "body_fat", "muscle", "body_water", "bone", "visceral_fat",
    "pwv", "vascular_age", "bmr", "metabolic_age", "ecg",
)

/** Základní karty, které se na Dnes zobrazí vždy (i když ještě nemají naměřenou hodnotu). */
internal val CORE_TODAY_WIDGET_KEYS: Set<String> = setOf(
    "sleep", "bb", "hrv", "rhr", "stress", "steps", "spo2", "respiration", "weight", "ecg",
)

internal fun normalizeTodayWidgetOrder(saved: List<String>): List<String> {
    val known = DEFAULT_TODAY_WIDGET_ORDER.toSet()
    val kept = saved.filter { it in known }.distinct()
    val missing = DEFAULT_TODAY_WIDGET_ORDER.filter { it !in kept }
    return kept + missing
}

internal fun todayWidgetMetricType(key: String): MetricType = when (key) {
    "sleep" -> MetricType.SLEEP_DURATION
    "bb" -> MetricType.BODY_BATTERY
    "hrv" -> MetricType.HRV
    "rhr" -> MetricType.RESTING_HEART_RATE
    "stress" -> MetricType.STRESS
    "steps" -> MetricType.STEPS
    "calories" -> MetricType.CALORIES
    "active_calories" -> MetricType.ACTIVE_CALORIES
    "distance" -> MetricType.DISTANCE
    "floors" -> MetricType.FLOORS
    "ascent" -> MetricType.ASCENT
    "altitude" -> MetricType.ALTITUDE
    "intensity" -> MetricType.INTENSITY_MINUTES
    "spo2" -> MetricType.SPO2
    "respiration" -> MetricType.RESPIRATION
    "weight" -> MetricType.WEIGHT
    "body_fat" -> MetricType.BODY_FAT
    "muscle" -> MetricType.MUSCLE_MASS
    "body_water" -> MetricType.BODY_WATER
    "bone" -> MetricType.BONE_MASS
    "visceral_fat" -> MetricType.VISCERAL_FAT
    "pwv" -> MetricType.PULSE_WAVE_VELOCITY
    "vascular_age" -> MetricType.VASCULAR_AGE
    "bmr" -> MetricType.BMR
    "metabolic_age" -> MetricType.METABOLIC_AGE
    "ecg" -> MetricType.ECG
    else -> MetricType.HRV
}

private fun formatShortLocalDate(localDate: String?): String? {
    if (localDate.isNullOrBlank()) return null
    val d = runCatchingCancellable { LocalDate.parse(localDate) }.getOrNull() ?: return localDate.takeLast(5)
    // Rok jen mimo letošek (H1-V09).
    return fmt.date(d)
}

object ScreenMemoryCache {
    @Volatile var todayDashboard: TodayDashboardBundle? = null
    @Volatile var activitySummaries: List<app.pulse4.android.data.ActivitySummaryRow>? = null
    @Volatile var unifiedActivities: List<UnifiedActivityItem>? = null
}

data class TodayDashboardBundle(
    val today: LocalDate,
    val cards: List<app.pulse4.ui.Card>,
    val seriesByType: Map<MetricType, MetricSeries>,
    val todaySleepScore: Double?,
    val latestWeightObs: app.pulse4.domain.MetricObservation?,
    val latestEcgObs: app.pulse4.domain.MetricObservation? = null,
    val garminLastSyncMs: Long?,
    val withingsLastSyncMs: Long?,
    /** Odkud je [withingsLastSyncMs]: účet Withings, nebo váha z jiného zdroje (Health Connect, rodič). */
    val withingsAccount: Boolean,
    val latestByType: Map<MetricType, app.pulse4.domain.MetricObservation> = emptyMap(),
    val syncByArea: Map<SyncArea, Long?> = emptyMap(),
    /** Vstupy skóre připravenosti za pevné okno; nezávisí na přepínači délky grafů. */
    val readiness: app.pulse4.analytics.Readiness.Inputs = app.pulse4.analytics.Readiness.Inputs.NONE,
    /** Karta „Váš den“; stejně jako [readiness] z pevného okna. */
    val daySummary: app.pulse4.ui.DaySummary? = null,
    /** Obvyklá hodnota (medián 60 dní před posledním měřením) pro srovnání na kartách. */
    val usualByType: Map<MetricType, Double> = emptyMap(),
)

@Composable
private fun WidgetOrderReorderDialog(
    initialOrder: List<String>,
    initialShowAll: Boolean,
    onSave: (List<String>, Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    val widgetMeta = mapOf(
        "sleep" to (tr("Spánek", "Sleep") to tr("Doba spánku a noční skóre regenerace", "Sleep duration and nightly recovery score")),
        "bb" to ("Body Battery" to tr("Denní maximum tělesné energie (nabití po spánku)", "Daily maximum of body energy (charge after sleep)")),
        "hrv" to ("HRV Status" to tr("Noční proměnlivost tepu", "Nightly heart rate variability")),
        "rhr" to (tr("Klidový tep", "Resting heart rate") to tr("Klidová tepová frekvence (RHR)", "Resting heart rate (RHR)")),
        "stress" to (tr("Stres", "Stress") to tr("Jak moc je tělo ve stresu", "How stressed your body is")),
        "steps" to (tr("Denní kroky", "Daily steps") to tr("Kroky a celková denní aktivita", "Steps and total daily activity")),
        "calories" to (tr("Spálené kalorie", "Calories burned") to tr("Klidový výdej i pohyb od půlnoci", "Resting and active burn since midnight")),
        "active_calories" to (tr("Aktivní kalorie", "Active calories") to tr("Jen pohyb od půlnoci, bez klidového výdeje", "Only movement since midnight, without resting burn")),
        "distance" to (tr("Vzdálenost", "Distance") to tr("Kolik jste dnes ušli a uběhli", "How far you have walked and run today")),
        "ascent" to (tr("Nastoupané metry", "Metres climbed") to tr("Výškové metry nahoru od půlnoci", "Metres climbed since midnight")),
        "altitude" to (tr("Nadmořská výška", "Elevation") to tr("Podle výškoměru zařízení", "According to the device's altimeter")),
        "floors" to (tr("Vystoupaná patra", "Floors climbed") to tr("Kolik pater jste dnes vyšli", "How many floors you have climbed today")),
        "intensity" to (tr("Minuty intenzity", "Intensity minutes") to tr("Součet od pondělí, jak ho ukazuje vaše zařízení", "Total since Monday as shown by your device")),
        "spo2" to (tr("Okysličení krve (SpO2)", "Blood oxygen (SpO2)") to tr("Kyslík v krvi během noci", "Blood oxygen during the night")),
        "respiration" to (tr("Dechová frekvence", "Respiration rate") to tr("Průměrný počet dechů za minutu", "Average number of breaths per minute")),
        "weight" to (tr("Hmotnost & Tělo", "Weight & Body") to tr("Váha a složení tělesných tkání", "Weight and body tissue composition")),
        "body_fat" to (tr("Tělesný tuk", "Body fat") to tr("Procentuální podíl tukové tkáně", "Percentage of fat tissue")),
        "muscle" to (tr("Svalová hmota", "Muscle mass") to tr("Hmotnost kosterního svalstva", "Skeletal muscle mass")),
        "body_water" to (tr("Tělesná voda", "Body water") to tr("Kolik vody je v těle", "How much water is in the body")),
        "bone" to (tr("Kostní hmota", "Bone mass") to tr("Minerální hmotnost kostí", "Mineral mass of bones")),
        "visceral_fat" to (tr("Viscerální tuk", "Visceral fat") to tr("Tuk kolem vnitřních orgánů", "Fat around internal organs")),
        "pwv" to (tr("Rychlost pulzní vlny (PWV)", "Pulse wave velocity (PWV)") to tr("Pružnost tepen a cévní zdraví", "Artery elasticity and vascular health")),
        "vascular_age" to (tr("Cévní věk", "Vascular age") to tr("Biologické stáří cév", "Biological age of the arteries")),
        "bmr" to (tr("Bazální metabolismus (BMR)", "Basal metabolic rate (BMR)") to tr("Klidový denní energetický výdej", "Resting daily energy expenditure")),
        "metabolic_age" to (tr("Metabolický věk", "Metabolic age") to tr("Věk podle klidového výdeje energie", "Age based on resting energy expenditure")),
        "ecg" to ("EKG" to tr("Srdeční rytmus ze záznamu EKG", "Heart rhythm from an ECG recording"))
    )
    var currentOrder by remember {
        mutableStateOf(normalizeTodayWidgetOrder(initialOrder))
    }
    var showAll by remember { mutableStateOf(initialShowAll) }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Tune, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_nastaveni_widgetu_na_dnes), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold)
            }
        },
        text = {
            Column(
                Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF131722)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 12.dp)
                ) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 10.dp)) {
                            Text(stringResource(R.string.ui_zobrazit_vsechny_karty),
                                style = MaterialTheme.typography.labelLarge,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(stringResource(R.string.ui_kdyz_je_vypnuto_zobrazuji_se_jen),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8)
                            )
                        }
                        androidx.compose.material3.Switch(
                            checked = showAll,
                            onCheckedChange = { showAll = it }
                        )
                    }
                }
                Text(stringResource(R.string.ui_mente_poradi_karet_pomoci_sipek_nahoru),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(bottom = 10.dp)
                )
                currentOrder.forEachIndexed { idx, key ->
                    val meta = widgetMeta[key] ?: (key to "")
                    val widgetType = todayWidgetMetricType(key)
                    val wCfg = getMetricUiConfig(widgetType)
                    Card(
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, Color(0xFF232A3B)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF131722)),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 3.dp)
                    ) {
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 10.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            androidx.compose.material3.Surface(
                                shape = CircleShape,
                                color = wCfg.color.copy(alpha = 0.16f),
                                border = BorderStroke(1.dp, wCfg.color.copy(alpha = 0.45f)),
                                modifier = Modifier.size(30.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        wCfg.icon,
                                        contentDescription = null,
                                        tint = wCfg.color,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                            Spacer(Modifier.width(10.dp))
                            Column(Modifier.weight(1f)) {
                                Text(meta.first, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.SemiBold, color = Color.White)
                                Text(meta.second, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                IconButton(
                                    onClick = {
                                        if (idx > 0) {
                                            val list = currentOrder.toMutableList()
                                            val item = list.removeAt(idx)
                                            list.add(idx - 1, item)
                                            currentOrder = list
                                        }
                                    },
                                    enabled = idx > 0,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.ArrowUpward,
                                        contentDescription = tr("Posunout nahoru", "Move up"),
                                        tint = if (idx > 0) Color(0xFF38BDF8) else Color(0xFF475569),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                                IconButton(
                                    onClick = {
                                        if (idx < currentOrder.size - 1) {
                                            val list = currentOrder.toMutableList()
                                            val item = list.removeAt(idx)
                                            list.add(idx + 1, item)
                                            currentOrder = list
                                        }
                                    },
                                    enabled = idx < currentOrder.size - 1,
                                    modifier = Modifier.size(32.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.ArrowDownward,
                                        contentDescription = tr("Posunout dolů", "Move down"),
                                        tint = if (idx < currentOrder.size - 1) Color(0xFF38BDF8) else Color(0xFF475569),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(currentOrder, showAll); onDismiss() }) {
                Text(stringResource(R.string.ui_ulozit))
            }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { currentOrder = DEFAULT_TODAY_WIDGET_ORDER; showAll = true }) {
                    Text(stringResource(R.string.ui_obnovit_vychozi), color = Color(0xFF94A3B8))
                }
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.ui_zrusit))
                }
            }
        }
    )
}

/**
 * Obrazovka Dnes:
 * Moderní Oura Ring / Garmin Connect / Grafana Singlestat přehled, kde každá karta má na pozadí
 * bohaté atmosférické motivy (noční obloha s měsícem pro spánek, stopy pro kroky atp.)
 * s volitelným historickým oknem křivky (7d / 14d / 30d / 90d).
 * Uživatel má možnost upravit si pořadí widgetů podle vlastních preferencí.
 */
@Composable
fun TodayScreen(
    sl: ServiceLocator,
    onOpenGroups: () -> Unit = {},
    onOpenMetric: (MetricType) -> Unit = {},
    onOpenActivity: (String) -> Unit = {},
    onOpenMorningHrv: () -> Unit = {},
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var syncing by remember { mutableStateOf(false) }
    var syncMessage by rememberSaveable { mutableStateOf<String?>(null) }
    var syncMessageIsError by rememberSaveable { mutableStateOf(false) }
    var bgWindowDays by rememberSaveable { mutableStateOf(14) }
    var showReorderDialog by remember { mutableStateOf(false) }
    var currentWidgetOrder by remember { mutableStateOf(sl.settings.todayWidgetOrder) }
    var selectedPillar by rememberSaveable { mutableStateOf(OuraPillar.READINESS) }
    val showAllWidgets by sl.settings.showAllTodayWidgetsFlow.collectAsStateWithLifecycle()

    // `null` until Room delivers the first emission, so the dashboard is not recomputed once for the empty
    // placeholder and again for the real list.
    val statesOrNull by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(initialValue = null)
    val states = statesOrNull.orEmpty()
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val zoneIdStr by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    val recentActs by remember(sl) { sl.db.activities().recentSummaries(30) }.collectAsStateWithLifecycle(initialValue = emptyList())
    // Jeden „dnes“ pro celou aplikaci: přepne se o půlnoci i po návratu do popředí a po změně pásma (H1-13).
    val currentDateKey = rememberToday(sl).value.toString()
    var resumeTick by remember { mutableStateOf(0) }
    var syncDoneTick by remember { mutableStateOf(0) }
    val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, zoneIdStr) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                resumeTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    val obsWindowFrom = remember(currentDateKey, bgWindowDays) {
        LocalDate.parse(currentDateKey).minusDays(maxOf(bgWindowDays, 90).toLong()).toString()
    }
    val obsRevision by remember(sl, obsWindowFrom) { sl.db.observations().observeRevisionSince(obsWindowFrom) }.collectAsStateWithLifecycle(initialValue = null)
    val importWorkInfos by remember(ctx) { androidx.work.WorkManager.getInstance(ctx).getWorkInfosForUniqueWorkFlow("import-now") }.collectAsStateWithLifecycle(initialValue = emptyList())
    var syncTriggeredAtMs by remember { mutableStateOf<Long?>(null) }
    val isWorkRunning = importWorkInfos.any {
        it.state == androidx.work.WorkInfo.State.RUNNING || it.state == androidx.work.WorkInfo.State.ENQUEUED
    }
    LaunchedEffect(isWorkRunning, importWorkInfos, states) {
        val triggeredAt = syncTriggeredAtMs ?: return@LaunchedEffect
        if (!isWorkRunning) {
            val latestWork = importWorkInfos.firstOrNull()
            when (latestWork?.state) {
                androidx.work.WorkInfo.State.FAILED, androidx.work.WorkInfo.State.CANCELLED -> {
                    syncing = false
                    syncTriggeredAtMs = null
                    syncMessageIsError = true
                    syncMessage = tr("Synchronizace selhala.", "Sync failed.")
                }
                androidx.work.WorkInfo.State.SUCCEEDED -> {
                    syncing = false
                    syncTriggeredAtMs = null
                    syncDoneTick++
                    val recentError = states.firstOrNull { (it.lastAttemptMs ?: 0L) >= triggeredAt && !it.lastError.isNullOrBlank() }?.lastError
                    syncMessageIsError = recentError != null
                    syncMessage = if (recentError != null) tr(
                        "Synchronizace s chybou: ${app.pulse4.ui.Labels.syncError(recentError)}",
                        "Sync finished with an error: ${app.pulse4.ui.Labels.syncError(recentError)}",
                    ) else tr("Synchronizace dokončena.", "Sync finished.")
                }
                else -> Unit
            }
        }
    }

    val dashboardData by produceState<TodayDashboardBundle?>(
        initialValue = ScreenMemoryCache.todayDashboard,
        key1 = listOf(
            statesOrNull?.map { it.area to it.lastSuccessMs },
            obsRevision,
            bgWindowDays,
            units,
            currentDateKey,
            zoneIdStr,
            resumeTick,
            syncDoneTick,
        )
    ) {
        // Stale-while-revalidate: with a cached bundle for today on screen, wait for the initial Room placeholder
        // and coalesce bursts of sync writes before recomputing. If the date rolled over, refresh immediately.
        val cached = ScreenMemoryCache.todayDashboard
        if (cached != null && cached.today.toString() == currentDateKey) {
            if (statesOrNull == null && obsRevision == null) return@produceState
            kotlinx.coroutines.delay(DASHBOARD_REFRESH_DEBOUNCE_MS)
        }
        val result = withContext(Dispatchers.IO) {
            val today = LocalDate.parse(currentDateKey)
            val obsToday = sl.db.observations().forDate(today.toString()).map { it.toDomain() }
            // Grafy i pevné okno karty „Váš den“ a obvyklých hodnot jedním dotazem.
            val rangeFrom = minOf(today.minusDays((bgWindowDays - 1).toLong()), app.pulse4.ui.DaySummaries.firstDay(today)).toString()
            // Only the types the dashboard series actually use (not every metric type in the window).
            val rangeObs = TODAY_SERIES_TYPES
                .flatMap { t -> sl.db.observations().forTypeInRange(t.name, rangeFrom, today.toString()) }
                .map { it.toDomain() }
            val weightObs = runCatchingCancellable { sl.withings.trend(MetricType.WEIGHT, maxOf(bgWindowDays, 90)) }.getOrDefault(emptyList())
            val success = SyncArea.entries.associateWith { sl.db.areaStates().get(it.name)?.lastSuccessMs }

            val garminLastSyncMs = SyncArea.entries.filter { it != SyncArea.WEIGHT }
                .mapNotNull { sl.db.areaStates().get(it.name)?.lastSuccessMs }
                .maxOrNull()

            val withingsConfigured = sl.settings.withingsDirectEnabled || sl.settings.healthConnectEnabled
            val withingsLastSyncMs = if (withingsConfigured) {
                sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs
                    ?: sl.db.areaStates().get(SyncArea.WEIGHT.name)?.lastSuccessMs
            } else {
                sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs
                    // Váha přeposlaná rodičem má vlastní stav; stav připojení Withings nepřepisuje.
                    ?: sl.db.areaStates().get("family.WEIGHT")?.lastSuccessMs
            }

            val seriesMap = LinkedHashMap<MetricType, MetricSeries>()
            val latestMap = LinkedHashMap<MetricType, MetricObservation>()
            for (mType in TODAY_SERIES_TYPES) {
                seriesMap[mType] = MetricSeries.build(mType, rangeObs, today, bgWindowDays)
                val latest = rangeObs.filter { it.type == mType && !it.deleted }.maxByOrNull { it.endUtcMs ?: it.startUtcMs }
                    ?: sl.db.observations().latest(mType.name)?.toDomain()
                if (latest != null) latestMap[mType] = WatchWindows.lastSample(latest)
            }
            seriesMap[MetricType.WEIGHT] = MetricSeries.build(MetricType.WEIGHT, weightObs, today, bgWindowDays)
            val todaySleepScore = obsToday.filter { it.type == MetricType.SLEEP_SCORE && !it.deleted }.maxByOrNull { it.startUtcMs }?.value
            // Váha i složení těla jen z efektivních řádků (stejná pravidla jako Metriky, detail i sdílení) –
            // surový poslední řádek z databáze by sem vrátil cizí nebo nerozhodnuté vážení.
            val latestWeightObs = weightObs.filter { !it.deleted }.maxByOrNull { it.startUtcMs }
                ?: runCatchingCancellable { sl.withings.latestEffective(MetricType.WEIGHT) }.getOrNull()
            if (latestWeightObs != null) latestMap[MetricType.WEIGHT] = latestWeightObs

            // Rozšířené metriky složení těla a cév (Withings): načítají se jen pokud má uživatel aspoň 1 záznam.
            val extTypes = EXTENDED_BODY_WIDGET_TYPES.values.filter { sl.db.observations().latest(it.name) != null }
            val extRows = runCatchingCancellable { sl.withings.effectiveBodyRows(extTypes, maxOf(bgWindowDays, 90)) }
                .getOrDefault(emptyMap())
            val extOlder = extTypes.filter { extRows[it].isNullOrEmpty() }.takeIf { it.isNotEmpty() }
                ?.let { missing -> runCatchingCancellable { sl.withings.latestEffective(missing) }.getOrDefault(emptyMap()) }
                .orEmpty()
            for (extType in extTypes) {
                val rows = extRows[extType].orEmpty()
                val latest = rows.maxByOrNull { it.startUtcMs } ?: extOlder[extType] ?: continue
                seriesMap[extType] = MetricSeries.build(extType, rows, today, bgWindowDays)
                latestMap[extType] = latest
            }

            val latestEcgObs = pickLatestEcgObservation(
                runCatchingCancellable { sl.withings.effectiveBodyRows(ECG_METRIC_TYPES, 30) }.getOrDefault(emptyMap()).values.flatten()
            ) ?: pickLatestEcgObservation(
                runCatchingCancellable { sl.withings.latestEffective(ECG_METRIC_TYPES) }.getOrDefault(emptyMap()).values.toList()
            )

            val usualByType = latestMap.mapNotNull { (type, latest) ->
                val day = latest.localDate?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return@mapNotNull null
                val rows = when (type) {
                    MetricType.WEIGHT -> weightObs
                    in TODAY_SERIES_TYPES -> rangeObs
                    else -> extRows[type].orEmpty()
                }
                app.pulse4.ui.UsualValue.of(type, rows, day)?.let { type to it }
            }.toMap()

            TodayDashboardBundle(
                today = today,
                cards = TodayCards.build(obsToday, success, fmt),
                seriesByType = seriesMap,
                todaySleepScore = todaySleepScore,
                latestWeightObs = latestWeightObs,
                latestEcgObs = DashboardEcg.recent(latestEcgObs, today),
                garminLastSyncMs = garminLastSyncMs,
                withingsLastSyncMs = withingsLastSyncMs,
                withingsAccount = sl.db.areaStates().get("withings.WEIGHT")?.lastSuccessMs != null,
                latestByType = latestMap,
                syncByArea = success,
                readiness = loadReadinessInputs(sl.db, today),
                daySummary = app.pulse4.ui.DaySummaries.of(rangeObs, today),
                usualByType = usualByType,
            )
        }
        ScreenMemoryCache.todayDashboard = result
        value = result
    }

    val loaded = dashboardData
    if (loaded == null) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(48.dp))
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.ui_nacitani_dnesniho_prehledu), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    val today = loaded.today
    val cards = loaded.cards
    val seriesByType = loaded.seriesByType
    val sleepScore = loaded.todaySleepScore

    val wState by sl.withings.state.collectAsStateWithLifecycle()
    // StrictMode (L5): loadWebSession čte a dešifruje soubor – nikdy v kompozici na hlavním vlákně.
    val webSession = io(wState) { sl.withings.loadWebSession() }.value
    val wNeedsLogin = wState is app.pulse4.android.di.WithingsUiState.Failed ||
        (sl.settings.withingsDirectEnabled && webSession != null && !webSession.isConnected())
    var showWithingsLoginDialogOnToday by remember { mutableStateOf(false) }

    if (showWithingsLoginDialogOnToday) {
        WithingsWebLoginDialog(
            sl = sl,
            mode = WithingsDialogMode.Reconnect,
            onDismiss = { showWithingsLoginDialogOnToday = false },
            onSuccess = { profile ->
                showWithingsLoginDialogOnToday = false
                syncMessageIsError = false
                syncMessage = tr("Withings spojení obnoveno (${profile.displayName}).", "Withings connection restored (${profile.displayName}).")
                app.pulse4.android.work.Scheduler.importNow(ctx)
                app.pulse4.android.work.HealthConnectManualSync.start(sl)
            }
        )
    }

    if (showReorderDialog) {
        WidgetOrderReorderDialog(
            initialOrder = currentWidgetOrder,
            initialShowAll = showAllWidgets,
            onSave = { newOrder, newShowAll ->
                scope.launch(Dispatchers.IO) {
                    sl.settings.todayWidgetOrder = newOrder
                    sl.settings.showAllTodayWidgets = newShowAll
                }
                currentWidgetOrder = newOrder
            },
            onDismiss = { showReorderDialog = false }
        )
    }

    // Den aktivity = den startu v pásmu, kde byla zaznamenána, stejně jako v seznamu Aktivit (H1-13, DayWindow).
    val todayActivities = remember(recentActs, today, zoneIdStr) {
        val z = runCatchingCancellable { ZoneId.of(zoneIdStr) }.getOrDefault(ZoneId.systemDefault())
        filterTopLevelActivities(recentActs).filter { act ->
            app.pulse4.ui.DayWindow.activityDay(act.startUtcMs, act.zoneId, z) == today
        }
    }

    val dayStillOpen = OuraScoreCalculator.isActivityDayOpen(
        java.time.LocalTime.now(runCatchingCancellable { ZoneId.of(zoneIdStr) }.getOrDefault(ZoneId.systemDefault()))
    )
    val ouraPillarStates = remember(seriesByType, sleepScore, loaded.latestWeightObs, loaded.latestEcgObs, todayActivities, loaded.readiness, dayStillOpen) {
        OuraScoreCalculator.calculate(
            seriesByType = seriesByType,
            todaySleepScore = sleepScore,
            latestWeightObs = loaded.latestWeightObs,
            latestEcgObs = loaded.latestEcgObs,
            fmt = fmt,
            todayActivities = todayActivities,
            readiness = loaded.readiness,
            dayStillOpen = dayStillOpen,
        )
    }

    val latestAct = remember(recentActs) { pickLatestTopLevelActivity(recentActs) }
    val normalizedOrder = remember(currentWidgetOrder) { normalizeTodayWidgetOrder(currentWidgetOrder) }
    val allVisibleKeys = remember(normalizedOrder, loaded.latestByType, loaded.latestEcgObs) {
        normalizedOrder.filter { key ->
            key in CORE_TODAY_WIDGET_KEYS || todayWidgetMetricType(key) in loaded.latestByType
        }
    }
    val pillarVisibleKeys = remember(selectedPillar, allVisibleKeys) {
        val pillarSet = selectedPillar.widgetKeys.toSet()
        allVisibleKeys.filter { it in pillarSet }.ifEmpty { selectedPillar.widgetKeys.filter { it in CORE_TODAY_WIDGET_KEYS } }
    }
    val displayedKeys = if (showAllWidgets) allVisibleKeys else pillarVisibleKeys

    // Helper: každá karta ukazuje dnešní hodnotu nebo poslední naměřenou hodnotu + čas posledního syncu
    fun formatMetricValue(type: MetricType, value: Double): String = when (type) {
        MetricType.SLEEP_DURATION -> fmt.sleep(value)
        MetricType.BODY_BATTERY -> fmt.number(value, 0)
        MetricType.HRV, MetricType.HRV_MORNING -> "${fmt.number(value, 0)} ms"
        MetricType.RESTING_HEART_RATE -> "${fmt.number(value, 0)} bpm"
        MetricType.STRESS, MetricType.STEPS, MetricType.FLOORS -> fmt.number(value, 0)
        MetricType.SPO2 -> "${fmt.number(value, 0)} %"
        MetricType.RESPIRATION -> "${fmt.number(value, 1)} d/min"
        MetricType.WEIGHT -> fmt.weight(value)
        MetricType.BODY_FAT, MetricType.BODY_WATER -> "${fmt.number(value, 1)} %"
        MetricType.MUSCLE_MASS, MetricType.BONE_MASS, MetricType.FAT_FREE_MASS -> fmt.weight(value, 1)
        MetricType.VISCERAL_FAT -> fmt.number(value, 0)
        MetricType.PULSE_WAVE_VELOCITY -> "${fmt.number(value, 1)} m/s"
        MetricType.VASCULAR_AGE, MetricType.METABOLIC_AGE -> "${fmt.number(value, 0)} let"
        MetricType.BMR, MetricType.CALORIES, MetricType.ACTIVE_CALORIES -> "${fmt.number(value, 0)} kcal"
        MetricType.DISTANCE -> fmt.km(value)
        MetricType.ASCENT, MetricType.ALTITUDE -> fmt.elevation(value)
        MetricType.INTENSITY_MINUTES -> "${fmt.number(value, 0)} min"
        else -> fmt.number(value, 1)
    }

    fun syncTimeFor(type: MetricType): Long? = when (type) {
        MetricType.SLEEP_DURATION, MetricType.RESPIRATION -> loaded.syncByArea[SyncArea.SLEEP] ?: loaded.garminLastSyncMs ?: loaded.withingsLastSyncMs
        MetricType.BODY_BATTERY -> loaded.syncByArea[SyncArea.BODY_BATTERY] ?: loaded.garminLastSyncMs
        MetricType.HRV -> loaded.syncByArea[SyncArea.HRV] ?: loaded.garminLastSyncMs
        MetricType.RESTING_HEART_RATE, MetricType.SPO2 -> loaded.syncByArea[SyncArea.HEART_RATE] ?: loaded.garminLastSyncMs ?: loaded.withingsLastSyncMs
        MetricType.STRESS -> loaded.syncByArea[SyncArea.STEPS_STRESS] ?: loaded.garminLastSyncMs
        MetricType.STEPS -> loaded.syncByArea[SyncArea.STEPS_STRESS] ?: loaded.garminLastSyncMs ?: loaded.withingsLastSyncMs
        MetricType.WEIGHT,
        MetricType.BODY_FAT,
        MetricType.MUSCLE_MASS,
        MetricType.BODY_WATER,
        MetricType.BONE_MASS,
        MetricType.VISCERAL_FAT,
        MetricType.PULSE_WAVE_VELOCITY,
        MetricType.VASCULAR_AGE,
        MetricType.BMR,
        MetricType.METABOLIC_AGE,
        MetricType.ECG -> loaded.withingsLastSyncMs ?: loaded.syncByArea[SyncArea.WEIGHT]
        else -> loaded.garminLastSyncMs
    }

    fun atmosphereFor(type: MetricType) = when (type) {
        MetricType.SLEEP_DURATION -> MetricAtmosphereCatalog.Sleep
        MetricType.BODY_BATTERY -> MetricAtmosphereCatalog.BodyBattery
        MetricType.HRV, MetricType.HRV_MORNING -> MetricAtmosphereCatalog.Hrv
        MetricType.RESTING_HEART_RATE -> MetricAtmosphereCatalog.RestingHr
        MetricType.STRESS -> MetricAtmosphereCatalog.Stress
        MetricType.STEPS, MetricType.ALTITUDE, in WatchWindows.RUNNING_TOTALS -> MetricAtmosphereCatalog.Steps
        MetricType.SPO2, MetricType.RESPIRATION -> MetricAtmosphereCatalog.Sleep
        MetricType.WEIGHT, MetricType.VISCERAL_FAT, MetricType.BMR, MetricType.METABOLIC_AGE, MetricType.MUSCLE_MASS -> MetricAtmosphereCatalog.Weight
        MetricType.BODY_FAT -> MetricAtmosphereCatalog.BodyFat
        MetricType.BODY_WATER -> MetricAtmosphereCatalog.BodyWater
        MetricType.BONE_MASS -> MetricAtmosphereCatalog.BoneMass
        MetricType.PULSE_WAVE_VELOCITY, MetricType.VASCULAR_AGE -> MetricAtmosphereCatalog.RestingHr
        MetricType.ECG -> MetricAtmosphereCatalog.Ecg
        else -> MetricAtmosphereCatalog.Hrv
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
    ) {
        item(key = "today_header") {
            // Vzdušná minimalistická hlavička s kulatými skleněnými akcemi (sjednocená napříč záložkami)
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(Color(0xFF2DD4BF), CircleShape)
                        )
                        Text(stringResource(R.string.ui_sovereign_biometrics_horizont),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF2DD4BF),
                            letterSpacing = 1.4.sp,
                            fontSize = 10.sp
                        )
                    }
                    Text(stringResource(R.string.ui_dnesni_horizont),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    // Kulaté skleněné tlačítko pro nahrání Demo dat (jen vývojářská verze – nikdy nemíchat do reálných dat)
                    if (app.pulse4.android.BuildConfig.DEBUG) Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF0C1523))
                            .border(BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.35f)), CircleShape)
                            .clickable {
                                ctx.sendBroadcast(android.content.Intent("app.pulse4.debug.SEED_DEMO").setPackage(ctx.packageName))
                                syncMessageIsError = false
                                syncMessage = tr("Požadavek na ukázková data odeslán.", "Demo data request sent.")
                            },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.PlayArrow,
                            contentDescription = tr("Nahrát demo data", "Load demo data"),
                            tint = Color(0xFF2DD4BF),
                            modifier = Modifier.size(18.dp)
                        )
                    }

                    // Kulaté skleněné tlačítko pro úpravu pořadí karet
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .clip(CircleShape)
                            .background(Color(0xFF0C1523))
                            .border(BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)), CircleShape)
                            .clickable { showReorderDialog = true },
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = tr("Uspořádání karet", "Arrange cards"),
                            tint = Color(0xFF38BDF8),
                            modifier = Modifier.size(17.dp)
                        )
                    }

                    // Kompaktní skleněné pilulkové tlačítko Sync
                    Box(
                        modifier = Modifier
                            .height(36.dp)
                            .clip(RoundedCornerShape(18.dp))
                            .background(Color(0xFF0E1B2C))
                            .border(BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.45f)), RoundedCornerShape(18.dp))
                            .clickable(enabled = !syncing && !isWorkRunning) {
                                syncing = true
                                syncTriggeredAtMs = System.currentTimeMillis()
                                syncMessageIsError = false
                                syncMessage = null
                                app.pulse4.android.work.Scheduler.importNow(ctx)
                                app.pulse4.android.work.HealthConnectManualSync.start(sl)
                            }
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Outlined.Sync,
                                contentDescription = tr("Synchronizovat", "Sync"),
                                tint = Color(0xFF2DD4BF),
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(Modifier.width(5.dp))
                            Text(
                                if (syncing || isWorkRunning) "…" else "Sync",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                ),
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                        }
                    }
                }
            }

            if (wNeedsLogin) {
                Card(
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF450A0A)),
                    border = BorderStroke(1.dp, Color(0xFFEF4444).copy(alpha = 0.8f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
                        .clickable { showWithingsLoginDialogOnToday = true }
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Outlined.Warning,
                            contentDescription = null,
                            tint = Color(0xFFEF4444),
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(stringResource(R.string.ui_withings_vyzaduje_prihlaseni),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            val failReason = (wState as? app.pulse4.android.di.WithingsUiState.Failed)?.message?.takeIf { it.isNotBlank() }
                            Text(
                                failReason?.let { tr("$it Klepněte pro přihlášení.", "$it Tap to sign in.") } ?: tr("Klepněte a přihlaste se znovu heslem", "Tap and sign in again with your password"),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFCA5A5),
                                maxLines = 4
                            )
                        }
                    }
                }
            }

            syncMessage?.let {
                val msgColor = if (syncMessageIsError) Color(0xFFEF4444) else Color(0xFF10B981)
                val msgIcon = if (syncMessageIsError) Icons.Outlined.WarningAmber else Icons.Outlined.CheckCircle
                Row(
                    modifier = Modifier.padding(top = 6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        msgIcon,
                        contentDescription = null,
                        tint = msgColor,
                        modifier = Modifier.size(14.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = msgColor)
                }
            }
            Spacer(Modifier.height(10.dp))
        }

        // 0. „Váš den“: co se dnes liší od obvyklého, dřív než čísla
        loaded.daySummary?.takeIf { it.night !is app.pulse4.analytics.NightDeviation.Result.NoData }?.let { summary ->
            item(key = "today_day_summary") {
                DaySummaryCard(
                    summary,
                    readinessLowered = app.pulse4.analytics.Readiness.evaluate(loaded.readiness).lowered,
                    lastSyncMs = loaded.garminLastSyncMs,
                    onOpenMetric = onOpenMetric,
                )
                Spacer(Modifier.height(12.dp))
            }
        }

        // 1. Hlavní atmosférická karta (4 pilíře + Living Halo prstenec) — v LazyColumn se po odscrollování automaticky pozastaví animace
        item(key = "today_hero") {
            OuraHorizonHeroCard(
                sl = sl,
                pillarStates = ouraPillarStates,
                selectedPillar = selectedPillar,
                onSelectPillar = { selectedPillar = it },
                onOpenMetric = onOpenMetric,
                sources = listOfNotNull("Garmin".takeIf { loaded.garminLastSyncMs != null }, "Withings".takeIf { loaded.withingsAccount }),
            )
            Spacer(Modifier.height(12.dp))
        }

        // 1b. Ranní měření HRV přes Bluetooth (hrudní pás / hodinky ve vysílání tepu)
        item(key = "today_morning_hrv") {
            MorningHrvTodayEntry(sl, dateKey = currentDateKey, revision = obsRevision, onClick = onOpenMorningHrv)
            Spacer(Modifier.height(12.dp))
        }

        // 2. Kompaktní P2P Kruh Důvěry (Reticulum Mesh)
        item(key = "today_circles") {
            OuraCirclesMeshSection(
                sl = sl,
                onOpenGroups = onOpenGroups,
                onInvite = onOpenGroups
            )
        }

        // 3. Poslední sportovní aktivita (Garmin FIT), pokud je k dispozici
        if (latestAct != null) {
            item(key = "today_latest_act") {
                Spacer(Modifier.height(12.dp))
                OuraFeaturedActivityBanner(
                    activity = latestAct,
                    fmt = fmt,
                    onClick = { onOpenActivity(latestAct.id) }
                )
            }
        }

        // 4. Hlavička sekce biometrických karet
        item(key = "today_cards_header") {
            Spacer(Modifier.height(16.dp))
            ContentWithActions(
                Modifier.fillMaxWidth().padding(vertical = 4.dp),
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF101A28))
                                .clickable {
                                    bgWindowDays = when (bgWindowDays) {
                                        7 -> 14
                                        14 -> 30
                                        30 -> 90
                                        else -> 7
                                    }
                                }
                                .padding(horizontal = 9.dp, vertical = 5.dp)
                        ) {
                            Text(
                                tr("Graf ${bgWindowDays}d ↻", "Chart ${bgWindowDays}d ↻"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                                color = Color(0xFF94A3B8)
                            )
                        }

                        Box(
                            modifier = Modifier
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (showAllWidgets) selectedPillar.primaryColor.copy(alpha = 0.20f) else Color(0xFF101A28))
                                .clickable {
                                    val next = !showAllWidgets
                                    scope.launch(Dispatchers.IO) { sl.settings.showAllTodayWidgets = next }
                                }
                                .padding(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text(
                                if (showAllWidgets) tr("Jen tato oblast (${pillarVisibleKeys.size})", "This area only (${pillarVisibleKeys.size})") else tr("Vše (${allVisibleKeys.size})", "All (${allVisibleKeys.size})"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (showAllWidgets) selectedPillar.primaryColor else Color(0xFF38BDF8)
                            )
                        }
                    }
                },
            ) {
                Column {
                    Text(
                        if (showAllWidgets) tr("VŠECHNY KARTY", "ALL CARDS")
                        else tr("OBLAST: ${selectedPillar.title.uppercase()}", "AREA: ${selectedPillar.title.uppercase()}"),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = selectedPillar.primaryColor,
                        letterSpacing = 1.1.sp
                    )
                    val syncParts = buildList {
                        loaded.garminLastSyncMs?.let { add("Garmin ${fmt.time(it)}") }
                        loaded.withingsLastSyncMs?.let { add("${if (loaded.withingsAccount) "Withings" else tr(tr("Váha", "Weight"), "Weight")} ${fmt.time(it)}") }
                    }
                    Text(
                        if (syncParts.isNotEmpty()) tr("Načteno: ${syncParts.joinToString(" · ")}", "Loaded: ${syncParts.joinToString(" · ")}")
                        else tr("Klepnutím otevřete detail", "Tap to open detail"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8),
                        fontSize = 10.sp
                    )
                }
            }
            Spacer(Modifier.height(6.dp))
        }

        // 5. Biometrické karty — skládají se postupně až při scrollu (LazyColumn)
        items(items = displayedKeys, key = { "today_card_$it" }) { key ->
            when (key) {
                "ecg" -> {
                    val ecgCfg = getMetricUiConfig(MetricType.ECG)
                    val atmo = MetricAtmosphereCatalog.Ecg
                    val latestEcg = loaded.latestEcgObs
                    val syncMs = syncTimeFor(MetricType.ECG)
                    if (latestEcg != null) {
                        val isEcgToday = latestEcg.localDate == today.toString()
                        val ecgDet = parseEcgOrigin(latestEcg.origin, latestEcg.value)
                        val ecgStatusBadge = when (ecgDet.afibClassification) {
                            0 -> if (isEcgToday) tr("AFib nezjištěna", "No AFib detected") else tr(
                                "AFib nezjištěna · ${formatShortLocalDate(latestEcg.localDate) ?: ""}",
                                "No AFib detected · ${formatShortLocalDate(latestEcg.localDate) ?: ""}",
                            )
                            1 -> tr("AFib detekována", "AFib detected")
                            2 -> tr("Neprůkazný záznam", "Inconclusive recording")
                            else -> if (isEcgToday) tr("Dnes", "Today") else tr(
                                "Poslední (${formatShortLocalDate(latestEcg.localDate) ?: fmt.time(latestEcg.startUtcMs)})",
                                "Latest (${formatShortLocalDate(latestEcg.localDate) ?: fmt.time(latestEcg.startUtcMs)})",
                            )
                        }
                        val ecgValFormatted = when (latestEcg.type.name) {
                            "ECG_HR" -> "${fmt.number(latestEcg.value, 0)} bpm"
                            "ECG_QTC" -> "${fmt.number(latestEcg.value, 0)} ms QTc"
                            "ECG_QRS" -> "${fmt.number(latestEcg.value, 0)} ms QRS"
                            "ECG_AFIB" -> when (latestEcg.value.toInt()) {
                                0 -> tr("AFib nezjištěna", "No AFib detected")
                                1 -> tr("AFib detekována", "AFib detected")
                                2 -> tr("Neprůkazný", "Inconclusive")
                                else -> tr("Neznámý", "Unknown")
                            }
                            else -> {
                                val parts = buildList {
                                    ecgDet.heartRate?.let { add("$it bpm") }
                                    ecgDet.qtcMs?.let { add("$it ms QTc") }
                                }
                                if (parts.isNotEmpty()) parts.joinToString(" · ") else fmt.number(latestEcg.value, 0)
                            }
                        }
                        val ecgReading: Reading<String> = Reading.Value(
                            ecgValFormatted,
                            latestEcg.startUtcMs,
                            syncMs ?: 0L
                        )
                        SinglestatCard(
                            title = ecgCfg.title,
                            icon = ecgCfg.icon,
                            reading = ecgReading,
                            historyValues = emptyList(),
                            accentColor = ecgCfg.color,
                            artworkRes = atmo.artworkRes,
                            motifKind = atmo.motifKind,
                            heroTopColor = atmo.heroTopColor,
                            lastSyncMs = syncMs,
                            windowLabel = "${bgWindowDays}d",
                            deltaLabel = null,
                            statusLabel = ecgStatusBadge,
                            valueColor = when {
                                ecgDet.afibClassification == 1 -> Color(0xFFEF4444)
                                !isEcgToday -> Color(0xFFF59E0B)
                                else -> Color.White
                            },
                            onClick = { onOpenMetric(MetricType.ECG) }
                        )
                    } else {
                        SinglestatCard(
                            title = ecgCfg.title,
                            icon = ecgCfg.icon,
                            reading = if (syncMs != null) Reading.DeviceDoesNotMeasure else Reading.NotSyncedYet,
                            historyValues = emptyList(),
                            accentColor = ecgCfg.color,
                            artworkRes = atmo.artworkRes,
                            motifKind = atmo.motifKind,
                            heroTopColor = atmo.heroTopColor,
                            lastSyncMs = syncMs,
                            windowLabel = "${bgWindowDays}d",
                            deltaLabel = null,
                            statusLabel = null,
                            onClick = { onOpenMetric(MetricType.ECG) }
                        )
                    }
                }
                else -> {
                    val mType = todayWidgetMetricType(key)
                    val cfg = getMetricUiConfig(mType)
                    val atmo = atmosphereFor(mType)
                    val s = seriesByType[mType]
                    val rawVals = s?.values ?: emptyList()
                    val isWeightUnitMetric = mType in setOf(
                        MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BONE_MASS, MetricType.FAT_FREE_MASS
                    )
                    val chartVals = when {
                        mType == MetricType.SLEEP_DURATION -> rawVals.map { it?.div(3600.0) }
                        isWeightUnitMetric -> rawVals.map { it?.let(fmt::convertWeight) }
                        else -> rawVals.map { it?.times(fmt.lengthScale(mType)) }
                    }
                    val card = cards.firstOrNull { it.key == key }
                    val todayReading = card?.reading as? Reading.Value<String>
                    val latestObs = loaded.latestByType[mType]
                    val syncMs = syncTimeFor(mType)
                    val isToday = todayReading != null || latestObs?.localDate == today.toString()

                    val reading: Reading<String> = when {
                        todayReading != null -> todayReading.copy(fetchedAtUtcMs = todayReading.fetchedAtUtcMs.takeIf { it > 0L } ?: (syncMs ?: 0L))
                        latestObs != null -> Reading.Value(
                            value = formatMetricValue(mType, latestObs.value),
                            measuredAtUtcMs = latestObs.endUtcMs ?: latestObs.startUtcMs,
                            fetchedAtUtcMs = syncMs ?: 0L
                        )
                        syncMs != null -> Reading.DeviceDoesNotMeasure
                        else -> Reading.NotSyncedYet
                    }

                    // Body Battery se s obvyklým dnem srovnává jen denním maximem, ne stavem během dne.
                    val currentNumeric = rawVals.lastOrNull() ?: latestObs?.takeUnless { mType == MetricType.BODY_BATTERY && WatchWindows.isWindow(it) }?.value
                    val comparison = usualComparison(mType, currentNumeric, loaded.usualByType[mType], isToday, cfg.unit)

                    val statusBadge = when {
                        reading !is Reading.Value -> null
                        mType == MetricType.SLEEP_DURATION && isToday && sleepScore != null -> tr("Skóre ${sleepScore.toInt()}/100", "Score ${sleepScore.toInt()}/100")
                        isToday -> tr("Dnes", "Today")
                        else -> tr(
                            "Poslední (${formatShortLocalDate(latestObs?.localDate) ?: fmt.time(reading.measuredAtUtcMs)})",
                            "Latest (${formatShortLocalDate(latestObs?.localDate) ?: fmt.time(reading.measuredAtUtcMs)})",
                        )
                    }
                    val valueCol = if (reading is Reading.Value && !isToday) Color(0xFFF59E0B) else Color.White

                    SinglestatCard(
                        title = cfg.title,
                        icon = cfg.icon,
                        reading = reading,
                        historyValues = chartVals,
                        accentColor = cfg.color,
                        artworkRes = atmo.artworkRes,
                        motifKind = atmo.motifKind,
                        heroTopColor = atmo.heroTopColor,
                        lastSyncMs = syncMs,
                        measuredLabel = if (todayReading != null) card.measuredLabel else latestObs?.let { app.pulse4.ui.MeasuredAt.label(it, fmt) },
                        windowLabel = "${bgWindowDays}d",
                        subtitle = comparison,
                        statusLabel = statusBadge,
                        valueColor = valueCol,
                        onClick = { onOpenMetric(mType) }
                    )
                }
            }
        }

        item(key = "today_footer") {
            Spacer(Modifier.height(16.dp))
            Row(
                Modifier.fillMaxWidth().padding(bottom = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Pulse4 v${app.pulse4.android.BuildConfig.VERSION_NAME} (${app.pulse4.android.BuildConfig.VERSION_CODE})",
                    style = MaterialTheme.typography.labelSmall,
                    color = MutedText,
                    fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily,
                    fontSize = 10.sp
                )
            }
        }
    }
}

@Composable
fun MetricInfoIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    tint: Color = Color(0xFF38BDF8)
) {
    Box(
        modifier = modifier
            .size(28.dp)
            .clip(CircleShape)
            .background(Color(0xFF1E293B))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = Icons.Outlined.Info,
            contentDescription = tr("Informace o metrice", "About this metric"),
            tint = tint,
            modifier = Modifier.size(16.dp)
        )
    }
}

@Composable
fun MetricInfoPopupDialog(
    type: MetricType,
    cfg: MetricUiConfig,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_rozumim), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold)
            }
        },
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier.size(32.dp).clip(CircleShape).background(cfg.color.copy(alpha = 0.2f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(cfg.icon, contentDescription = null, tint = cfg.color, modifier = Modifier.size(18.dp))
                }
                Spacer(Modifier.width(10.dp))
                Text(cfg.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    cfg.explanation,
                    style = MaterialTheme.typography.bodyMedium,
                    color = Color(0xFFCBD5E1),
                    lineHeight = 20.sp
                )
                Card(
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF1E293B)),
                    shape = RoundedCornerShape(12.dp)
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Assessment, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_jednotka_interpretace), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8))
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            when (type.name) {
                                "ECG", "ECG_HR", "ECG_QTC", "ECG_QRS", "ECG_AFIB" -> tr(
                                    "Klasifikace přístroje (AFib nezjištěna / AFib detekována / Neprůkazný záznam). Hodnoty QTc a QRS jsou zobrazeny tak, jak je přístroj změřil; aplikace je neposuzuje. Není lékařská diagnóza, výsledek případně proberte s lékařem.",
                                    "Device classification (No AFib detected / AFib detected / Inconclusive recording). QTc and QRS values are shown as the device measured them; the app does not assess them. Not a medical diagnosis, discuss the result with a doctor if needed.",
                                )
                                "VISCERAL_FAT" -> tr(
                                    "Index viscerálního tuku 0–20 (bioimpedance Withings). Zařazení výrobce: 0–5 včetně normální, nad 5 vysoký. Není lékařská diagnóza.",
                                    "Visceral fat index 0–20 (Withings bioimpedance). Manufacturer's classification: 0–5 inclusive normal, above 5 high. Not a medical diagnosis.",
                                )
                                else -> when (type) {
                                MetricType.HRV -> tr(
                                    "Proměnlivost tepu v milisekundách. Stav se hodnotí vůči vašemu osobnímu pásmu z posledních 60 dní; v grafu je vyznačeno běžné rozmezí (P25–P75) zobrazeného období.",
                                    "Heart rate variability in milliseconds. The state is assessed against your personal range from the last 60 days; the chart marks the usual range (P25–P75) of the period shown.",
                                )
                                MetricType.RESTING_HEART_RATE -> tr(
                                    "Klidový tep v bpm tak, jak jej určil zdroj (Garmin: nejnižší klidový průměr dne; jiné zdroje se mohou lišit). Sledujte hlavně vlastní trend.",
                                    "Resting heart rate in bpm as determined by the source (Garmin: the lowest resting average of the day; other sources may differ). Follow mainly your own trend.",
                                )
                                MetricType.SLEEP_DURATION -> tr(
                                    "Doporučené rozmezí pro dospělého je 7 až 9 hodin kvalitního spánku za noc.",
                                    "The recommended range for an adult is 7 to 9 hours of good sleep per night.",
                                )
                                MetricType.BODY_BATTERY -> tr(
                                    "Skóre 0–100, v grafech je hodnotou dne denní maximum. Pásma Garminu: 76–100 vysoká rezerva, 51–75 střední, 26–50 nízká, 0–25 velmi nízká.",
                                    "Score 0–100, in charts the value of the day is the daily maximum. Garmin ranges: 76–100 high reserve, 51–75 medium, 26–50 low, 0–25 very low.",
                                )
                                MetricType.STRESS -> tr(
                                    "Skóre 0–100 z variability tepu. 0–25 klid/regenerace, 26–50 nízký stres, 51–75 střední, 76–100 vysoký stres.",
                                    "Score 0–100 from heart rate variability. 0–25 calm/recovery, 26–50 low stress, 51–75 medium, 76–100 high stress.",
                                )
                                MetricType.BODY_FAT -> tr(
                                    "Podíl tuku v těle (%), odhad z bioimpedance. Mezi dny kolísá s hydratací; sledujte hlavně vlastní dlouhodobý trend.",
                                    "Share of body fat (%), a bioimpedance estimate. It varies between days with hydration; follow mainly your own long-term trend.",
                                )
                                MetricType.MUSCLE_MASS -> tr(
                                    "Svalová hmota podle Withings (odhad z bioimpedance: beztuková hmota bez kostí). Sledujte hlavně vlastní dlouhodobý trend.",
                                    "Muscle mass according to Withings (bioimpedance estimate: fat-free mass without bone). Follow mainly your own long-term trend.",
                                )
                                MetricType.BODY_WATER -> tr(
                                    "Celková tělesná voda. Zdravé referenční rozmezí je přibližně 50–65 % tělesné hmotnosti.",
                                    "Total body water. The healthy reference range is about 50–65 % of body weight.",
                                )
                                MetricType.BONE_MASS -> tr(
                                    "Minerální kostní hmota. Obvykle 2,5–4,0 kg u dospělého člověka.",
                                    "Mineral bone mass. Usually 2.5–4.0 kg in an adult.",
                                )
                                MetricType.VASCULAR_AGE -> tr(
                                    "Cévní věk odvozený z rychlosti pulzní vlny (PWV). Ideální stav je cévní věk nižší nebo rovný chronologickému věku.",
                                    "Vascular age derived from pulse wave velocity (PWV). Ideally it is lower than or equal to your actual age.",
                                )
                                MetricType.PULSE_WAVE_VELOCITY -> tr(
                                    "Rychlost šíření pulzní vlny v m/s. S věkem přirozeně roste a Withings ji hodnotí vůči věku; nižší hodnota znamená pružnější tepny. Sledujte hlavně vlastní trend.",
                                    "Pulse wave velocity in m/s. It naturally rises with age and Withings rates it relative to age; a lower value means more elastic arteries. Follow mainly your own trend.",
                                )
                                MetricType.BMR -> tr(
                                    "Klidový energetický výdej v kcal bez započtení fyzické aktivity. Závisí přímo na množství svalové tkáně.",
                                    "Resting energy expenditure in kcal without physical activity. It depends directly on the amount of muscle tissue.",
                                )
                                MetricType.SPO2 -> tr(
                                    "Nasycení krve kyslíkem v %. Normální hodnoty jsou 95–100 %.",
                                    "Blood oxygen saturation in %. Normal values are 95–100 %.",
                                )
                                else -> tr(
                                    "Jednotka: ${cfg.unit.ifBlank { "bezrozměrná" }}. Sledováno v kontextu dlouhodobých trendů a osobního optima.",
                                    "Unit: ${cfg.unit.ifBlank { "unitless" }}. Followed in the context of long-term trends and your personal optimum.",
                                )
                            }
                            },
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }
        }
    )
}

@Composable
fun EcgLeadStripCanvas(
    modifier: Modifier = Modifier,
    color: Color = Color(0xFFF43F5E),
) {
    Canvas(modifier = modifier) {
        val width = size.width
        val height = size.height
        if (width <= 0 || height <= 0) return@Canvas

        val gridStep = 16f
        var xGrid = 0f
        while (xGrid < width) {
            drawLine(
                color = Color(0xFF1E293B).copy(alpha = 0.5f),
                start = Offset(xGrid, 0f),
                end = Offset(xGrid, height),
                strokeWidth = 1f
            )
            xGrid += gridStep
        }
        var yGrid = 0f
        while (yGrid < height) {
            drawLine(
                color = Color(0xFF1E293B).copy(alpha = 0.5f),
                start = Offset(0f, yGrid),
                end = Offset(width, yGrid),
                strokeWidth = 1f
            )
            yGrid += gridStep
        }

        val midY = height * 0.60f
        drawLine(
            color = Color(0xFF334155),
            start = Offset(0f, midY),
            end = Offset(width, midY),
            strokeWidth = 1f
        )

        val cycleWidth = 110f
        val numCycles = (width / cycleWidth).toInt() + 2
        val path = Path()

        var started = false
        for (i in 0 until numCycles) {
            val base = i * cycleWidth
            if (!started) {
                path.moveTo(base, midY)
                started = true
            } else {
                path.lineTo(base, midY)
            }
            path.lineTo(base + cycleWidth * 0.12f, midY)
            path.cubicTo(
                base + cycleWidth * 0.16f, midY - height * 0.14f,
                base + cycleWidth * 0.22f, midY - height * 0.14f,
                base + cycleWidth * 0.26f, midY
            )
            path.lineTo(base + cycleWidth * 0.35f, midY)
            path.lineTo(base + cycleWidth * 0.38f, midY + height * 0.08f)
            path.lineTo(base + cycleWidth * 0.42f, midY - height * 0.55f)
            path.lineTo(base + cycleWidth * 0.46f, midY + height * 0.18f)
            path.lineTo(base + cycleWidth * 0.50f, midY)
            path.lineTo(base + cycleWidth * 0.62f, midY)
            path.cubicTo(
                base + cycleWidth * 0.68f, midY - height * 0.22f,
                base + cycleWidth * 0.78f, midY - height * 0.22f,
                base + cycleWidth * 0.84f, midY
            )
            path.lineTo(base + cycleWidth, midY)
        }

        drawPath(
            path = path,
            color = color,
            style = Stroke(
                width = 2.5f,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
    }
}

@Suppress("CyclomaticComplexMethod") // plochý when přes typy metrik; internal kvůli testu, záznam v baseline platil pro private
internal fun formatMetricValue(type: MetricType, v: Double): String {
    val cfg = getMetricUiConfig(type)
    return when (type) {
        MetricType.SLEEP_DURATION -> fmt.sleep(v)
        MetricType.HRV, MetricType.HRV_MORNING -> "${fmt.number(v, 0)} ms"
        MetricType.RESTING_HEART_RATE -> "${fmt.number(v, 0)} bpm"
        MetricType.BODY_BATTERY -> fmt.number(v, 0)
        MetricType.STRESS -> fmt.number(v, 0)
        MetricType.STEPS -> "${fmt.number(v, 0)} ${app.pulse4.ui.CzechPlural.word(kotlin.math.round(v).toLong(), "krok", "kroky", "kroků", "step", "steps")}"
        MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS -> fmt.weight(v, 1)
        MetricType.BONE_MASS -> fmt.weight(v, 2)
        MetricType.BODY_FAT, MetricType.BODY_WATER -> "${fmt.number(v, 1)} %"
        MetricType.SPO2 -> "${fmt.number(v, 0)} %"
        MetricType.VISCERAL_FAT -> fmt.number(v, 1)
        MetricType.VASCULAR_AGE, MetricType.METABOLIC_AGE -> "${fmt.number(v, 0)} let"
        MetricType.PULSE_WAVE_VELOCITY -> "${fmt.number(v, 1)} m/s"
        MetricType.BMR, MetricType.CALORIES, MetricType.ACTIVE_CALORIES -> "${fmt.number(v, 0)} kcal"
        MetricType.DISTANCE -> fmt.km(v)
        MetricType.ASCENT, MetricType.ALTITUDE -> fmt.elevation(v)
        MetricType.INTENSITY_MINUTES -> "${fmt.number(v, 0)} min"
        MetricType.FLOORS -> "${fmt.number(v, 0)} ${app.pulse4.ui.CzechPlural.word(kotlin.math.round(v).toLong(), "patro", "patra", "pater", "floor", "floors")}"
        MetricType.RESPIRATION -> "${fmt.number(v, 1)} brpm"
        else -> when (type.name) {
            "ECG_HR" -> "${fmt.number(v, 0)} bpm"
            "ECG_QTC" -> "${fmt.number(v, 0)} ms (QTc)"
            "ECG_QRS" -> "${fmt.number(v, 0)} ms (QRS)"
            "ECG_AFIB" -> when (v.toInt()) {
                0 -> tr("AFib nezjištěna", "No AFib detected")
                1 -> tr("AFib detekována", "AFib detected")
                2 -> tr("Neprůkazný", "Inconclusive")
                else -> tr("Neznámý", "Unknown")
            }
            "ECG" -> fmt.number(v, 0)
            else -> "${fmt.number(v, 1)} ${cfg.unit}"
        }
    }
}

enum class BodyUnitMode { KG, PERCENT }

fun isConvertibleBodyCompMetric(type: MetricType): Boolean =
    type in setOf(
        MetricType.MUSCLE_MASS,
        MetricType.FAT_FREE_MASS,
        MetricType.BONE_MASS,
        MetricType.BODY_FAT,
        MetricType.BODY_WATER
    )

fun formatBodyCompValue(
    type: MetricType,
    rawVal: Double,
    refWeightKg: Double?,
    mode: BodyUnitMode,
    includeSecondary: Boolean = false,
): String {
    if (type == MetricType.WEIGHT) return fmt.weight(rawVal)
    if (!isConvertibleBodyCompMetric(type)) return formatMetricValue(type, rawVal)
    val w = refWeightKg?.takeIf { it in 25.0..250.0 }
    val isPctNative = type in setOf(MetricType.BODY_FAT, MetricType.BODY_WATER)
    if (w == null) {
        return if (isPctNative) "${fmt.number(rawVal, 1)} %" else fmt.weight(rawVal)
    }
    val kgVal = if (isPctNative) w * (rawVal / 100.0) else rawVal
    val pctVal = if (isPctNative) rawVal else (rawVal / w) * 100.0
    val kgStr = fmt.weight(kgVal)
    val pctStr = "${fmt.number(pctVal, 1)} %"
    return if (includeSecondary) {
        if (mode == BodyUnitMode.KG) "$kgStr ($pctStr)" else "$pctStr ($kgStr)"
    } else {
        if (mode == BodyUnitMode.KG) kgStr else pctStr
    }
}

data class SegmentalBodySnapshot(
    val dateLabel: String,
    val timestampMs: Long,
    val muscleByPos: Map<Int, Double>,
    val fatByPos: Map<Int, Double>,
    val ffmByPos: Map<Int, Double>,
)

// Segments are always drawn together: pairwise CIEDE2000 >= SeriesColorAllocator.MIN_DELTA_E
// (left/right limbs used to be near-identical sky/cyan and purple/pink).
internal val BODY_SEGMENT_DEFS get() = listOf(
    Triple(2, tr("Pravá ruka", "Right arm"), Color(0xFF38BDF8)),
    Triple(3, tr("Levá ruka", "Left arm"), Color(0xFFEF4444)),
    Triple(12, tr("Trup (hrudník a břicho)", "Trunk (chest and abdomen)"), Color(0xFF10B981)),
    Triple(app.pulse4.ui.Body3DModel.SEG_RIGHT_LEG, tr("Pravá noha", "Right leg"), Color(0xFFA855F7)),
    Triple(app.pulse4.ui.Body3DModel.SEG_LEFT_LEG, tr("Levá noha", "Left leg"), Color(0xFFFCD34D)),
)

internal val HealthGreen = Color(0xFF10B981)
internal val HealthAmber = Color(0xFFF59E0B)
internal val HealthRed = Color(0xFFEF4444)

internal fun isDateInMetricsWindow(dateLabel: String?, today: LocalDate, daysCount: Int): Boolean =
    app.pulse4.ui.DayWindow.containsLastDays(app.pulse4.ui.DayWindow.parse(dateLabel), today, daysCount)

internal fun metricsPeriodLabel(daysCount: Int): String = when {
    daysCount >= 365 -> tr("1 rok", "1 year")
    else -> app.pulse4.ui.CzechPlural.days(daysCount.coerceAtLeast(1))
}

private fun parseSegmentalSnapshots(observations: List<app.pulse4.domain.MetricObservation>): List<SegmentalBodySnapshot> {
    fun parseMap(tag: String, origin: String): Map<Int, Double> {
        val part = origin.split('|').firstOrNull { it.startsWith("$tag:") }?.removePrefix("$tag:") ?: return emptyMap()
        return part.split(',').mapNotNull { kv ->
            val sp = kv.split('=')
            if (sp.size == 2) {
                val k = sp[0].toIntOrNull()
                val v = sp[1].toDoubleOrNull()
                if (k != null && v != null) k to v else null
            } else null
        }.toMap()
    }

    return observations
        .filter { !it.deleted && it.origin?.contains("|seg") == true }
        .sortedBy { it.startUtcMs }
        .mapNotNull { obs ->
            val orig = obs.origin ?: return@mapNotNull null
            val m = parseMap("segm", orig)
            val f = parseMap("segf", orig)
            val ffm = parseMap("segffm", orig)
            if (m.isEmpty() && f.isEmpty()) null
            else SegmentalBodySnapshot(
                dateLabel = obs.localDate ?: fmt.time(obs.startUtcMs),
                timestampMs = obs.startUtcMs,
                muscleByPos = m,
                fatByPos = f,
                ffmByPos = ffm
            )
        }
        .distinctBy { it.dateLabel }
}

@Composable
fun BodyCompositionStackedBar(
    weightKg: Double?,
    muscleKg: Double?,
    fatPct: Double?,
    boneKg: Double?,
    unitMode: BodyUnitMode,
    onUnitModeChange: (BodyUnitMode) -> Unit,
    modifier: Modifier = Modifier,
) {
    // HLT-3: Skrýt segmenty bez měření; bez váhy žádná konverze kg <-> %
    val w = weightKg?.takeIf { it in 25.0..250.0 }
    val mKg = muscleKg?.takeIf { it > 0.0 }
    val fPct = fatPct?.takeIf { it in 0.0..80.0 }
    val fKg = if (w != null && fPct != null) w * (fPct / 100.0) else null
    val bKg = boneKg?.takeIf { it > 0.0 }
    if (mKg == null && fPct == null && bKg == null) return
    val sumKg = listOfNotNull(mKg, fKg, bKg).sum()
    val mShare = if (mKg != null && sumKg > 0.0) (mKg / sumKg).toFloat().coerceAtLeast(0.05f) else 0f
    val fShare = if (fKg != null && sumKg > 0.0) (fKg / sumKg).toFloat().coerceAtLeast(0.05f) else 0f
    val bShare = if (bKg != null && sumKg > 0.0) (bKg / sumKg).toFloat().coerceAtLeast(0.04f) else 0f

    Card(
        modifier = modifier.fillMaxWidth().padding(vertical = 4.dp),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(
            1.dp,
            Brush.horizontalGradient(
                listOf(
                    MetricPalette.Muscle.copy(alpha = 0.55f),
                    MetricPalette.Fat.copy(alpha = 0.35f),
                    MetricPalette.Bone.copy(alpha = 0.45f)
                )
            )
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF070D17))
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = R.drawable.img_motif_body_silhouette,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.74f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        listOf(
                            Color(0xD9050912),
                            Color(0xAA070E1A),
                            Color(0x55070E1A)
                        )
                    )
                )
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text(stringResource(R.string.ui_bioimpedancni_slozeni_tela_withings),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF2DD4BF),
                            letterSpacing = 1.1.sp
                        )
                        Text(
                            if (unitMode == BodyUnitMode.KG) tr(
                                "Všechny složky těla přepočteny na kilogramy (${fmt.weightUnit()})",
                                "All body components converted to kilograms (${fmt.weightUnit()})",
                            )
                            else tr("Všechny složky těla přepočteny na procenta celkové váhy (%)", "All body components converted to a percentage of total weight (%)"),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                    ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.BODY_COMPOSITION_BAR) })
                }

                // Přepínač jednotek: Kilogramy (kg) vs Procenta (%)
                BodyUnitChips(unitMode, fmt.weightUnit(), onChange = onUnitModeChange)

                // Skládaný pruh složení těla (jen naměřené složky)
                if (sumKg > 0.0) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .height(16.dp)
                            .clip(RoundedCornerShape(8.dp))
                    ) {
                        if (mShare > 0f) {
                            Box(Modifier.weight(mShare).fillMaxSize().background(MetricPalette.Muscle))
                        }
                        if (fShare > 0f) {
                            if (mShare > 0f) Spacer(Modifier.width(2.dp))
                            Box(Modifier.weight(fShare).fillMaxSize().background(MetricPalette.Fat))
                        }
                        if (bShare > 0f) {
                            if (mShare > 0f || fShare > 0f) Spacer(Modifier.width(2.dp))
                            Box(Modifier.weight(bShare).fillMaxSize().background(MetricPalette.Bone))
                        }
                    }
                }

                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    val mText = when {
                        mKg == null -> "—"
                        unitMode == BodyUnitMode.KG -> fmt.weight(mKg)
                        w != null -> "${fmt.number((mKg / w) * 100.0, 1)} %"
                        else -> fmt.weight(mKg)
                    }
                    val fText = when {
                        fPct == null -> "—"
                        unitMode == BodyUnitMode.KG -> if (fKg != null) fmt.weight(fKg) else "${fmt.number(fPct, 1)} %"
                        else -> "${fmt.number(fPct, 1)} %"
                    }
                    val bText = when {
                        bKg == null -> "—"
                        unitMode == BodyUnitMode.KG -> fmt.weight(bKg)
                        w != null -> "${fmt.number((bKg / w) * 100.0, 1)} %"
                        else -> fmt.weight(bKg)
                    }
                    Column {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(PulseIcons.Muscle, contentDescription = null, tint = MetricPalette.Muscle, modifier = Modifier.size(13.dp))
                            Text(stringResource(R.string.ui_svaly), style = MaterialTheme.typography.labelSmall, color = MetricPalette.Muscle, fontWeight = FontWeight.Bold)
                        }
                        Text(mText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    }
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(PulseIcons.BodyFat, contentDescription = null, tint = MetricPalette.Fat, modifier = Modifier.size(13.dp))
                            Text(stringResource(R.string.ui_tuk), style = MaterialTheme.typography.labelSmall, color = MetricPalette.Fat, fontWeight = FontWeight.Bold)
                        }
                        Text(fText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    }
                    Column(horizontalAlignment = Alignment.End) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(PulseIcons.BoneMass, contentDescription = null, tint = MetricPalette.Bone, modifier = Modifier.size(13.dp))
                            Text(stringResource(R.string.ui_kosti), style = MaterialTheme.typography.labelSmall, color = MetricPalette.Bone, fontWeight = FontWeight.Bold)
                        }
                        Text(bText, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    }
                }
            }
        }
    }
}

private fun Body3DViewMode.tint(): Color = when (this) {
    Body3DViewMode.FAT -> MetricPalette.Fat
    Body3DViewMode.COMPOSITE -> Color(0xFF38BDF8)
    Body3DViewMode.MUSCLE -> MetricPalette.Muscle
}

/** Karta s 3D postavou v barvě zvoleného zobrazení. */
@Composable
private fun BodyFigureCard(tint: Color, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, tint.copy(alpha = 0.45f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0D1520))
    ) {
        Box(Modifier.fillMaxWidth()) {
            Canvas(Modifier.matchParentSize()) {
                drawRect(brush = Brush.verticalGradient(listOf(tint.copy(alpha = 0.08f), Color(0xFF0D1520), Color(0xFF060A10))))
            }
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp), content = content)
        }
    }
}

@Composable
fun SegmentalBodyCompositionSection(
    sl: ServiceLocator,
    initialModeFat: Boolean = false,
    daysCount: Int = 365,
    externalUnitMode: BodyUnitMode? = null,
    onUnitModeChange: ((BodyUnitMode) -> Unit)? = null,
) {
    var viewMode by remember(initialModeFat) {
        mutableStateOf(if (initialModeFat) Body3DViewMode.FAT else Body3DViewMode.MUSCLE)
    }
    val showFatMode = viewMode == Body3DViewMode.FAT
    var internalUnitMode by rememberSaveable { mutableStateOf(BodyUnitMode.KG) }
    val activeUnitMode = externalUnitMode ?: internalUnitMode
    val setUnitMode: (BodyUnitMode) -> Unit = { m ->
        internalUnitMode = m
        onUnitModeChange?.invoke(m)
    }
    var selectedSegmentPos by rememberSaveable { mutableStateOf<Int?>(null) }

    data class SegmentalUiBundle(
        val snapshots: List<SegmentalBodySnapshot>,
        val wholeBodySnapshots: List<WholeBody3DSnapshot>,
        val gender: Int,
        val weightByDate: Map<String, Double>,
        val visceralByDate: Map<String, Double>,
        val latestWeightKg: Double?,
        val latestVisceralFat: Double?,
    )

    val segToday by rememberToday(sl)
    val segBundle by io(listOf(daysCount, segToday)) {
        val windowDays = daysCount.coerceAtLeast(1)
        val today = segToday
        fun inWindow(obs: app.pulse4.domain.MetricObservation): Boolean =
            isDateInMetricsWindow(obs.localDate, today, windowDays)

        val muscleRows = runCatchingCancellable { sl.withings.trend(MetricType.MUSCLE_MASS, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val fatRows = runCatchingCancellable { sl.withings.trend(MetricType.BODY_FAT, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val weightRows = runCatchingCancellable { sl.withings.trend(MetricType.WEIGHT, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val visceralRows = runCatchingCancellable { sl.withings.trend(MetricType.VISCERAL_FAT, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val waterRows = runCatchingCancellable { sl.withings.trend(MetricType.BODY_WATER, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val boneRows = runCatchingCancellable { sl.withings.trend(MetricType.BONE_MASS, windowDays) }.getOrDefault(emptyList()).filter(::inWindow)
        val ws = runCatchingCancellable { sl.withings.loadWebSession() }.getOrNull()
        val primaryGender = ws?.allProfiles?.firstOrNull { it.id == ws.primaryUserId }?.gender ?: 0
        val wMap = weightRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val vMap = visceralRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val fatMap = fatRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val muscleMap = muscleRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val waterMap = waterRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val boneMap = boneRows.mapNotNull { r -> r.localDate?.let { it to r.value } }.toMap()
        val segSnaps = parseSegmentalSnapshots(muscleRows + fatRows + weightRows)
            .filter { isDateInMetricsWindow(it.dateLabel, today, windowDays) }

        // Whole-body daily timeline for standard scales (restricted strictly to the Metrics window). Složky bez rozboru
        // v den vážení se berou z posledního dřívějšího měření a nesou jeho den; nikdy z pozdějšího (H1-07).
        val latestVfFallback = visceralRows.lastOrNull()?.value
        val wholeSnaps = if (segSnaps.isEmpty()) {
            val weighDays = weightRows
                .filter { it.localDate != null && it.value in 25.0..260.0 }
                .groupBy { it.localDate!! }
                .toSortedMap()
            val days = weighDays.keys.toList()
            val fatC = app.pulse4.ui.BodyCompositionDays.carryForward(days, fatMap)
            val muscleC = app.pulse4.ui.BodyCompositionDays.carryForward(days, muscleMap)
            val waterC = app.pulse4.ui.BodyCompositionDays.carryForward(days, waterMap)
            val boneC = app.pulse4.ui.BodyCompositionDays.carryForward(days, boneMap)
            val vfC = app.pulse4.ui.BodyCompositionDays.carryForward(days, vMap)
            val weightOfDay = weighDays.mapValues { it.value.last().value }
            days.mapIndexed { i, date ->
                WholeBody3DSnapshot(
                    dateLabel = date,
                    weightKg = weighDays.getValue(date).last().value,
                    fatPct = fatC[i]?.value,
                    muscleKg = muscleC[i]?.value,
                    waterPct = waterC[i]?.value,
                    boneKg = boneC[i]?.value,
                    visceralFat = vfC[i]?.value,
                    fatOn = fatC[i]?.measuredOn,
                    muscleOn = muscleC[i]?.measuredOn,
                    waterOn = waterC[i]?.measuredOn,
                    boneOn = boneC[i]?.measuredOn,
                    visceralOn = vfC[i]?.measuredOn,
                    carriedWeights = app.pulse4.ui.BodyCompositionDays.carriedWeights(
                        date, listOf(fatC[i]?.measuredOn, muscleC[i]?.measuredOn, waterC[i]?.measuredOn, boneC[i]?.measuredOn), weightOfDay,
                    ),
                )
            }
        } else {
            emptyList()
        }

        SegmentalUiBundle(
            snapshots = segSnaps,
            wholeBodySnapshots = wholeSnaps,
            gender = primaryGender,
            weightByDate = wMap,
            visceralByDate = vMap,
            latestWeightKg = weightRows.lastOrNull()?.value,
            latestVisceralFat = latestVfFallback,
        )
    }

    val list = segBundle?.snapshots.orEmpty()
    val wholeList = segBundle?.wholeBodySnapshots.orEmpty()
    if (list.isEmpty() && wholeList.isEmpty()) return
    val activePeriodLabel = metricsPeriodLabel(daysCount)

    // Fallback: whole-body 3D composition figure for users with standard scales (without 5-segment Body Scan)
    if (list.isEmpty()) {
        var wholeSnapIdx by remember(daysCount, wholeList) { mutableStateOf(wholeList.lastIndex) }
        val safeWholeIdx = wholeSnapIdx.coerceIn(0, wholeList.lastIndex)
        val activeWhole = wholeList[safeWholeIdx]
        var genderOverride by remember { mutableStateOf(sl.settings.body3dGenderOverride) }
        val effectiveGender = genderOverride ?: (segBundle?.gender ?: 0)

        BodyFigureCard(viewMode.tint()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(Modifier.weight(1f)) {
                    Text(stringResource(R.string.ui_t_3d_postava_vaha_a_slozeni_tela),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = viewMode.tint(),
                        letterSpacing = 1.0.sp
                    )
                    Text(
                        tr("Celotělový 3D model (${activeWhole.dateLabel}) · ", "Whole-body 3D model (${activeWhole.dateLabel}) · ") +
                            if (effectiveGender == 1) tr("ženská silueta (boky & stehna)", "female figure (hips & thighs)")
                            else tr("mužská silueta (trup & břicho)", "male figure (trunk & abdomen)"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFCBD5E1)
                    )
                }
                ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.SEGMENTAL_TABLE) })
            }

            InteractiveWholeBody3DFigure(
                snapshots = wholeList,
                activeIndex = safeWholeIdx,
                onActiveIndexChange = { wholeSnapIdx = it },
                viewMode = viewMode,
                onViewModeChange = { viewMode = it },
                unitMode = activeUnitMode,
                gender = effectiveGender,
                onGenderChange = { g ->
                    genderOverride = g
                    sl.settings.body3dGenderOverride = g
                },
                periodLabel = activePeriodLabel,
            )
        }
        return
    }

    var activeSnapIdx by remember(daysCount, list) { mutableStateOf(list.lastIndex) }
    val safeSnapIdx = activeSnapIdx.coerceIn(0, list.lastIndex)
    val latest = list[safeSnapIdx]
    val prev = if (safeSnapIdx >= 1) list[safeSnapIdx - 1] else null

    val currentMap = if (showFatMode) latest.fatByPos else latest.muscleByPos
    val prevMap = if (showFatMode) prev?.fatByPos else prev?.muscleByPos
    val totalVal = currentMap.values.sum().coerceAtLeast(0.01)

    // Symetrie rukou (2 pravá vs 3 levá) a nohou (11 pravá vs 10 levá, pozice podle Withings API)
    val rightArm = currentMap[2] ?: 0.0
    val leftArm = currentMap[3] ?: 0.0
    val armDiffPct = if (rightArm + leftArm > 0.1) ((rightArm - leftArm) / ((rightArm + leftArm) / 2.0)) * 100.0 else 0.0

    val rightLeg = currentMap[app.pulse4.ui.Body3DModel.SEG_RIGHT_LEG] ?: 0.0
    val leftLeg = currentMap[app.pulse4.ui.Body3DModel.SEG_LEFT_LEG] ?: 0.0
    val legDiffPct = if (rightLeg + leftLeg > 0.1) ((rightLeg - leftLeg) / ((rightLeg + leftLeg) / 2.0)) * 100.0 else 0.0

    fun segmentPercentValue(snap: SegmentalBodySnapshot, pos: Int, fatMode: Boolean): Double? {
        val map = if (fatMode) snap.fatByPos else snap.muscleByPos
        val kg = map[pos]?.takeIf { it > 0.05 } ?: return null
        val ffm = snap.ffmByPos[pos] ?: snap.muscleByPos[pos] ?: 0.0
        val fat = snap.fatByPos[pos] ?: 0.0
        val segTot = (ffm + fat).coerceAtLeast(0.05)
        return (kg / segTot) * 100.0
    }

    BodyFigureCard(viewMode.tint()) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    when (viewMode) {
                        Body3DViewMode.FAT -> tr("TUK V ČÁSTECH TĚLA", "FAT BY BODY PART")
                        Body3DViewMode.COMPOSITE -> tr("3D POSTAVA · SVALY A TUK", "3D FIGURE · MUSCLE AND FAT")
                        Body3DViewMode.MUSCLE -> tr("SVALY V ČÁSTECH TĚLA", "MUSCLE BY BODY PART")
                    },
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.Bold,
                    color = viewMode.tint(),
                    letterSpacing = 1.0.sp
                )
                Text(
                    tr("Měření ${latest.dateLabel} · ", "Measurement ${latest.dateLabel} · ") +
                        if (activeUnitMode == BodyUnitMode.KG) tr("hodnoty v ${fmt.weightUnit()}", "values in ${fmt.weightUnit()}")
                        else tr("podíl v % dané části těla", "share in % of the body part"),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFCBD5E1)
                )
            }
            ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.SEGMENTAL_TABLE) })
        }

            // Interaktivní 3D postava tvarovaná přímo podle naměřených dat
            var genderOverride by remember { mutableStateOf(sl.settings.body3dGenderOverride) }
            val effectiveGender = genderOverride ?: (segBundle?.gender ?: 0)
            InteractiveBody3DFigure(
        snapshots = list,
        activeIndex = safeSnapIdx,
        onActiveIndexChange = { activeSnapIdx = it },
        viewMode = viewMode,
        onViewModeChange = { viewMode = it },
        unitMode = activeUnitMode,
        selectedSegmentPos = selectedSegmentPos,
        onSelectSegment = { selectedSegmentPos = it },
        gender = effectiveGender,
        onGenderChange = { g ->
            genderOverride = g
            sl.settings.body3dGenderOverride = g
        },
        weightByDate = segBundle?.weightByDate.orEmpty(),
        visceralByDate = segBundle?.visceralByDate.orEmpty(),
        fallbackWeightKg = segBundle?.latestWeightKg,
        fallbackVisceralFat = segBundle?.latestVisceralFat,
        periodLabel = activePeriodLabel,
            )

            // Přepínač jednotky: Kilogramy (kg) vs Procenta (%)
            BodyUnitChips(activeUnitMode, fmt.weightUnit()) { setUnitMode(it) }

            // Hlavička tabulky
            Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
            ) {
        Text(stringResource(R.string.ui_cast_tela), Modifier.weight(1.35f), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
        Text(
            if (activeUnitMode == BodyUnitMode.KG) tr("Hmotnost (${fmt.weightUnit()})", "Weight (${fmt.weightUnit()})") else tr("Zastoupení (%)", "Share (%)"),
            Modifier.weight(1.0f),
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF94A3B8)
        )
        Text(stringResource(R.string.ui_zmena_podil),
            Modifier.weight(1.1f),
            style = MaterialTheme.typography.labelSmall,
            color = Color(0xFF94A3B8)
        )
            }

            BODY_SEGMENT_DEFS.forEach { (pos, label, segColor) ->
        val kg = currentMap[pos] ?: 0.0
        val prevKg = prevMap?.get(pos)
        val diffKg = if (prevKg != null) kg - prevKg else null
        val segFfm = latest.ffmByPos[pos] ?: latest.muscleByPos[pos] ?: 0.0
        val segFat = latest.fatByPos[pos] ?: 0.0
        val segTotal = (segFfm + segFat).coerceAtLeast(0.01)
        val inSegmentPct = (kg / segTotal) * 100.0
        val prevInSegmentPct = prev?.let { segmentPercentValue(it, pos, showFatMode) }
        val diffPct = if (prevInSegmentPct != null) inSegmentPct - prevInSegmentPct else null
        val shareOfTotalPct = (kg / totalVal) * 100.0
        val isSelected = selectedSegmentPos == pos

        val rowHealthColor = if (showFatMode) {
            when {
                inSegmentPct <= 18.0 -> HealthGreen
                inSegmentPct <= 26.0 -> HealthAmber
                else -> HealthRed
            }
        } else {
            when {
                inSegmentPct >= 75.0 -> HealthGreen
                inSegmentPct >= 65.0 -> HealthAmber
                else -> HealthRed
            }
        }

        val diffVal = if (activeUnitMode == BodyUnitMode.KG) diffKg else diffPct
        val diffColor = if (diffVal == null || kotlin.math.abs(diffVal) < 0.01) {
            Color(0xFF94A3B8)
        } else if (showFatMode) {
            if (diffVal <= 0.0) HealthGreen else HealthRed
        } else {
            if (diffVal >= 0.0) HealthGreen else HealthRed
        }

        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(if (isSelected) segColor.copy(alpha = 0.16f) else Color(0xFF0F172A))
                .clickable {
                    selectedSegmentPos = if (isSelected) null else pos
                }
                .padding(horizontal = 10.dp, vertical = 8.dp)
        ) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(Modifier.weight(1.35f), verticalAlignment = Alignment.CenterVertically) {
                    Text("● ", color = segColor, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold)
                    Text(
                        label,
                        style = MaterialTheme.typography.bodySmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                Text(
                    if (activeUnitMode == BodyUnitMode.KG) fmt.weight(kg)
                    else "${fmt.number(inSegmentPct, 1)} %",
                    Modifier.weight(1.0f),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = rowHealthColor
                )
                Column(Modifier.weight(1.1f), horizontalAlignment = Alignment.End) {
                    if (activeUnitMode == BodyUnitMode.KG && diffKg != null) {
                        val s = if (diffKg >= 0) "+" else ""
                        Text(
                            "$s${fmt.number(fmt.convertWeight(diffKg), 2)} ${fmt.weightUnit()}",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = diffColor
                        )
                    } else if (activeUnitMode == BodyUnitMode.PERCENT && diffPct != null) {
                        val s = if (diffPct >= 0) "+" else ""
                        Text(
                            "$s${fmt.number(diffPct, 1)} %",
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = diffColor
                        )
                    }
                    Text(
                        tr("${fmt.number(shareOfTotalPct, 1)} % z celku", "${fmt.number(shareOfTotalPct, 1)} % of the total"),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
            Spacer(Modifier.height(4.dp))
            LinearProgressIndicator(
                progress = {
                    if (activeUnitMode == BodyUnitMode.KG) (shareOfTotalPct / 60.0).toFloat().coerceIn(0.06f, 1f)
                    else (inSegmentPct / 100.0).toFloat().coerceIn(0.06f, 1f)
                },
                modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(3.dp)),
                color = rowHealthColor,
                trackColor = Color(0xFF1E293B)
            )
        }
            }

            // Vyhodnocení symetrie Levá vs. Pravá strana
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        val armBalanced = kotlin.math.abs(armDiffPct) <= 5.0
        val legBalanced = kotlin.math.abs(legDiffPct) <= 5.0
        Card(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(10.dp),
            colors = CardDefaults.cardColors(containerColor = (if (armBalanced) HealthGreen else HealthAmber).copy(alpha = 0.12f))
        ) {
            Column(Modifier.padding(8.dp)) {
                Text(stringResource(R.string.ui_symetrie_rukou_p_vs_l), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                Text(
                    if (armBalanced) tr("Vyvážené (${fmt.number(kotlin.math.abs(armDiffPct), 1)} %)", "Balanced (${fmt.number(kotlin.math.abs(armDiffPct), 1)} %)")
                    else tr("Rozdíl ${fmt.number(kotlin.math.abs(armDiffPct), 1)} %", "Difference ${fmt.number(kotlin.math.abs(armDiffPct), 1)} %"),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = if (armBalanced) HealthGreen else HealthAmber
                )
            }
        }
        Card(
            modifier = Modifier.weight(1f),
            shape = RoundedCornerShape(10.dp),
            colors = CardDefaults.cardColors(containerColor = (if (legBalanced) HealthGreen else HealthAmber).copy(alpha = 0.12f))
        ) {
            Column(Modifier.padding(8.dp)) {
                Text(stringResource(R.string.ui_symetrie_nohou_p_vs_l), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                Text(
                    if (legBalanced) tr("Vyvážené (${fmt.number(kotlin.math.abs(legDiffPct), 1)} %)", "Balanced (${fmt.number(kotlin.math.abs(legDiffPct), 1)} %)")
                    else tr("Rozdíl ${fmt.number(kotlin.math.abs(legDiffPct), 1)} %", "Difference ${fmt.number(kotlin.math.abs(legDiffPct), 1)} %"),
                    style = MaterialTheme.typography.bodySmall,
                    fontWeight = FontWeight.Bold,
                    color = if (legBalanced) HealthGreen else HealthAmber
                )
            }
        }
            }

            // Rozklikávací přepínač grafu pro jednotlivé části těla
            Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
        FilterChip(
            selected = selectedSegmentPos == null,
            onClick = { selectedSegmentPos = null },
            label = { Text(stringResource(R.string.ui_vsechny_casti_v_grafu), maxLines = 1) }
        )
        BODY_SEGMENT_DEFS.forEach { (pos, label, _) ->
            FilterChip(
                selected = selectedSegmentPos == pos,
                onClick = { selectedSegmentPos = pos },
                label = { Text(label.substringBefore(" ("), maxLines = 1) }
            )
        }
            }

            // Graf vybrané části těla nebo všech částí
            val modeList = remember(list, showFatMode) {
        list.filter { snap ->
            val map = if (showFatMode) snap.fatByPos else snap.muscleByPos
            map.values.any { it > 0.05 } && map.values.sum() > (if (showFatMode) 3.0 else 30.0)
        }
            }.ifEmpty { list }
            val chartUnitStr = if (activeUnitMode == BodyUnitMode.KG) fmt.weightUnit() else "%"
            val selectedDef = BODY_SEGMENT_DEFS.firstOrNull { it.first == selectedSegmentPos }
            if (selectedDef != null) {
        val (pos, label, segColor) = selectedDef
        val rawPairs = modeList.mapNotNull { snap ->
            val v = if (activeUnitMode == BodyUnitMode.KG) {
                val map = if (showFatMode) snap.fatByPos else snap.muscleByPos
                map[pos]?.takeIf { it > 0.05 }?.let(fmt::convertWeight)
            } else {
                segmentPercentValue(snap, pos, showFatMode)
            }
            if (v != null) snap.dateLabel.takeLast(5) to v else null
        }
        val sortedVals = rawPairs.map { it.second }.sorted()
        val med = if (sortedVals.isNotEmpty()) sortedVals[sortedVals.size / 2] else 1.0
        val filteredPairs = rawPairs.filter { it.second in (med * 0.55)..(med * 1.45) }.ifEmpty { rawPairs }
        Text(
            tr(
                "Vývoj – $label (${if (showFatMode) "Tuk" else "Svaly"} v $chartUnitStr · ${filteredPairs.size} měření)",
                "Trend – $label (${if (showFatMode) "Fat" else "Muscle"} in $chartUnitStr · ${filteredPairs.size} measurements)",
            ),
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Bold,
            color = segColor
        )
        LineChart(
            values = filteredPairs.map { it.second },
            band = null,
            color = segColor,
            unit = chartUnitStr,
            xLabels = filteredPairs.map { it.first },
            showInfo = false,
            embedded = true
        )
            } else {
        val xLabels = modeList.map { it.dateLabel.takeLast(5) }
        val multiSeries = BODY_SEGMENT_DEFS.map { (pos, label, segColor) ->
            val rawPosVals = modeList.map { snap ->
                if (activeUnitMode == BodyUnitMode.KG) {
                    val map = if (showFatMode) snap.fatByPos else snap.muscleByPos
                    map[pos]?.takeIf { it > 0.05 }?.let(fmt::convertWeight)
                } else {
                    segmentPercentValue(snap, pos, showFatMode)
                }
            }
            val nonNullSorted = rawPosVals.filterNotNull().sorted()
            val med = if (nonNullSorted.isNotEmpty()) nonNullSorted[nonNullSorted.size / 2] else 1.0
            val vals = rawPosVals.map { v -> v?.takeIf { it in (med * 0.55)..(med * 1.45) } }
            SeriesItem(
                id = "seg-$pos",
                label = label.substringBefore(" ("),
                color = segColor,
                values = vals,
                unit = chartUnitStr
            )
        }
        MultiSeriesLineChart(
            series = multiSeries,
            xLabels = xLabels,
            title = if (showFatMode) tr("Porovnání tuku v částech těla ($chartUnitStr)", "Fat by body part compared ($chartUnitStr)")
            else tr("Porovnání svalů v částech těla ($chartUnitStr)", "Muscle by body part compared ($chartUnitStr)"),
            showInfo = false,
            embedded = true,
            defaultIndependentScale = false,
        )
            }
    }
}

/**
 * Vyhrazený prostor pro konkrétní metriku otevřenou z obrazovky Dnes.
 * Zobrazuje POUZE relevantní data, ukazatele a grafy pro danou oblast (např. Spánek jen pro spánek),
 * bez horního přepínače všech ostatních nesouvisejících metrik.
 */
@Composable
fun DedicatedMetricDetailScreen(
    sl: ServiceLocator,
    type: MetricType,
    onBack: () -> Unit,
    onOpenMorningHrv: () -> Unit = {},
) {
    // Výběry detailu přežijí otočení displeje (H1-V10).
    var daysCount by rememberSaveable { mutableStateOf(30) }
    var refreshTick by remember { mutableStateOf(0) }
    var showInfoDialog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val zoneIdStr by sl.settings.zoneIdFlow.collectAsStateWithLifecycle()
    // Stejný „dnes“ jako Dnes a Metriky; detail otevřený přes půlnoc se sám posune (H1-13).
    val detailToday by rememberToday(sl)
    val detailObsFrom = remember(daysCount, detailToday) {
        detailToday.minusDays(daysCount.toLong()).toString()
    }
    val obsRevision by remember(sl, detailObsFrom) { sl.db.observations().observeRevisionSince(detailObsFrom) }.collectAsStateWithLifecycle(initialValue = null)
    val cfg = getMetricUiConfig(type)

    val dataBundle by io(listOf(type, daysCount, units, refreshTick, obsRevision, zoneIdStr, detailToday)) {
        val zone = ZoneId.of(sl.settings.zoneId)
        val today = detailToday
        val fromDate = today.minusDays((daysCount - 1).toLong()).toString()
        val toDate = today.toString()
        val (seriesType, primaryRows) = if (type == MetricType.ECG) {
            val byType = ECG_METRIC_TYPES.associateWith { t -> sl.withings.trend(t, daysCount) }
            val bestType = ECG_METRIC_TYPES.firstOrNull { t -> byType[t]?.isNotEmpty() == true } ?: MetricType.ECG
            bestType to (byType[bestType] ?: emptyList())
        } else if (type in WithingsService.BODY_COMPOSITION_TYPES) {
            type to sl.withings.trend(type, daysCount)
        } else {
            type to sl.db.observations().forTypeInRange(type.name, fromDate, toDate).map { it.toDomain() }
        }
        val mainSeries = MetricSeries.build(seriesType, primaryRows, today, daysCount)
        val latestObs = if (type == MetricType.ECG) {
            pickLatestEcgObservation(
                ECG_METRIC_TYPES.flatMap { t -> runCatchingCancellable { sl.withings.trend(t, daysCount) }.getOrDefault(emptyList()) }
            ) ?: pickLatestEcgObservation(
                runCatchingCancellable { sl.withings.latestEffective(ECG_METRIC_TYPES) }.getOrDefault(emptyMap()).values.toList()
            )
        } else if (type in WithingsService.BODY_COMPOSITION_TYPES) {
            // Složení těla: i starší poslední hodnota musí projít vlastníkovým pohledem (ne surový řádek z DB).
            primaryRows.filter { it.type == type && !it.deleted }.maxByOrNull { it.startUtcMs }
                ?: runCatchingCancellable { sl.withings.latestEffective(type) }.getOrNull()
        } else {
            (primaryRows.filter { it.type == type && !it.deleted }.maxByOrNull { it.startUtcMs }
                ?: sl.db.observations().latest(type.name)?.toDomain())?.let(WatchWindows::lastSample)
        }

        // Doplňková data specifická pro danou doménu (načítaná cíleně jen pro daný typ)
        val sleepScoreRows = if (type == MetricType.SLEEP_DURATION) {
            sl.db.observations().forTypeInRange(MetricType.SLEEP_SCORE.name, fromDate, toDate).map { it.toDomain() }
        } else emptyList()
        val sleepScoreSeries = if (type == MetricType.SLEEP_DURATION) {
            MetricSeries.build(MetricType.SLEEP_SCORE, sleepScoreRows, today, daysCount)
        } else null
        val bodyFatSeries = if (type == MetricType.WEIGHT) {
            val bfRows = runCatchingCancellable { sl.withings.trend(MetricType.BODY_FAT, daysCount) }.getOrDefault(emptyList())
            MetricSeries.build(MetricType.BODY_FAT, bfRows, today, daysCount)
        } else null

        val sleepScoresByDate = if (type == MetricType.SLEEP_DURATION) {
            sleepScoreRows.filter { !it.deleted }
                .associate { (it.localDate ?: "") to it.value }
        } else emptyMap()
        val sleepDetailsByDate = if (type == MetricType.SLEEP_DURATION) {
            val detailTypes = listOf(
                MetricType.SLEEP_DEEP.name,
                MetricType.SLEEP_LIGHT.name,
                MetricType.SLEEP_REM.name,
                MetricType.SLEEP_AWAKE.name,
                MetricType.SLEEP_AWAKE_COUNT.name,
                MetricType.SLEEP_NAP.name,
            )
            val detailRows = sl.db.observations().ofTypesIncludingDeleted(detailTypes, fromDate, toDate)
                .filter { !it.deleted }
            detailRows.groupBy { it.localDate ?: "" }.mapValues { (_, rows) ->
                fun latestVal(t: MetricType) = rows.filter { it.type == t.name }.maxByOrNull { it.startUtcMs }?.value
                SleepDetails(
                    deepS = latestVal(MetricType.SLEEP_DEEP),
                    lightS = latestVal(MetricType.SLEEP_LIGHT),
                    remS = latestVal(MetricType.SLEEP_REM),
                    awakeS = latestVal(MetricType.SLEEP_AWAKE),
                    awakeCount = latestVal(MetricType.SLEEP_AWAKE_COUNT)?.toInt(),
                    napS = latestVal(MetricType.SLEEP_NAP),
                )
            }
        } else emptyMap()
        val suspectWeights = if (type == MetricType.WEIGHT) {
            runCatchingCancellable { sl.withings.suspectMeasurements(daysCount) }.getOrDefault(emptyList())
        } else emptyList()

        val isBodyComp = isConvertibleBodyCompMetric(type) || type == MetricType.WEIGHT
        // Stejné referenční hodnoty jako na obrazovce Metriky: efektivní řádky, žádné surové čtení z databáze.
        val bodyRef = if (isBodyComp) runCatchingCancellable { sl.withings.bodyReference(daysCount) }.getOrNull() else null
        val refWeightKg = (if (type == MetricType.WEIGHT) latestObs?.value else null) ?: bodyRef?.refWeightKg
        val weightsByDate = bodyRef?.weightsByDate.orEmpty()
        val latestMuscleKg = bodyRef?.latestMuscleKg
        val latestFatPct = bodyRef?.latestFatPct
        val latestBoneKg = bodyRef?.latestBoneKg

        DedicatedBundle(
            today = today,
            zone = zone,
            mainSeries = mainSeries,
            latestObs = latestObs,
            sleepScoreSeries = sleepScoreSeries,
            bodyFatSeries = bodyFatSeries,
            sleepScoresByDate = sleepScoresByDate,
            sleepDetailsByDate = sleepDetailsByDate,
            suspectWeights = suspectWeights,
            refWeightKg = refWeightKg,
            weightsByDate = weightsByDate,
            latestMuscleKg = latestMuscleKg,
            latestFatPct = latestFatPct,
            latestBoneKg = latestBoneKg
        )
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(14.dp)
    ) {
        // Dedikovaná hlavička s návratem na Dnes
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = onBack) {
                    Icon(
                        Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = tr("Zpět", "Back"),
                        tint = Color(0xFF38BDF8),
                        modifier = Modifier.size(18.dp)
                    )
                    Spacer(Modifier.width(4.dp))
                    Text(stringResource(R.string.ui_dnes), fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8))
                }
                Spacer(Modifier.width(4.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(36.dp)
                            .background(cfg.color.copy(alpha = 0.16f), RoundedCornerShape(10.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(cfg.icon, contentDescription = null, tint = cfg.color, modifier = Modifier.size(20.dp))
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            cfg.title,
                            style = MaterialTheme.typography.titleLarge,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(stringResource(R.string.ui_vyhrazeny_prostor_metriky),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }
            MetricInfoIconButton(onClick = { showInfoDialog = true })
        }

        if (showInfoDialog) {
            MetricInfoPopupDialog(type = type, cfg = cfg, onDismiss = { showInfoDialog = false })
        }

        if (type == MetricType.HRV || type == MetricType.HRV_MORNING) {
            Spacer(Modifier.height(8.dp))
            MorningHrvTodayEntry(sl, dateKey = detailToday.toString(), revision = obsRevision, onClick = onOpenMorningHrv)
        }

        Spacer(Modifier.height(8.dp))

        // Volba časového okna + přepínač bodů měření v grafech
        FlowRow(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(12.dp))
                .background(Color(0xFF131722))
                .padding(horizontal = 10.dp, vertical = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                listOf(7, 14, 30, 90).forEach { d ->
                    FilterChip(
                        selected = daysCount == d,
                        onClick = { daysCount = d },
                        label = { Text("${d}d") },
                        modifier = Modifier.padding(end = 4.dp)
                    )
                }
            }
            ChartPointsTogglePill(
                enabled = showChartPointsState,
                onToggle = {
                    val next = !showChartPointsState
                    showChartPointsState = next
                    scope.launch(Dispatchers.IO) { sl.settings.showChartPoints = next }
                }
            )
        }

        var bodyUnitMode by rememberSaveable { mutableStateOf(BodyUnitMode.KG) }
        if (isConvertibleBodyCompMetric(type)) {
            Spacer(Modifier.height(6.dp))
            BodyUnitChips(bodyUnitMode, fmt.weightUnit()) { bodyUnitMode = it }
        }

        Spacer(Modifier.height(10.dp))

        val b = dataBundle
        if (b == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131722))
            ) {
                Text(tr("Načítání dat: ${cfg.title}…", "Loading data: ${cfg.title}…"), modifier = Modifier.padding(16.dp))
            }
            return@Column
        }

        val series = b.mainSeries
        val latestObs = b.latestObs

        if (latestObs == null || (!series.hasData && !WatchWindows.isWindow(latestObs))) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131722))
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Box(
                            modifier = Modifier
                                .size(32.dp)
                                .background(cfg.color.copy(alpha = 0.16f), RoundedCornerShape(8.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(cfg.icon, contentDescription = null, tint = cfg.color, modifier = Modifier.size(18.dp))
                        }
                        Spacer(Modifier.width(8.dp))
                        Text(cfg.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                    }
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.ui_pro_tuto_oblast_zatim_nejsou_zaznamenana),
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
            return@Column
        }

        MetricPeriodComparisonCard(sl, type, daysCount, detailToday, obsRevision)

        // Specifický obsah podle typu metriky
        when (type) {
            MetricType.ECG, MetricType.ECG_HR, MetricType.ECG_QTC, MetricType.ECG_QRS, MetricType.ECG_AFIB -> {
                val ecgDetails = parseEcgOrigin(latestObs.origin, latestObs.value)
                val rhythmTitle = when (ecgDetails.afibClassification) {
                    0 -> tr("AFib nezjištěna", "No AFib detected")
                    1 -> tr("Fibrilace síní (AFib detekována)", "Atrial fibrillation (AFib detected)")
                    2 -> tr("Neprůkazný záznam", "Inconclusive recording")
                    else -> tr("Záznam ECG pořízen", "ECG recording taken")
                }
                val rhythmColor = when (ecgDetails.afibClassification) {
                    0 -> Color(0xFF10B981)
                    1 -> Color(0xFFEF4444)
                    2 -> Color(0xFFF59E0B)
                    else -> Color(0xFF38BDF8)
                }
                val rhythmDesc = when (ecgDetails.afibClassification) {
                    0 -> tr(
                        "Přístroj v tomto záznamu nedetekoval fibrilaci síní (AFib). Výsledek není lékařská diagnóza.",
                        "The device did not detect atrial fibrillation (AFib) in this recording. The result is not a medical diagnosis.",
                    )
                    1 -> tr(
                        "Přístroj detekoval známky fibrilace síní (AFib). Výsledek není lékařská diagnóza – pokud pociťujete obtíže, kontaktujte lékaře.",
                        "The device detected signs of atrial fibrillation (AFib). The result is not a medical diagnosis – if you feel unwell, contact a doctor.",
                    )
                    2 -> tr(
                        "Signál obsahoval rušení pohybem nebo byl kontakt s elektrodami nestabilní. Není lékařská diagnóza.",
                        "The signal contained movement noise or the contact with the electrodes was unstable. Not a medical diagnosis.",
                    )
                    else -> tr("Měření elektrické aktivity srdce. Není lékařská diagnóza.", "Measurement of the heart's electrical activity. Not a medical diagnosis.")
                }
                val rhythmIcon = when (ecgDetails.afibClassification) {
                    0 -> Icons.Outlined.CheckCircle
                    1 -> Icons.Outlined.Warning
                    2 -> Icons.Outlined.HelpOutline
                    else -> Icons.Outlined.MonitorHeart
                }

                // Hero Karta EKG
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cfg.color.copy(alpha = 0.12f)),
                    border = BorderStroke(1.dp, cfg.color.copy(alpha = 0.35f))
                ) {
                    Column(Modifier.padding(16.dp)) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Column {
                                Text(stringResource(R.string.ui_vysledek_elektrokardiogramu_ecg), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFF43F5E))
                                Text(tr(
                                    "Měřeno ${fmt.time(latestObs.startUtcMs, latestObs.zoneId)}",
                                    "Measured ${fmt.time(latestObs.startUtcMs, latestObs.zoneId)}",
                                ), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                            }
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier
                                    .background(rhythmColor.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 5.dp)
                            ) {
                                Icon(rhythmIcon, contentDescription = null, tint = rhythmColor, modifier = Modifier.size(14.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    rhythmTitle,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = rhythmColor
                                )
                            }
                        }

                        Spacer(Modifier.height(14.dp))

                        // Parametry EKG: Tep + QTc
                        val qtcDisplay = if (latestObs.type == MetricType.ECG_QTC || (latestObs.type == MetricType.ECG && latestObs.value >= 200.0)) {
                            "${fmt.number(latestObs.value, 0)} ms"
                        } else {
                            "—"
                        }
                        val hrDisplay = ecgDetails.heartRate?.takeIf { it > 0 }
                            ?: if (latestObs.type == MetricType.ECG_HR) latestObs.value.toInt().takeIf { it > 0 } else null
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Column {
                                Text(
                                    text = qtcDisplay,
                                    style = MaterialTheme.typography.displaySmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                                Text(stringResource(R.string.ui_korigovany_interval_qtc_norma_350450_ms), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            }
                            hrDisplay?.let { hrVal ->
                                Column(horizontalAlignment = Alignment.End) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Outlined.Favorite, contentDescription = null, tint = Color(0xFFF43F5E), modifier = Modifier.size(18.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("$hrVal", style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                    }
                                    Text(stringResource(R.string.ui_tep_pri_mereni_bpm), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))
                        Text(
                            rhythmDesc,
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFFCBD5E1)
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Vizuální EKG páska / EKG strip náhled
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0F141C)),
                    border = BorderStroke(1.dp, Color(0xFF1E293B))
                ) {
                    Column(Modifier.padding(14.dp)) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Timeline, contentDescription = null, tint = Color(0xFFF43F5E), modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_orientacni_ekg_krivka), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFFE2E8F0))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.ui_ilustrativni_nahled), style = MaterialTheme.typography.labelSmall, color = MutedText)
                                ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.ECG_STRIP) })
                            }
                        }
                        Spacer(Modifier.height(8.dp))
                        EcgLeadStripCanvas(
                            modifier = Modifier.fillMaxWidth().height(110.dp),
                            color = Color(0xFFF43F5E)
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.ui_snimano_senzory_z_leve_a_prave),
                            style = MaterialTheme.typography.bodySmall,
                            color = MutedText
                        )
                    }
                }

                Spacer(Modifier.height(10.dp))
                LazyMetricHistoryListCard(
                    sl = sl,
                    type = type,
                    usual = series.usual,
                    refWeightKg = b.refWeightKg,
                    bodyUnitMode = bodyUnitMode,
                    refreshTick = refreshTick
                )
            }

            MetricType.SLEEP_DURATION -> {
                val latestHours = latestObs.value / 3600.0
                val latestScore = b.sleepScoresByDate[latestObs.localDate ?: ""]
                    ?: b.sleepScoreSeries?.values?.lastOrNull { it != null }
                // Čas usnutí a probuzení v pásmu, kde se spalo, ne v dnešním (H1-V09).
                val sleepStartStr = fmt.hourMinute(latestObs.startUtcMs, latestObs.zoneId)
                val sleepEndStr = latestObs.endUtcMs?.let { fmt.hourMinute(it, latestObs.zoneId) } ?: "—"

                val (scoreQualifier, qualifierColor) = when {
                    latestScore == null -> tr("Měřeno", "Measured") to Color(0xFF94A3B8)
                    latestScore >= 85 -> tr("Vynikající spánek", "Excellent sleep") to Color(0xFF10B981)
                    latestScore >= 75 -> tr("Dobrý spánek", "Good sleep") to Color(0xFF10B981)
                    latestScore >= 60 -> tr("Slušný spánek", "Decent sleep") to Color(0xFFF59E0B)
                    else -> tr("Krátký / Neklidný", "Short / Restless") to Color(0xFFEF4444)
                }

                // Hero Karta Spánku
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cfg.color.copy(alpha = 0.14f)),
                    border = BorderStroke(1.dp, cfg.color.copy(alpha = 0.4f))
                ) {
                    Column(Modifier.padding(16.dp)) {
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                            Column {
                                Text(stringResource(R.string.ui_posledni_zaznamenany_spanek), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFBAE6FD))
                                Text(tr(
                                    "Noc ${latestObs.localDate?.let(fmt::date) ?: fmt.time(latestObs.startUtcMs, latestObs.zoneId)}",
                                    "Night ${latestObs.localDate?.let(fmt::date) ?: fmt.time(latestObs.startUtcMs, latestObs.zoneId)}",
                                ), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                            }
                            Text(
                                scoreQualifier,
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = qualifierColor,
                                modifier = Modifier
                                    .background(qualifierColor.copy(alpha = 0.18f), RoundedCornerShape(10.dp))
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.Bottom) {
                            Column {
                                Text(fmt.sleep(latestObs.value), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                Spacer(Modifier.height(4.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.Outlined.Bedtime, contentDescription = null, tint = Color(0xFFBAE6FD), modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(tr("Usnutí $sleepStartStr", "Asleep $sleepStartStr"), style = MaterialTheme.typography.bodySmall, color = Color(0xFFBAE6FD))
                                    Spacer(Modifier.width(8.dp))
                                    Text("→", style = MaterialTheme.typography.bodySmall, color = MutedText)
                                    Spacer(Modifier.width(8.dp))
                                    Icon(Icons.Outlined.WbSunny, contentDescription = null, tint = Color(0xFFFBBF24), modifier = Modifier.size(13.dp))
                                    Spacer(Modifier.width(3.dp))
                                    Text(tr("Probuzení $sleepEndStr", "Awake $sleepEndStr"), style = MaterialTheme.typography.bodySmall, color = Color(0xFFBAE6FD))
                                }
                            }
                            if (latestScore != null) {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("${latestScore.toInt()}", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.ExtraBold, color = cfg.color)
                                    Text(stringResource(R.string.ui_skore_spanku_100), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                        Spacer(Modifier.height(10.dp))
                        val goalPct = (latestHours / 8.0).toFloat().coerceIn(0f, 1f)
                        LinearProgressIndicator(
                            progress = { goalPct },
                            modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                            color = cfg.color,
                            trackColor = Color(0xFF1E293B)
                        )
                        Spacer(Modifier.height(4.dp))
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text(tr(
                                "Plnění doporučeného cíle (8 h): ${(goalPct * 100).toInt()} %",
                                "Recommended goal (8 h) reached: ${(goalPct * 100).toInt()} %",
                            ), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            series.usual?.let { u ->
                                val diffMin = ((latestObs.value - u.median) / 60.0).toLong()
                                val sign = if (diffMin >= 0) "+" else ""
                                Text(tr("$sign$diffMin min vs osobní medián", "$sign$diffMin min vs personal median"), style = MaterialTheme.typography.labelSmall, color = cfg.color)
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Fáze spánku a počet probuzení (Garmin)
                val latestSleepDetails = b.sleepDetailsByDate[latestObs.localDate ?: ""]
                if (latestSleepDetails != null) {
                    val deepS = latestSleepDetails.deepS ?: 0.0
                    val lightS = latestSleepDetails.lightS ?: 0.0
                    val remS = latestSleepDetails.remS ?: 0.0
                    val awakeS = latestSleepDetails.awakeS ?: 0.0
                    val totalStageS = (deepS + lightS + remS + awakeS).takeIf { it > 0.0 }
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(16.dp),
                        border = BorderStroke(1.dp, Color(0xFF232A3B)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF131722))
                    ) {
                        Column(Modifier.padding(14.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(stringResource(R.string.ui_faze_spanku_a_probuzeni_garmin),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Color(0xFF94A3B8),
                                    modifier = Modifier.weight(1f)
                                )
                                ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.SLEEP_STAGES_BAR) })
                            }
                            if (totalStageS != null) {
                                Spacer(Modifier.height(10.dp))
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(10.dp)
                                        .clip(RoundedCornerShape(5.dp))
                                ) {
                                    if (deepS > 0.0) Box(Modifier.weight((deepS / totalStageS).toFloat()).height(10.dp).background(Color(0xFF6366F1)))
                                    if (remS > 0.0) Box(Modifier.weight((remS / totalStageS).toFloat()).height(10.dp).background(Color(0xFFA855F7)))
                                    if (lightS > 0.0) Box(Modifier.weight((lightS / totalStageS).toFloat()).height(10.dp).background(Color(0xFF38BDF8)))
                                    if (awakeS > 0.0) Box(Modifier.weight((awakeS / totalStageS).toFloat()).height(10.dp).background(Color(0xFFF59E0B)))
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth()) {
                                StatBox(tr("Probuzení v noci", "Awakenings at night"), latestSleepDetails.awakeCount?.let { "${it}×" } ?: "—", Modifier.weight(1f))
                                StatBox(tr("Hluboký spánek", "Deep sleep"), latestSleepDetails.deepS?.let { fmt.sleep(it) } ?: "—", Modifier.weight(1f))
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth()) {
                                StatBox(tr("REM spánek", "REM sleep"), latestSleepDetails.remS?.let { fmt.sleep(it) } ?: "—", Modifier.weight(1f))
                                StatBox(tr("Lehký spánek", "Light sleep"), latestSleepDetails.lightS?.let { fmt.sleep(it) } ?: "—", Modifier.weight(1f))
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(Modifier.fillMaxWidth()) {
                                StatBox(tr("Doba bdění v noci", "Time awake at night"), latestSleepDetails.awakeS?.let { fmt.sleep(it) } ?: "—", Modifier.weight(1f))
                                StatBox(
                                    tr("Zdřímnutí (den)", "Nap (daytime)"),
                                    latestSleepDetails.napS?.takeIf { it > 0.0 }?.let { fmt.sleep(it) } ?: "0 min",
                                    Modifier.weight(1f)
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                }

                // Statistiky spánku (2x2)
                val finiteSleep = series.values.filterNotNull()
                val avgSleepS = if (finiteSleep.isNotEmpty()) finiteSleep.average() else 0.0
                val minSleepS = finiteSleep.minOrNull() ?: 0.0
                val maxSleepS = finiteSleep.maxOrNull() ?: 0.0
                val avgScore = b.sleepScoreSeries?.values?.filterNotNull()?.takeIf { it.isNotEmpty() }?.average()

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFF232A3B)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF131722))
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(tr("SOUHRN SPÁNKU ZA ${daysCount} DNÍ", "SLEEP SUMMARY FOR $daysCount DAYS"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8))
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            StatBox(tr("Průměrná doba spánku", "Average sleep duration"), fmt.sleep(avgSleepS), Modifier.weight(1f))
                            StatBox(tr("Medián období", "Period median"), series.usual?.let { fmt.sleep(it.median) } ?: fmt.sleep(avgSleepS), Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            StatBox(tr("Nejkratší – Nejdelší noc", "Shortest – Longest night"), app.pulse4.ui.TextFit.range(fmt.sleep(minSleepS), fmt.sleep(maxSleepS)), Modifier.weight(1f))
                            StatBox(tr("Průměrné skóre spánku", "Average sleep score"), avgScore?.let { "${it.toInt()} / 100" } ?: "—", Modifier.weight(1f))
                        }
                    }
                }

                // Graf 1: Doba spánku v hodinách
                SectionTitle(tr("Vývoj délky spánku (hodiny · ${daysCount}d)", "Sleep length trend (hours · ${daysCount}d)"), icon = Icons.Outlined.Bedtime)
                LineChart(
                    values = series.values.map { it?.div(3600.0) },
                    band = series.usual?.let { (it.low / 3600.0)..(it.high / 3600.0) },
                    color = cfg.color,
                    unit = "h",
                    xLabels = series.dates.map { it.toString().takeLast(5) }
                )

                // Graf 2: Skóre spánku (pokud existuje)
                val scSeries = b.sleepScoreSeries
                if (scSeries != null && scSeries.hasData) {
                    SectionTitle(tr("Vývoj skóre kvality spánku (0–100 · ${daysCount}d)", "Sleep quality score trend (0–100 · ${daysCount}d)"), icon = Icons.Outlined.Star)
                    LineChart(
                        values = scSeries.values,
                        band = scSeries.usual?.let { it.low..it.high },
                        color = Color(0xFFA855F7),
                        unit = "b.",
                        xLabels = scSeries.dates.map { it.toString().takeLast(5) }
                    )
                }

                // Rolovací deník spánku s postupným načítáním (LazyColumn)
                Spacer(Modifier.height(8.dp))
                LazyMetricHistoryListCard(
                    sl = sl,
                    type = type,
                    usual = series.usual,
                    sleepScoresByDate = b.sleepScoresByDate,
                    sleepDetailsByDate = b.sleepDetailsByDate,
                    refreshTick = refreshTick
                )
            }

            MetricType.WEIGHT -> {
                var manualWeightInput by rememberSaveable { mutableStateOf("") }
                var weightSavedMsg by remember { mutableStateOf<String?>(null) }
                var weightInputError by rememberSaveable { mutableStateOf<String?>(null) }
                val latestBf = b.bodyFatSeries?.values?.lastOrNull { it != null }
                val finiteW = series.values.filterNotNull()
                val firstW = finiteW.firstOrNull()
                val lastW = finiteW.lastOrNull() ?: latestObs.value
                val deltaPeriod = if (firstW != null && finiteW.size >= 2) fmt.convertWeight(lastW - firstW) else null

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = cfg.color.copy(alpha = 0.14f)),
                    border = BorderStroke(1.dp, cfg.color.copy(alpha = 0.4f))
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.ui_telesna_hmotnost_slozeni_tela), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF99F6E4))
                        Spacer(Modifier.height(10.dp))
                        FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.Bottom) {
                            Column {
                                Text(fmt.weight(latestObs.value), style = MaterialTheme.typography.displaySmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                Text(tr(
                                    "Měřeno ${fmt.time(latestObs.startUtcMs, latestObs.zoneId)} · zdroj: ${sourceName(latestObs.provider)}",
                                    "Measured ${fmt.time(latestObs.startUtcMs, latestObs.zoneId)} · source: ${sourceName(latestObs.provider)}",
                                ), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                            }
                            if (latestBf != null) {
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("${fmt.number(latestBf, 1)} %", style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.Bold, color = Color(0xFF06B6D4))
                                    Text(stringResource(R.string.ui_telesny_tuk), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                        if (deltaPeriod != null) {
                            Spacer(Modifier.height(8.dp))
                            val sign = if (deltaPeriod >= 0) "+" else ""
                            Text(
                                tr(
                                    "Změna za ${daysCount}d: $sign${fmt.number(deltaPeriod, 1)} ${fmt.weightUnit()}",
                                    "Change over ${daysCount}d: $sign${fmt.number(deltaPeriod, 1)} ${fmt.weightUnit()}",
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.SemiBold,
                                color = cfg.color
                            )
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Rychlý zápis váhy přímo v prostoru Váhy
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFF232A3B)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF131722))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Scale, contentDescription = null, tint = Color(0xFF94A3B8), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_rychly_zapis_dnesni_vahy), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF94A3B8))
                        }
                        Spacer(Modifier.height(6.dp))
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            // Zápis v jednotkách, které aplikace ukazuje (kg / lb); ukládá se vždy kg (H1-11).
                            val weightExample = app.pulse4.ui.ManualWeightEntry.example(fmt)
                            val notNumberText = stringResource(R.string.ui2_manual_weight_not_number, weightExample)
                            val outOfRangeTemplate = stringResource(R.string.ui2_manual_weight_out_of_range)
                            val inputError = weightInputError
                            OutlinedTextField(
                                value = manualWeightInput,
                                onValueChange = { manualWeightInput = it; weightInputError = null },
                                label = { Text(stringResource(R.string.ui2_manual_weight_label, fmt.weightUnit(), weightExample)) },
                                isError = inputError != null,
                                supportingText = if (inputError != null) { { Text(inputError) } } else null,
                                keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                    keyboardType = androidx.compose.ui.text.input.KeyboardType.Decimal
                                ),
                                singleLine = true,
                                modifier = Modifier.weight(1.5f)
                            )
                            Button(
                                onClick = {
                                    when (val parsed = app.pulse4.ui.ManualWeightEntry.parse(manualWeightInput, fmt)) {
                                        app.pulse4.ui.ManualWeightEntry.Parsed.Empty -> Unit
                                        app.pulse4.ui.ManualWeightEntry.Parsed.NotANumber -> weightInputError = notNumberText
                                        is app.pulse4.ui.ManualWeightEntry.Parsed.OutOfRange ->
                                            weightInputError = String.format(java.util.Locale.ROOT, outOfRangeTemplate, parsed.min, parsed.max)
                                        is app.pulse4.ui.ManualWeightEntry.Parsed.Ok -> scope.launch {
                                            val kg = parsed.kg
                                            withContext(Dispatchers.IO) {
                                                val now = System.currentTimeMillis()
                                                val zoneId = sl.settings.zoneId
                                                // Den z okamžiku uložení, ne z „dneška“ načteného bundlu (přes půlnoc by padl na včerejšek).
                                                val day = app.pulse4.ui.ManualWeightEntry.localDate(
                                                    now,
                                                    runCatchingCancellable { ZoneId.of(zoneId) }.getOrDefault(ZoneId.systemDefault()),
                                                )
                                                val obs = app.pulse4.domain.MetricObservation(
                                                    id = "manual-weight-$now",
                                                    provider = Provider.MANUAL,
                                                    accountId = "local",
                                                    externalId = "mw-$now",
                                                    type = MetricType.WEIGHT,
                                                    startUtcMs = now,
                                                    endUtcMs = now,
                                                    value = kg,
                                                    zoneId = zoneId,
                                                    localDate = day.toString()
                                                )
                                                sl.db.observations().upsert(listOf(obs.toRow()))
                                            }
                                            manualWeightInput = ""
                                            weightInputError = null
                                            weightSavedMsg = tr("Váha ${fmt.weight(kg)} uložena.", "Weight ${fmt.weight(kg)} saved.")
                                            refreshTick++
                                        }
                                    }
                                },
                                modifier = Modifier.weight(1f)
                            ) { Text(stringResource(R.string.ui_ulozit)) }
                        }
                        weightSavedMsg?.let {
                            Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF10B981), modifier = Modifier.padding(top = 4.dp))
                        }
                    }
                }

                SectionTitle(tr(
                    "Vývoj tělesné hmotnosti (${fmt.weightUnit()} · ${daysCount}d)",
                    "Body weight trend (${fmt.weightUnit()} · ${daysCount}d)",
                ), icon = Icons.Outlined.Scale)
                LineChart(
                    values = series.values.map { it?.let(fmt::convertWeight) },
                    band = series.usual?.let { fmt.convertWeight(it.low)..fmt.convertWeight(it.high) },
                    color = cfg.color,
                    unit = fmt.weightUnit(),
                    xLabels = series.dates.map { it.toString().takeLast(5) }
                )

                val bfSeries = b.bodyFatSeries
                if (bfSeries != null && bfSeries.hasData) {
                    SectionTitle(tr("Vývoj tělesného tuku (% · ${daysCount}d)", "Body fat trend (% · ${daysCount}d)"), icon = Icons.Outlined.WaterDrop)
                    LineChart(
                        values = bfSeries.values,
                        band = bfSeries.usual?.let { it.low..it.high },
                        color = Color(0xFF06B6D4),
                        unit = "%",
                        xLabels = bfSeries.dates.map { it.toString().takeLast(5) }
                    )
                }

                if (b.suspectWeights.isNotEmpty()) {
                    SectionTitle(tr(
                        "Nejednoznačná vážení (Dítě / Jiný člen rodiny)",
                        "Unclear weigh-ins (Child / Another family member)",
                    ), icon = Icons.Outlined.FamilyRestroom)
                    Card(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.5f)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1E1B18))
                    ) {
                        Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(stringResource(R.string.ui_tato_vazeni_vaha_withings_oznacila_jako),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFFDE68A)
                            )
                            ButtonNote(stringResource(R.string.note_weighing_verdict))
                            b.suspectWeights.forEach { sObs ->
                                Row(
                                    Modifier.fillMaxWidth().padding(vertical = 2.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            "${fmt.weight(sObs.value)} · ${sObs.localDate?.let(fmt::date) ?: fmt.time(sObs.startUtcMs, sObs.zoneId)}",
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFFF59E0B)
                                        )
                                        Text(
                                            tr("Zdroj: ${sourceName(sObs.provider)}", "Source: ${sourceName(sObs.provider)}"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF94A3B8)
                                        )
                                    }
                                    Row {
                                        TextButton(onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                sl.withings.confirm(sObs.id)
                                                refreshTick++
                                            }
                                        }) {
                                            Text(stringResource(R.string.ui_moje), color = Color(0xFF10B981), maxLines = 1, softWrap = false)
                                        }
                                        TextButton(onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                val ok = sl.withings.forwardSingleWeightToChild(sObs, System.currentTimeMillis(), excludeFromParent = true)
                                                weightSavedMsg = if (ok) tr(
                                                    "Váha ${fmt.weight(sObs.value)} odeslána do telefonu dítěte.",
                                                    "Weight ${fmt.weight(sObs.value)} was sent to the child's phone.",
                                                ) else tr(
                                                    "Nejprve vyberte kontakt dítěte v Nastavení → Váha.",
                                                    "First choose the child's contact in Settings → Weight.",
                                                )
                                                refreshTick++
                                            }
                                        }) {
                                            Text(stringResource(R.string.ui_poslat_diteti), color = Color(0xFF38BDF8), maxLines = 1, softWrap = false)
                                        }
                                        TextButton(onClick = {
                                            scope.launch(Dispatchers.IO) {
                                                sl.withings.markWrong(sObs.id, System.currentTimeMillis())
                                                refreshTick++
                                            }
                                        }) {
                                            Text(stringResource(R.string.ui_cizi), color = MaterialTheme.colorScheme.error, maxLines = 1, softWrap = false)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))
                LazyMetricHistoryListCard(
                    sl = sl,
                    type = type,
                    usual = series.usual,
                    refWeightKg = b.refWeightKg,
                    bodyUnitMode = bodyUnitMode,
                    refreshTick = refreshTick,
                    onStatusMessage = { weightSavedMsg = it },
                    onRefreshRequested = { refreshTick++ }
                )
            }

            else -> {
                // Dedikovaný prostor pro HRV, Body Battery, Klidový tep, Stres nebo Kroky
                val latestVal = latestObs.value
                val usual = series.usual
                val sameDayOrRefWeightKg = latestObs.localDate?.let { b.weightsByDate[it] } ?: b.refWeightKg
                val formattedVal = if (type == MetricType.BODY_FAT) {
                    val rw = sameDayOrRefWeightKg
                    if (bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        val fatKg = rw * (latestVal / 100.0)
                        "${fmt.weight(fatKg)} (${fmt.number(latestVal, 1)} %)"
                    } else {
                        "${fmt.number(latestVal, 1)} %"
                    }
                } else if (type in setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS) && bodyUnitMode == BodyUnitMode.PERCENT && sameDayOrRefWeightKg != null) {
                    val pct = (latestVal / sameDayOrRefWeightKg) * 100.0
                    "${fmt.number(pct, 1)} % (${fmt.weight(latestVal)})"
                } else {
                    formatMetricValue(type, latestVal)
                }

                val (statusText, statusColor) = metricStatusChip(rememberMetricStatus(sl, type, latestObs, refreshTick))

                val dedArt = getMetricArtworkRes(type)
                val dedMotif = getMetricMotifKind(type)

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(24.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B14)),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.linearGradient(
                            listOf(cfg.color.copy(alpha = 0.65f), Color.White.copy(alpha = 0.18f), cfg.color.copy(alpha = 0.30f))
                        )
                    )
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = dedArt,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.82f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    listOf(Color(0xCC040811), Color(0x88040811), Color(0xE6040811))
                                )
                            )
                            drawMetricMotifIllustration(
                                motifKind = dedMotif,
                                primaryColor = cfg.color,
                                secondaryColor = Color.White,
                                alphaMultiplier = 0.85f
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, itemVerticalAlignment = Alignment.CenterVertically) {
                                Column {
                                    Text(cfg.title.uppercase(), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFCBD5E1))
                                    // Denní souhrn (kroky, stres, BB, klidový tep) nemá čas měření, jen den (H1-V09).
                                    Text(app.pulse4.ui.MeasuredAt.label(latestObs, fmt), style = MaterialTheme.typography.labelSmall, color = Color(0xFFE2E8F0))
                                }
                                Text(
                                    statusText,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = statusColor,
                                    modifier = Modifier
                                        .background(Color(0xCC050912), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(
                                formattedVal,
                                style = MaterialTheme.typography.displaySmall.copy(
                                    fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                ),
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )

                            // Specifické vizuální ukazatele podle metriky
                            if (type == MetricType.STEPS) {
                                Spacer(Modifier.height(10.dp))
                                val pct = (latestVal / 10000.0).toFloat().coerceIn(0f, 1f)
                                LinearProgressIndicator(
                                    progress = { pct },
                                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                    color = cfg.color,
                                    trackColor = Color(0xFF1E293B)
                                )
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    tr("Denní cíl 10 000 kroků: ${(pct * 100).toInt()} %", "Daily goal of 10,000 steps: ${(pct * 100).toInt()} %"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFE2E8F0)
                                )
                            } else if (type == MetricType.BODY_BATTERY) {
                                Spacer(Modifier.height(10.dp))
                                val pct = (latestVal / 100.0).toFloat().coerceIn(0f, 1f)
                                LinearProgressIndicator(
                                    progress = { pct },
                                    modifier = Modifier.fillMaxWidth().height(8.dp).clip(RoundedCornerShape(4.dp)),
                                    color = cfg.color,
                                    trackColor = Color(0xFF1E293B)
                                )
                                Spacer(Modifier.height(4.dp))
                                BodyBatteryDayNote(latestObs, fmt)
                            } else if (type == MetricType.STRESS) {
                                Spacer(Modifier.height(8.dp))
                                val stressZone = when {
                                    latestVal <= 25 -> tr("Pásmo Garminu 0–25: klidový stav", "Garmin range 0–25: rest")
                                    latestVal <= 50 -> tr("Pásmo Garminu 26–50: nízký stres", "Garmin range 26–50: low stress")
                                    latestVal <= 75 -> tr("Pásmo Garminu 51–75: střední stres", "Garmin range 51–75: medium stress")
                                    else -> tr("Pásmo Garminu 76–100: vysoký stres", "Garmin range 76–100: high stress")
                                }
                                Text(stressZone, style = MaterialTheme.typography.labelSmall, color = Color(0xFFE2E8F0))
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Statistiky 2x2: formát a přesnost jako hodnota metriky, prázdné období „—“ (H1-10).
                val finite = series.values.filterNotNull()
                val periodStats = app.pulse4.ui.PeriodStats.of(series.values) { formatMetricValue(type, it) }
                Card(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, cfg.color.copy(alpha = 0.35f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101D))
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text(tr("STATISTIKA OBDOBÍ (${daysCount} DNÍ)", "PERIOD STATISTICS ($daysCount DAYS)"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = cfg.color)
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            StatBox(tr("Průměr období", "Period average"), periodStats.average, Modifier.weight(1f))
                            StatBox(tr("Medián období", "Period median"), usual?.let { formatMetricValue(type, it.median) } ?: "—", Modifier.weight(1f))
                        }
                        Spacer(Modifier.height(10.dp))
                        Row(Modifier.fillMaxWidth()) {
                            StatBox(tr("Rozpětí Min – Max", "Range Min – Max"), periodStats.range, Modifier.weight(1f))
                            StatBox(
                                if (type == MetricType.STEPS) tr("Celkem za období", "Total for the period") else tr("Obvyklé pásmo P25–P75", "Usual range P25–P75"),
                                if (type == MetricType.STEPS) formatMetricValue(type, finite.sum())
                                else usual?.let { app.pulse4.ui.TextFit.range(formatMetricValue(type, it.low), formatMetricValue(type, it.high)) } ?: "—",
                                Modifier.weight(1f)
                            )
                        }
                    }
                }

                SectionTitle(tr(
                    "Vývoj v čase (${metricsPeriodLabel(daysCount)})",
                    "Trend over time (${metricsPeriodLabel(daysCount)})",
                ), icon = Icons.AutoMirrored.Outlined.ShowChart)
                val isWeightType = type in listOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BONE_MASS, MetricType.FAT_FREE_MASS)
                val chartValues = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG) {
                        series.dates.zip(series.values).map { (d, v) ->
                            val w = b.weightsByDate[d.toString()] ?: b.refWeightKg
                            if (v != null && w != null) fmt.convertWeight(w * (v / 100.0)) else null
                        }
                    } else {
                        series.values
                    }
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT) {
                        series.dates.zip(series.values).map { (d, v) ->
                            val w = b.weightsByDate[d.toString()] ?: b.refWeightKg
                            if (v != null && w != null) (v / w) * 100.0 else null
                        }
                    } else {
                        series.values.map { it?.let(fmt::convertWeight) }
                    }
                } else series.values.map { it?.times(fmt.lengthScale(type)) }

                val chartBand = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG) {
                        val rw = b.refWeightKg
                        if (rw != null) usual?.let { (fmt.convertWeight(rw * (it.low / 100.0)))..(fmt.convertWeight(rw * (it.high / 100.0))) } else null
                    } else {
                        usual?.let { it.low..it.high }
                    }
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT) {
                        val rw = b.refWeightKg
                        if (rw != null) usual?.let { ((it.low / rw) * 100.0)..((it.high / rw) * 100.0) } else null
                    } else {
                        usual?.let { fmt.convertWeight(it.low)..fmt.convertWeight(it.high) }
                    }
                } else usual?.let { it.low * fmt.lengthScale(type)..it.high * fmt.lengthScale(type) }

                val chartUnit = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG) fmt.weightUnit() else "%"
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT) "%" else fmt.weightUnit()
                } else cfg.unit

                LineChart(
                    values = chartValues,
                    band = chartBand,
                    color = cfg.color,
                    unit = chartUnit,
                    xLabels = series.dates.map { it.toString().takeLast(5) },
                    artworkRes = dedArt,
                    motifKind = dedMotif
                )

                Spacer(Modifier.height(8.dp))
                LazyMetricHistoryListCard(
                    sl = sl,
                    type = type,
                    usual = usual,
                    refWeightKg = b.refWeightKg,
                    weightsByDate = b.weightsByDate,
                    bodyUnitMode = bodyUnitMode,
                    refreshTick = refreshTick
                )
            }
        }

        if (isConvertibleBodyCompMetric(type) || type == MetricType.WEIGHT) {
            Spacer(Modifier.height(10.dp))
            BodyCompositionStackedBar(
                weightKg = b.refWeightKg,
                muscleKg = b.latestMuscleKg,
                fatPct = b.latestFatPct,
                boneKg = b.latestBoneKg,
                unitMode = bodyUnitMode,
                onUnitModeChange = { bodyUnitMode = it }
            )
            Spacer(Modifier.height(10.dp))
            SegmentalBodyCompositionSection(
                sl = sl,
                initialModeFat = (type == MetricType.BODY_FAT),
                daysCount = daysCount,
                externalUnitMode = bodyUnitMode,
                onUnitModeChange = { bodyUnitMode = it }
            )
        }
    }
}

/**
 * Rozbalovací (ve výchozím stavu schovaná) karta seznamu naměřených hodnot s odloženým načítáním.
 * Při otevření detailu metriky z obrazovky Dnes nebo v záložce Metriky je seznam sbalený
 * a historické záznamy se z databáze začnou načítat teprve ve chvíli, kdy uživatel kartu rozklikne.
 */
@Composable
fun LazyMetricHistoryListCard(
    sl: ServiceLocator,
    type: MetricType,
    usual: app.pulse4.analytics.Baseline.UsualRange? = null,
    refWeightKg: Double? = null,
    weightsByDate: Map<String, Double> = emptyMap(),
    bodyUnitMode: BodyUnitMode = BodyUnitMode.KG,
    sleepScoresByDate: Map<String, Double> = emptyMap(),
    sleepDetailsByDate: Map<String, SleepDetails> = emptyMap(),
    refreshTick: Int = 0,
    onStatusMessage: ((String) -> Unit)? = null,
    onRefreshRequested: (() -> Unit)? = null,
) {
    val cfg = getMetricUiConfig(type)
    val statusBand = rememberPersonalBand(sl, type, refreshTick)
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    val pageSize = 8

    // Ve výchozím stavu je seznam hodnot schovaný (sbalený) a nic z DB nenačítá
    var isExpanded by rememberSaveable(type) { mutableStateOf(false) }

    var loadedItems by remember(type, refreshTick) {
        mutableStateOf<List<app.pulse4.domain.MetricObservation>>(emptyList())
    }
    var totalCount by remember(type, refreshTick) { mutableStateOf(0) }
    var dbOffset by remember(type, refreshTick) { mutableStateOf(0) }
    var isInitialLoading by remember(type, refreshTick) { mutableStateOf(false) }
    var isLoadingMore by remember(type, refreshTick) { mutableStateOf(false) }
    var hasMore by remember(type, refreshTick) { mutableStateOf(true) }
    // Stav řádků složení těla podle vlastníkova pohledu (započítáno / čeká na rozhodnutí / nezapočítáno);
    // `null` = typ, kterého se vážení netýká. Řádky bez stavu patří jinému profilu Withings a neukazují se.
    var rowStatus by remember(type, refreshTick) {
        mutableStateOf<Map<String, app.pulse4.domain.Weighings.Status>?>(null)
    }
    val shownItems = remember(loadedItems, rowStatus) {
        val status = rowStatus
        if (status == null) loadedItems else loadedItems.filter { it.id in status }
    }
    fun isCounted(obs: app.pulse4.domain.MetricObservation): Boolean =
        rowStatus?.get(obs.id)?.let { it == app.pulse4.domain.Weighings.Status.SHOWN } ?: true

    // První stránka se načte teprve tehdy, když uživatel seznam rozbalí (isExpanded == true)
    LaunchedEffect(isExpanded, type, refreshTick) {
        if (!isExpanded || loadedItems.isNotEmpty()) return@LaunchedEffect
        isInitialLoading = true
        val (firstBatch, count) = withContext(Dispatchers.IO) {
            if (type == MetricType.ECG) {
                val allEcg = ECG_METRIC_TYPES.flatMap { t ->
                    sl.db.observations().pagedForType(t.name, limit = 1000, offset = 0)
                }.map { it.toDomain() }
                val merged = mergeEcgHistoryObservations(allEcg)
                merged.take(pageSize) to merged.size
            } else {
                val total = sl.db.observations().countForType(type.name)
                val rows = sl.db.observations()
                    .pagedForType(type.name, limit = pageSize, offset = 0)
                    .map { it.toDomain() }
                rows to total
            }
        }
        rowStatus = withContext(Dispatchers.IO) { historyRowStatuses(sl, type, firstBatch) }
        loadedItems = firstBatch
        totalCount = maxOf(count, firstBatch.size)
        dbOffset = firstBatch.size
        hasMore = dbOffset < totalCount && (type == MetricType.ECG || firstBatch.size >= pageSize)
        isInitialLoading = false
    }

    val shouldLoadMore by remember {
        derivedStateOf {
            val layoutInfo = listState.layoutInfo
            val totalVisible = layoutInfo.totalItemsCount
            val lastVisibleIdx = layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            isExpanded && totalVisible > 0 && lastVisibleIdx >= totalVisible - 2
        }
    }

    // Celá načtená stránka může patřit jinému profilu: pak se dočítá dál, i když seznam není čím rolovat.
    val nothingVisibleYet = loadedItems.isNotEmpty() && shownItems.isEmpty()
    LaunchedEffect(shouldLoadMore, nothingVisibleYet, isExpanded, hasMore, isInitialLoading, isLoadingMore) {
        if (isExpanded && (shouldLoadMore || nothingVisibleYet) && hasMore && !isInitialLoading && !isLoadingMore) {
            isLoadingMore = true
            val nextBatch = withContext(Dispatchers.IO) {
                if (type == MetricType.ECG) {
                    val allEcg = ECG_METRIC_TYPES.flatMap { t ->
                        sl.db.observations().pagedForType(t.name, limit = 1000, offset = 0)
                    }.map { it.toDomain() }
                    mergeEcgHistoryObservations(allEcg).drop(dbOffset).take(pageSize)
                } else {
                    sl.db.observations()
                        .pagedForType(type.name, limit = pageSize, offset = dbOffset)
                        .map { it.toDomain() }
                }
            }
            if (nextBatch.isEmpty()) {
                hasMore = false
            } else {
                val existingIds = loadedItems.asSequence().map { it.id }.toHashSet()
                val uniqueNew = nextBatch.filterNot { it.id in existingIds }
                val newStatus = withContext(Dispatchers.IO) { historyRowStatuses(sl, type, uniqueNew) }
                if (newStatus != null) rowStatus = rowStatus.orEmpty() + newStatus
                loadedItems = loadedItems + uniqueNew
                dbOffset += nextBatch.size
                if (nextBatch.size < pageSize || dbOffset >= totalCount) {
                    hasMore = false
                }
            }
            isLoadingMore = false
        }
    }

    val sectionTitleText = when (type) {
        MetricType.SLEEP_DURATION -> tr("Deník spánku", "Sleep diary")
        MetricType.WEIGHT -> tr("Historie vážení", "Weigh-in history")
        MetricType.ECG -> tr("Historie záznamů EKG", "ECG recording history")
        else -> tr("Seznam naměřených hodnot", "List of measured values")
    }

    val sectionIcon = when (type) {
        MetricType.SLEEP_DURATION -> Icons.Outlined.Nightlight
        MetricType.WEIGHT -> Icons.Outlined.History
        else -> Icons.Outlined.FormatListBulleted
    }

    Card(
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 4.dp),
        shape = RoundedCornerShape(22.dp),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF090E18)),
        border = BorderStroke(
            1.dp,
            Brush.horizontalGradient(
                listOf(
                    cfg.color.copy(alpha = if (isExpanded) 0.50f else 0.32f),
                    Color.White.copy(alpha = 0.12f),
                    cfg.color.copy(alpha = 0.20f)
                )
            )
        )
    ) {
        Column(Modifier.fillMaxWidth()) {
            // Klikací hlavička pro rozbalení / sbalení seznamu hodnot
            Row(
                Modifier
                    .fillMaxWidth()
                    .clickable { isExpanded = !isExpanded }
                    .padding(horizontal = 14.dp, vertical = 13.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Box(
                        modifier = Modifier
                            .size(32.dp)
                            .background(cfg.color.copy(alpha = 0.18f), RoundedCornerShape(9.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            sectionIcon,
                            contentDescription = null,
                            tint = cfg.color,
                            modifier = Modifier.size(16.dp)
                        )
                    }
                    Spacer(Modifier.width(10.dp))
                    Column {
                        Text(
                            text = sectionTitleText,
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(
                            text = when {
                                !isExpanded -> tr("Jednotlivé hodnoty", "Individual values")
                                isInitialLoading && loadedItems.isEmpty() -> tr("Načítání záznamů…", "Loading records…")
                                hasMore -> tr("Zobrazeno ${shownItems.size} z $totalCount · rolujte pro starší", "Showing ${shownItems.size} of $totalCount · scroll for older")
                                shownItems.isEmpty() -> stringResource(R.string.ui_zatim_zadne_historicke_hodnoty)
                                else -> pluralStringResource(R.plurals.ui2_all_records_loaded, shownItems.size, shownItems.size)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .background(
                                if (isExpanded) cfg.color.copy(alpha = 0.20f) else Color(0xFF141D2E),
                                RoundedCornerShape(10.dp)
                            )
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(
                            text = if (isExpanded) tr("Skrýt ▲", "Hide ▲") else tr("Rozbalit ▼", "Expand ▼"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = if (isExpanded) cfg.color else Color(0xFFE2E8F0)
                        )
                    }
                }
            }

            if (isExpanded) {
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                ) {
                    if (isInitialLoading && loadedItems.isEmpty()) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(110.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(18.dp),
                                    strokeWidth = 2.dp,
                                    color = cfg.color
                                )
                                Text(stringResource(R.string.ui_nacitani_poslednich_hodnot),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    } else if (shownItems.isEmpty()) {
                        Text(stringResource(R.string.ui_zatim_zadne_historicke_hodnoty),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8),
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        // Vnitřní rolovací okno LazyColumn – vykresluje pouze viditelné řádky a plynule dočítá další
                        LazyColumn(
                            state = listState,
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 160.dp, max = 336.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            contentPadding = PaddingValues(vertical = 2.dp)
                        ) {
                    itemsIndexed(
                        items = shownItems,
                        key = { _, obs -> obs.id }
                    ) { index, obs ->
                        // Změna jen proti starší započítané hodnotě; nerozhodnuté / cizí vážení se neporovnává.
                        val counted = isCounted(obs)
                        val deltaVal = app.pulse4.ui.HistoryList.deltaToPreviousCounted(shownItems, index, ::isCounted) { it.value }
                        val notCountedLabel = when (rowStatus?.get(obs.id)) {
                            app.pulse4.domain.Weighings.Status.PENDING -> stringResource(R.string.withings_history_pending)
                            app.pulse4.domain.Weighings.Status.HIDDEN -> stringResource(R.string.withings_history_not_counted)
                            else -> null
                        }

                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(14.dp),
                            color = if (index == 0) cfg.color.copy(alpha = 0.11f) else Color(0xFF111826),
                            border = BorderStroke(
                                0.8.dp,
                                if (index == 0) cfg.color.copy(alpha = 0.40f) else Color.White.copy(alpha = 0.06f)
                            ),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            when (type) {
                                MetricType.SLEEP_DURATION -> {
                                    val st = fmt.hourMinute(obs.startUtcMs, obs.zoneId)
                                    val en = obs.endUtcMs?.let { fmt.hourMinute(it, obs.zoneId) } ?: "—"
                                    val sc = sleepScoresByDate[obs.localDate ?: ""]
                                    val det = sleepDetailsByDate[obs.localDate ?: ""]
                                    val awakeText = det?.awakeCount?.let { tr(" · Probuzení: ${it}×", " · Awakenings: $it×") }.orEmpty()
                                    FlowRow(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        itemVerticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Column {
                                            Text(
                                                obs.localDate?.let(fmt::date) ?: fmt.time(obs.startUtcMs, obs.zoneId),
                                                style = MaterialTheme.typography.bodyMedium,
                                                fontWeight = FontWeight.Bold,
                                                color = Color.White
                                            )
                                            Text(
                                                "$st → $en · ${sourceName(obs.provider)}$awakeText",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFF94A3B8)
                                            )
                                        }
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            if (sc != null) {
                                                Text(
                                                    tr("Skóre ${sc.toInt()}", "Score ${sc.toInt()}"),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color(0xFFA855F7),
                                                    modifier = Modifier
                                                        .padding(end = 10.dp)
                                                        .background(Color(0xFFA855F7).copy(alpha = 0.16f), RoundedCornerShape(8.dp))
                                                        .padding(horizontal = 8.dp, vertical = 3.dp)
                                                )
                                            }
                                            Text(
                                                fmt.sleep(obs.value),
                                                style = MaterialTheme.typography.titleMedium.copy(
                                                    fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                                ),
                                                fontWeight = FontWeight.ExtraBold,
                                                color = cfg.color
                                            )
                                        }
                                    }
                                }

                                MetricType.WEIGHT -> {
                                    ContentWithActions(
                                        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                        actions = {
                                            Row {
                                                TextButton(onClick = {
                                                    scope.launch(Dispatchers.IO) {
                                                        val ok = sl.withings.forwardSingleWeightToChild(obs, System.currentTimeMillis(), excludeFromParent = true)
                                                        onStatusMessage?.invoke(
                                                            if (ok) tr(
                                                                "Váha ${fmt.weight(obs.value)} odeslána do telefonu dítěte.",
                                                                "Weight ${fmt.weight(obs.value)} was sent to the child's phone.",
                                                            )
                                                            else tr(
                                                                "Nejprve vyberte kontakt dítěte v Nastavení → Váha.",
                                                                "First choose the child's contact in Settings → Weight.",
                                                            )
                                                        )
                                                        onRefreshRequested?.invoke()
                                                    }
                                                }) {
                                                    Text(stringResource(R.string.ui_poslat_diteti), style = MaterialTheme.typography.labelSmall, color = Color(0xFF38BDF8), maxLines = 1, softWrap = false)
                                                }
                                                TextButton(onClick = {
                                                    scope.launch(Dispatchers.IO) {
                                                        sl.withings.markWrong(obs.id, System.currentTimeMillis())
                                                        onRefreshRequested?.invoke()
                                                    }
                                                }) {
                                                    Text(stringResource(R.string.ui_cizi), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), maxLines = 1, softWrap = false)
                                                }
                                            }
                                        },
                                    ) {
                                        Column {
                                            FlowRow(
                                                itemVerticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                Text(
                                                    fmt.weight(obs.value),
                                                    style = MaterialTheme.typography.bodyMedium.copy(
                                                        fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                                    ),
                                                    fontWeight = FontWeight.ExtraBold,
                                                    color = if (counted) Color.White else MutedText
                                                )
                                                if (deltaVal != null && kotlin.math.abs(deltaVal) >= 0.05) {
                                                    val convD = fmt.convertWeight(deltaVal)
                                                    val sign = if (convD >= 0) "+" else ""
                                                    Text(
                                                        "$sign${fmt.number(convD, 1)} ${fmt.weightUnit()}",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = Color(0xFF94A3B8)
                                                    )
                                                }
                                            }
                                            Text(
                                                "${obs.localDate?.let(fmt::date) ?: fmt.time(obs.startUtcMs, obs.zoneId)} · ${sourceName(obs.provider)}" +
                                                    notCountedLabel?.let { " · $it" }.orEmpty(),
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFF94A3B8)
                                            )
                                        }
                                    }
                                }

                                else -> {
                                    val rowWeightKg = obs.localDate?.let { weightsByDate[it] } ?: refWeightKg
                                    val displayValue = if (isConvertibleBodyCompMetric(obs.type)) {
                                        formatBodyCompValue(obs.type, obs.value, rowWeightKg, bodyUnitMode, includeSecondary = true)
                                    } else {
                                        formatMetricValue(obs.type, obs.value)
                                    }

                                    val bandDotColor = metricDotColor(type, obs.value, statusBand, cfg.color)

                                    ContentWithActions(
                                        Modifier
                                            .fillMaxWidth()
                                            .padding(horizontal = 12.dp, vertical = 10.dp),
                                        actions = {
                                            Text(
                                                text = displayValue,
                                                style = MaterialTheme.typography.bodyMedium.copy(
                                                    fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                                ),
                                                fontWeight = FontWeight.ExtraBold,
                                                color = if (counted) cfg.color else MutedText
                                            )
                                        },
                                    ) {
                                        Row(verticalAlignment = Alignment.CenterVertically) {
                                            Box(
                                                modifier = Modifier
                                                    .size(7.dp)
                                                    .clip(CircleShape)
                                                    .background(bandDotColor)
                                            )
                                            Spacer(Modifier.width(9.dp))
                                            Column {
                                                Text(
                                                    obs.localDate?.let(fmt::date) ?: fmt.time(obs.startUtcMs, obs.zoneId),
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.SemiBold,
                                                    color = Color.White
                                                )
                                                if (type in ECG_METRIC_TYPES) {
                                                    val det = parseEcgOrigin(obs.origin, obs.value)
                                                    val rhythm = when (det.afibClassification) {
                                                        0 -> tr("AFib nezjištěna", "No AFib detected")
                                                        1 -> tr("AFib detekována", "AFib detected")
                                                        2 -> tr("Neprůkazný záznam", "Inconclusive recording")
                                                        else -> tr("Záznam EKG", "ECG recording")
                                                    }
                                                    val hrPart = det.heartRate?.takeIf { it > 0 }?.let { " · $it bpm" } ?: ""
                                                    Text(
                                                        "$rhythm$hrPart",
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.SemiBold,
                                                        color = if (det.afibClassification == 1) Color(0xFFEF4444) else Color(0xFF10B981)
                                                    )
                                                } else {
                                                    Text(
                                                        sourceName(obs.provider) + notCountedLabel?.let { " · $it" }.orEmpty(),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = MutedText
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                        }
                    }

                    if (isLoadingMore) {
                        item(key = "loading_more_footer") {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 8.dp),
                                horizontalArrangement = Arrangement.Center,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(15.dp),
                                    strokeWidth = 2.dp,
                                    color = cfg.color
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.ui_nacitani_starsich_zaznamu),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    }
                }
            }
                }
            }
        }
    }
}

/**
 * Stav řádků historie složení těla podle vlastníkova pohledu; `null` u typů, kterých se vážení netýká
 * (a při chybě čtení – pak se řádky ukážou jako dřív).
 */
private fun historyRowStatuses(
    sl: ServiceLocator,
    type: MetricType,
    rows: List<app.pulse4.domain.MetricObservation>,
): Map<String, app.pulse4.domain.Weighings.Status>? =
    if (type !in app.pulse4.domain.Weighings.BODY_TYPES) null
    else runCatchingCancellable { sl.withings.weighingStatuses(rows) }.getOrNull()

data class SleepDetails(
    val deepS: Double? = null,
    val lightS: Double? = null,
    val remS: Double? = null,
    val awakeS: Double? = null,
    val awakeCount: Int? = null,
    val napS: Double? = null,
)

private data class DedicatedBundle(
    val today: LocalDate,
    val zone: ZoneId,
    val mainSeries: MetricSeries,
    val latestObs: app.pulse4.domain.MetricObservation?,
    val sleepScoreSeries: MetricSeries?,
    val bodyFatSeries: MetricSeries?,
    val sleepScoresByDate: Map<String, Double>,
    val sleepDetailsByDate: Map<String, SleepDetails> = emptyMap(),
    val suspectWeights: List<app.pulse4.domain.MetricObservation> = emptyList(),
    val refWeightKg: Double? = null,
    val weightsByDate: Map<String, Double> = emptyMap(),
    val latestMuscleKg: Double? = null,
    val latestFatPct: Double? = null,
    val latestBoneKg: Double? = null,
)

@Composable
private fun StatBox(title: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 4.dp)) {
        Text(title, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
        Text(value, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.SemiBold, color = Color.White, modifier = Modifier.padding(top = 2.dp))
    }
}

private data class MultiMetricEntry(
    val type: MetricType,
    val series: MetricSeries,
    val latestObs: app.pulse4.domain.MetricObservation?,
)

/** Cache key of a Metrics bundle: everything the computed result depends on. */
internal data class MetricsBundleKey(
    val types: List<MetricType>,
    val days: Int,
    val units: UnitSystem,
    val today: String,
)

private val metricsBundleCache = LastResultCache<MetricsBundleKey, MetricsScreenBundle>(maxEntries = 6)

/**
 * Metric types that must be read straight from the observation table for the Metrics bundle: the selected
 * ones that are NOT served by `withings.trend()` (body composition / ECG) plus WEIGHT (fallback when the
 * trend is empty). Everything else is not queried at all, instead of loading every type for the window.
 */
internal fun metricsRangeQueryTypes(selected: List<MetricType>): List<MetricType> =
    (selected.filter { it !in WithingsService.BODY_COMPOSITION_TYPES } + MetricType.WEIGHT).distinct()

/** Loads the Metrics bundle (runs on IO). Each Withings trend is computed at most once per bundle. */
private fun loadMetricsBundle(sl: ServiceLocator, selectedTypes: List<MetricType>, daysCount: Int, today: LocalDate): MetricsScreenBundle {
    val from = today.minusDays((daysCount - 1).toLong()).toString()
    val rangeObs = metricsRangeQueryTypes(selectedTypes)
        .flatMap { t -> sl.db.observations().forTypeInRange(t.name, from, today.toString()) }
        .map { it.toDomain() }

    val trends = HashMap<MetricType, List<app.pulse4.domain.MetricObservation>>()
    fun trend(t: MetricType) = trends.getOrPut(t) {
        runCatchingCancellable { sl.withings.trend(t, daysCount) }.getOrDefault(emptyList())
    }

    // Referenční hodnoty z jednoho místa (stejné jako v detailu metriky): jen efektivní řádky, žádné surové čtení.
    val bodyRef = runCatchingCancellable { sl.withings.bodyReference(daysCount) }.getOrNull()

    val entries = selectedTypes.map { t ->
        val rows = if (t in WithingsService.BODY_COMPOSITION_TYPES) trend(t) else rangeObs
        val s = MetricSeries.build(t, rows, today, daysCount)
        val latest = rows.filter { it.type == t && !it.deleted }.maxByOrNull { it.startUtcMs }
        MultiMetricEntry(t, s, latest?.let(WatchWindows::lastSample))
    }

    return MetricsScreenBundle(
        entries = entries,
        refWeightKg = bodyRef?.refWeightKg,
        weightsByDate = bodyRef?.weightsByDate.orEmpty(),
        latestMuscleKg = bodyRef?.latestMuscleKg,
        latestFatPct = bodyRef?.latestFatPct,
        latestBoneKg = bodyRef?.latestBoneKg
    )
}

private data class MetricsScreenBundle(
    val entries: List<MultiMetricEntry>,
    val refWeightKg: Double?,
    val weightsByDate: Map<String, Double>,
    val latestMuscleKg: Double?,
    val latestFatPct: Double?,
    val latestBoneKg: Double?,
)

fun getMetricArtworkRes(type: MetricType): Int = when (type) {
    MetricType.HRV, MetricType.HRV_MORNING -> R.drawable.img_motif_hrv_autonomic
    MetricType.RESTING_HEART_RATE, MetricType.HEART_RATE -> R.drawable.img_motif_heart_real
    MetricType.SLEEP_DURATION, MetricType.SLEEP_SCORE,
    MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
    MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_NAP -> R.drawable.img_motif_sleep_night
    MetricType.BODY_BATTERY -> R.drawable.img_motif_body_battery
    MetricType.STRESS -> R.drawable.img_motif_brain_stress
    MetricType.STEPS, MetricType.CALORIES, MetricType.ACTIVE_CALORIES, MetricType.DISTANCE, MetricType.FLOORS, MetricType.ASCENT,
    MetricType.ALTITUDE, MetricType.INTENSITY_MINUTES -> R.drawable.img_motif_steps_trail
    MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BMR, MetricType.METABOLIC_AGE -> R.drawable.img_motif_body_silhouette
    MetricType.BODY_FAT, MetricType.VISCERAL_FAT -> R.drawable.img_motif_body_fat
    MetricType.BODY_WATER -> R.drawable.img_motif_body_water
    MetricType.BONE_MASS -> R.drawable.img_motif_bone_mass
    MetricType.ECG, MetricType.ECG_HR, MetricType.ECG_QTC, MetricType.ECG_QRS, MetricType.ECG_AFIB, MetricType.VASCULAR_AGE, MetricType.PULSE_WAVE_VELOCITY -> R.drawable.img_motif_ecg_signal
    MetricType.SPO2, MetricType.RESPIRATION -> R.drawable.img_nordic_wellness_hero
}

fun getMetricMotifKind(type: MetricType): MetricMotifKind = when (type) {
    MetricType.HRV, MetricType.HRV_MORNING -> MetricMotifKind.HRV_AUTONOMIC
    MetricType.RESTING_HEART_RATE, MetricType.HEART_RATE -> MetricMotifKind.HEART_PULSE
    MetricType.SLEEP_DURATION, MetricType.SLEEP_SCORE,
    MetricType.SLEEP_DEEP, MetricType.SLEEP_LIGHT, MetricType.SLEEP_REM,
    MetricType.SLEEP_AWAKE, MetricType.SLEEP_AWAKE_COUNT, MetricType.SLEEP_NAP -> MetricMotifKind.SLEEP_NOCTURNAL
    MetricType.BODY_BATTERY -> MetricMotifKind.RECOVERY_SUNRISE
    MetricType.STRESS -> MetricMotifKind.AUTONOMIC_STRESS
    MetricType.STEPS, MetricType.CALORIES, MetricType.ACTIVE_CALORIES, MetricType.DISTANCE, MetricType.FLOORS, MetricType.ASCENT,
    MetricType.ALTITUDE, MetricType.INTENSITY_MINUTES -> MetricMotifKind.STEPS_TRAIL
    MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BMR, MetricType.METABOLIC_AGE -> MetricMotifKind.BODY_COMPOSITION
    MetricType.BODY_FAT, MetricType.VISCERAL_FAT -> MetricMotifKind.BODY_FAT
    MetricType.BODY_WATER -> MetricMotifKind.BODY_WATER
    MetricType.BONE_MASS -> MetricMotifKind.BONE_MASS
    MetricType.ECG, MetricType.ECG_HR, MetricType.ECG_QTC, MetricType.ECG_QRS, MetricType.ECG_AFIB, MetricType.VASCULAR_AGE, MetricType.PULSE_WAVE_VELOCITY -> MetricMotifKind.ECG_SIGNAL
    MetricType.SPO2, MetricType.RESPIRATION -> MetricMotifKind.HRV_AUTONOMIC
}

private data class CorrelationPresetCardDef(
    val title: String,
    val subtitle: String,
    val icon: ImageVector,
    val types: LinkedHashSet<MetricType>,
    val artworkRes: Int,
    val accentColor: Color,
    val secondaryColor: Color,
)

/**
 * Obrazovka Metriky (záložka Metriky):
 * Ambiciózní Biometrická Observatoř s fotografickými světy, procedurálními vrstvami,
 * vizuálními kartami korelačních předvoleb a chronografickými ukazateli.
 */
@Composable
fun MetricsScreen(sl: ServiceLocator, initialType: MetricType? = null) {
    // Filter state uses rememberSaveable so it survives rotation (Activity recreation) and process
    // death; the last selection is also persisted in Settings for app restarts. A deep link with
    // an explicit type overrides only the metric selection.
    val initialFilter = remember(initialType) {
        val stored = sl.settings.metricsFilterState ?: MetricsFilterState()
        if (initialType != null) stored.copy(types = listOf(initialType)) else stored
    }
    var selectedTypes by rememberSaveable(initialType, stateSaver = MetricTypeSetSaver) {
        mutableStateOf(initialFilter.selectedTypes)
    }
    var normalizeMultiChart by rememberSaveable(initialType) { mutableStateOf(initialFilter.normalize) }
    var bodyUnitMode by rememberSaveable(initialType) { mutableStateOf(initialFilter.bodyUnitMode) }
    var showSeparateCards by rememberSaveable(initialType) { mutableStateOf(initialFilter.showSeparateCards) }
    var multiInfoDialogType by remember { mutableStateOf<MetricType?>(null) }
    var daysCount by rememberSaveable(initialType) { mutableStateOf(initialFilter.daysCount) }
    LaunchedEffect(selectedTypes, daysCount, normalizeMultiChart, bodyUnitMode, showSeparateCards) {
        val snapshot = MetricsFilterState(
            types = selectedTypes.toList(),
            daysCount = daysCount,
            normalize = normalizeMultiChart,
            bodyUnitMode = bodyUnitMode,
            showSeparateCards = showSeparateCards,
        )
        withContext(Dispatchers.IO) {
            runCatchingCancellable { sl.settings.metricsFilterState = snapshot }
        }
    }
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val metricsScope = rememberCoroutineScope()

    var metricsMenuExpanded by remember { mutableStateOf(false) }
    // Conflict-free colors for metrics shown together (chart lines, legend, selection chips).
    val seriesOrder = selectedTypes.toList()
    val seriesStyles = remember(seriesOrder) { assignSeriesColors(seriesOrder) }

    val allAvailableTypes = listOf(
        MetricType.HRV,
        MetricType.HRV_MORNING,
        MetricType.RESTING_HEART_RATE,
        MetricType.SLEEP_DURATION,
        MetricType.BODY_BATTERY,
        MetricType.STRESS,
        MetricType.STEPS,
        MetricType.CALORIES,
        MetricType.ACTIVE_CALORIES,
        MetricType.DISTANCE,
        MetricType.FLOORS,
        MetricType.ASCENT,
        MetricType.INTENSITY_MINUTES,
        MetricType.ALTITUDE,
        MetricType.WEIGHT,
        MetricType.BODY_FAT,
        MetricType.MUSCLE_MASS,
        MetricType.BODY_WATER,
        MetricType.BONE_MASS,
        MetricType.FAT_FREE_MASS,
        MetricType.VISCERAL_FAT,
        MetricType.VASCULAR_AGE,
        MetricType.PULSE_WAVE_VELOCITY,
        MetricType.BMR,
        MetricType.METABOLIC_AGE,
        MetricType.ECG_QTC,
        MetricType.ECG_HR,
        MetricType.ECG_QRS,
        MetricType.ECG_AFIB,
        MetricType.ECG,
        MetricType.SPO2,
        MetricType.RESPIRATION
    )

    val correlationPresets = remember {
        listOf(
            CorrelationPresetCardDef(
                title = tr("Regenerace", "Recovery"),
                subtitle = tr("HRV · Klidový tep", "HRV · Resting HR"),
                icon = PulseIcons.Hrv,
                types = linkedSetOf(MetricType.HRV, MetricType.RESTING_HEART_RATE),
                artworkRes = R.drawable.img_nordic_wellness_hero,
                accentColor = MetricPalette.Hrv,
                secondaryColor = MetricPalette.RestingHeartRate
            ),
            CorrelationPresetCardDef(
                title = tr("Noční obnova", "Nightly recovery"),
                subtitle = tr("Spánek · HRV · B.Battery", "Sleep · HRV · B.Battery"),
                icon = PulseIcons.Sleep,
                types = linkedSetOf(MetricType.SLEEP_DURATION, MetricType.HRV, MetricType.BODY_BATTERY),
                artworkRes = R.drawable.img_motif_sleep_night,
                accentColor = MetricPalette.SleepDuration,
                secondaryColor = MetricPalette.Hrv
            ),
            CorrelationPresetCardDef(
                title = tr("Složení těla", "Body composition"),
                subtitle = tr("Váha · Svaly · Tuk", "Weight · Muscle · Fat"),
                icon = PulseIcons.BodyComposition,
                types = linkedSetOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BODY_FAT),
                artworkRes = R.drawable.img_motif_body_silhouette,
                accentColor = MetricPalette.Muscle,
                secondaryColor = MetricPalette.Fat
            ),
            CorrelationPresetCardDef(
                title = tr("Srdce & EKG", "Heart & ECG"),
                subtitle = tr("Klidový tep · EKG QTc", "Resting HR · ECG QTc"),
                icon = PulseIcons.Ecg,
                types = linkedSetOf(MetricType.RESTING_HEART_RATE, MetricType.ECG_QTC),
                artworkRes = R.drawable.img_motif_ecg_signal,
                accentColor = MetricPalette.RestingHeartRate,
                secondaryColor = MetricPalette.EcgQtc
            ),
            CorrelationPresetCardDef(
                title = tr("Energie & Stres", "Energy & Stress"),
                subtitle = tr("Body Battery · Stres", "Body Battery · Stress"),
                icon = PulseIcons.BodyBattery,
                types = linkedSetOf(MetricType.BODY_BATTERY, MetricType.STRESS),
                artworkRes = R.drawable.img_motif_body_battery,
                accentColor = MetricPalette.BodyBattery,
                secondaryColor = MetricPalette.Stress
            ),
            CorrelationPresetCardDef(
                title = tr("Hydratace & Kosti", "Hydration & Bones"),
                subtitle = tr("Voda v těle · Kostní hmota", "Body water · Bone mass"),
                icon = PulseIcons.BodyWater,
                types = linkedSetOf(MetricType.BODY_WATER, MetricType.BONE_MASS),
                artworkRes = R.drawable.img_motif_body_water,
                accentColor = MetricPalette.Water,
                secondaryColor = MetricPalette.Bone
            ),
            CorrelationPresetCardDef(
                title = tr("Váha & Pohyb", "Weight & Movement"),
                subtitle = tr("Hmotnost · Denní kroky", "Weight · Daily steps"),
                icon = PulseIcons.Steps,
                types = linkedSetOf(MetricType.WEIGHT, MetricType.STEPS),
                artworkRes = R.drawable.img_alpine_trail_hero,
                accentColor = MetricPalette.Weight,
                secondaryColor = MetricPalette.Steps
            )
        )
    }

    // Stale-while-revalidate: the last bundle for the same selection is shown instantly on tab entry and refreshed
    // in the background; a failed load becomes a visible "retry" state instead of an endless spinner.
    var bundleRetry by remember { mutableStateOf(0) }
    // Den se přepne o půlnoci i bez nových dat (H1-13); bundle se pak načte pro nové okno.
    val metricsToday = rememberToday(sl).value.toString()
    val metricsObsFrom = remember(metricsToday, daysCount) {
        LocalDate.parse(metricsToday).minusDays(maxOf(daysCount, 90).toLong()).toString()
    }
    val metricsObsRev by remember(sl, metricsObsFrom) { sl.db.observations().observeRevisionSince(metricsObsFrom) }.collectAsStateWithLifecycle(initialValue = null)
    LaunchedEffect(metricsObsRev) {
        if (metricsObsRev != null) bundleRetry++
    }
    val bundleKey = MetricsBundleKey(
        types = selectedTypes.toList(),
        days = daysCount,
        units = units,
        today = metricsToday,
    )
    val bundleState by ioCached(bundleKey, metricsBundleCache, bundleRetry) {
        loadMetricsBundle(sl, bundleKey.types, daysCount, LocalDate.parse(bundleKey.today))
    }
    val multiBundle: MetricsScreenBundle? = bundleState.valueOrNull()


    val primarySelectedType = selectedTypes.firstOrNull() ?: MetricType.HRV
    val primaryCfg = getMetricUiConfig(primarySelectedType)
    val matchingPreset = correlationPresets.firstOrNull { it.types == selectedTypes }
    val heroArtworkRes = matchingPreset?.artworkRes ?: getMetricArtworkRes(primarySelectedType)
    val heroAccentColor = matchingPreset?.accentColor ?: primaryCfg.color
    val heroMotifKind = getMetricMotifKind(primarySelectedType)

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // =========================================================================
        // 1. AMBICIÓZNÍ HERO OBSERVATOŘ METRIK & KORELACÍ (FOTOGRAFIE + PROCEDURÁLNÍ VRSTVY)
        // =========================================================================
        Card(
            shape = RoundedCornerShape(28.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF060B14)),
            border = BorderStroke(
                1.2.dp,
                Brush.linearGradient(
                    listOf(
                        heroAccentColor.copy(alpha = 0.65f),
                        Color.White.copy(alpha = 0.22f),
                        heroAccentColor.copy(alpha = 0.30f)
                    )
                )
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp)
        ) {
            Box(Modifier.fillMaxWidth()) {
                // Vrstva 1: Živá fotografická scéna reagující na vybranou metriku či korelaci
                androidx.compose.animation.Crossfade(
                    targetState = heroArtworkRes,
                    label = "metricsHeroPhoto",
                    modifier = Modifier.matchParentSize()
                ) { artRes ->
                    ArtworkImage(
                        res = artRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        alpha = 0.84f
                    )
                }

                // Vrstva 2: Sochařský atmosférický závoj + procedurální biometrické siločáry
                Canvas(Modifier.matchParentSize()) {
                    val w = size.width
                    val h = size.height
                    drawRect(
                        brush = Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.00f to Color(0xCC040811),
                                0.38f to Color(0x66040811),
                                0.72f to Color(0xAA040811),
                                1.00f to Color(0xF2040811)
                            )
                        )
                    )
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                heroAccentColor.copy(alpha = 0.28f),
                                heroAccentColor.copy(alpha = 0.06f),
                                Color.Transparent
                            ),
                            center = Offset(w * 0.82f, h * 0.26f),
                            radius = w * 0.65f
                        ),
                        center = Offset(w * 0.82f, h * 0.26f),
                        radius = w * 0.65f
                    )
                    // Jemné chronografické oběžné dráhy na pozadí
                    listOf(0.24f, 0.38f, 0.54f).forEachIndexed { idx, rFrac ->
                        drawCircle(
                            color = heroAccentColor.copy(alpha = 0.14f - idx * 0.03f),
                            radius = w * rFrac,
                            center = Offset(w * 0.84f, h * 0.24f),
                            style = Stroke(width = 1.2.dp.toPx())
                        )
                    }
                    drawMetricMotifIllustration(
                        motifKind = heroMotifKind,
                        primaryColor = heroAccentColor,
                        secondaryColor = Color.White,
                        alphaMultiplier = 0.90f
                    )
                }

                Column(Modifier.padding(16.dp)) {
                    // Horní lišta s titulkem a přepínačem období (7D / 14D / 30D / 90D / 1R)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.Top
                    ) {
                        Column(Modifier.weight(1f)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(8.dp)
                                        .clip(CircleShape)
                                        .background(heroAccentColor)
                                )
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_biometricka_observator_garmin_withings),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = heroAccentColor,
                                    letterSpacing = 1.2.sp,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = when {
                                    matchingPreset != null -> matchingPreset.title
                                    selectedTypes.size > 1 -> tr("Porovnání ${selectedTypes.size} metrik", "Comparing ${selectedTypes.size} metrics")
                                    else -> primaryCfg.title
                                },
                                style = MaterialTheme.typography.headlineSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                            Text(
                                text = when {
                                    matchingPreset != null -> tr("Srovnání: ${matchingPreset.subtitle}", "Comparison: ${matchingPreset.subtitle}")
                                    selectedTypes.size > 1 -> selectedTypes.joinToString(" · ") { getMetricUiConfig(it).shortLabel }
                                    else -> primaryCfg.explanation.substringBefore(". ").removeSuffix(".") + "."
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFE2E8F0),
                                modifier = Modifier.padding(top = 2.dp)
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        ChartPointsTogglePill(
                            enabled = showChartPointsState,
                            onToggle = {
                                val next = !showChartPointsState
                                showChartPointsState = next
                                metricsScope.launch(Dispatchers.IO) { sl.settings.showChartPoints = next }
                            }
                        )
                    }

                    Spacer(Modifier.height(14.dp))

                    // FOTOGRAFICKÝ KARUSEL KORELAČNÍCH SCÉN (7 připravených kombinací)
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.ui_korelacni_sceny_vice_metrik_najednou),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFCBD5E1),
                            letterSpacing = 0.9.sp,
                            fontSize = 10.sp
                        )
                        if (selectedTypes.size > 1) {
                            Text(
                                text = tr("Zrušit porovnání ✕", "Clear comparison ✕"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF38BDF8),
                                modifier = Modifier
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable { selectedTypes = linkedSetOf(selectedTypes.first()) }
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
                        }
                    }

                    Spacer(Modifier.height(8.dp))

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        correlationPresets.forEach { preset ->
                            val isSelected = selectedTypes == preset.types
                            Card(
                                shape = RoundedCornerShape(18.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF070D17)),
                                border = BorderStroke(
                                    width = if (isSelected) 1.6.dp else 1.dp,
                                    brush = Brush.linearGradient(
                                        if (isSelected) {
                                            listOf(preset.accentColor, Color.White.copy(alpha = 0.7f), preset.secondaryColor)
                                        } else {
                                            listOf(
                                                preset.accentColor.copy(alpha = 0.40f),
                                                Color.White.copy(alpha = 0.12f)
                                            )
                                        }
                                    )
                                ),
                                modifier = Modifier
                                    .width(152.dp)
                                    .height(86.dp)
                                    .clip(RoundedCornerShape(18.dp))
                                    .clickable {
                                        selectedTypes = LinkedHashSet(preset.types)
                                    }
                            ) {
                                Box(Modifier.fillMaxSize()) {
                                    ArtworkImage(
                                        res = preset.artworkRes,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.matchParentSize(),
                                        alpha = if (isSelected) 0.88f else 0.72f
                                    )
                                    Canvas(Modifier.matchParentSize()) {
                                        drawRect(
                                            brush = Brush.verticalGradient(
                                                listOf(
                                                    Color(0x66040811),
                                                    Color(0xCC040811)
                                                )
                                            )
                                        )
                                        if (isSelected) {
                                            drawCircle(
                                                brush = Brush.radialGradient(
                                                    colors = listOf(
                                                        preset.accentColor.copy(alpha = 0.35f),
                                                        Color.Transparent
                                                    )
                                                ),
                                                radius = size.width * 0.65f,
                                                center = Offset(size.width * 0.8f, size.height * 0.25f)
                                            )
                                        }
                                    }
                                    Column(
                                        modifier = Modifier
                                            .fillMaxSize()
                                            .padding(10.dp),
                                        verticalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            // Dvojitý svítící prstenec korelace
                                            Box(
                                                modifier = Modifier
                                                    .size(26.dp)
                                                    .clip(CircleShape)
                                                    .background(Color(0xB3060B14)),
                                                contentAlignment = Alignment.Center
                                            ) {
                                                Canvas(Modifier.fillMaxSize()) {
                                                    drawArc(
                                                        color = preset.accentColor,
                                                        startAngle = -90f,
                                                        sweepAngle = 180f,
                                                        useCenter = false,
                                                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                                    )
                                                    drawArc(
                                                        color = preset.secondaryColor,
                                                        startAngle = 90f,
                                                        sweepAngle = 180f,
                                                        useCenter = false,
                                                        style = Stroke(width = 2.2.dp.toPx(), cap = StrokeCap.Round)
                                                    )
                                                }
                                                Icon(
                                                    imageVector = preset.icon,
                                                    contentDescription = null,
                                                    tint = Color.White,
                                                    modifier = Modifier.size(13.dp)
                                                )
                                            }

                                            if (isSelected) {
                                                Text(stringResource(R.string.ui_aktivni),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    color = preset.accentColor,
                                                    fontSize = 10.sp,
                                                    modifier = Modifier
                                                        .background(Color(0xCC050912), RoundedCornerShape(6.dp))
                                                        .padding(horizontal = 5.dp, vertical = 2.dp)
                                                )
                                            }
                                        }

                                        Column {
                                            Text(
                                                preset.title,
                                                style = MaterialTheme.typography.labelMedium,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = Color.White,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                            Text(
                                                preset.subtitle,
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color(0xFFE2E8F0),
                                                fontSize = 10.sp,
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // FOTOGRAFICKÝ PÁS JEDNOTLIVÝCH METRIK + TLAČÍTKO VLASTNÍHO MULTI-VÝBĚRU
                    ContentWithActions(
                        Modifier.fillMaxWidth(),
                        actions = {
                            Box {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(Color(0xCC0B1424))
                                        .clickable { metricsMenuExpanded = true }
                                        .padding(horizontal = 9.dp, vertical = 4.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        Icons.Outlined.Tune,
                                        contentDescription = null,
                                        tint = heroAccentColor,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        tr("Vybrat hodnoty (${selectedTypes.size})", "Choose values (${selectedTypes.size})"),
                                        maxLines = 1,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = Color.White
                                    )
                                }
                                DropdownMenu(
                                    expanded = metricsMenuExpanded,
                                    onDismissRequest = { metricsMenuExpanded = false }
                                ) {
                                    allAvailableTypes.forEach { t ->
                                        val c = getMetricUiConfig(t)
                                        val isChecked = t in selectedTypes
                                        DropdownMenuItem(
                                            text = {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Icon(c.icon, contentDescription = null, tint = c.color, modifier = Modifier.size(18.dp))
                                                    Spacer(Modifier.width(8.dp))
                                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                                                        Text(c.title, style = MaterialTheme.typography.bodyMedium)
                                                        if (c.unit.isNotBlank()) Text("(${c.unit})", style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                                    }
                                                }
                                            },
                                            leadingIcon = {
                                                Checkbox(
                                                    checked = isChecked,
                                                    onCheckedChange = null,
                                                    modifier = Modifier.size(20.dp)
                                                )
                                            },
                                            onClick = {
                                                if (isChecked) {
                                                    if (selectedTypes.size > 1) {
                                                        val next = LinkedHashSet(selectedTypes)
                                                        next.remove(t)
                                                        selectedTypes = next
                                                    }
                                                } else {
                                                    val next = LinkedHashSet(selectedTypes)
                                                    next.add(t)
                                                    selectedTypes = next
                                                }
                                            }
                                        )
                                    }
                                    Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF232A3B)))
                                    DropdownMenuItem(
                                        text = { Text(stringResource(R.string.ui_hotovo), color = Color(0xFF38BDF8), fontWeight = FontWeight.Bold) },
                                        leadingIcon = { Icon(Icons.Outlined.Check, contentDescription = null, tint = Color(0xFF38BDF8)) },
                                        onClick = { metricsMenuExpanded = false }
                                    )
                                }
                            }
                        },
                    ) {
                        Text(stringResource(R.string.ui_jednotlive_metriky_klepnutim_vyberete),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFFCBD5E1),
                            letterSpacing = 0.9.sp,
                            fontSize = 10.sp
                        )
                    }

                    Spacer(Modifier.height(8.dp))

                    // Horizontální fotografické pilulky pro 1-tap přepnutí jedné metriky
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        allAvailableTypes.forEach { t ->
                            val c = getMetricUiConfig(t)
                            val isSelected = t in selectedTypes
                            val art = getMetricArtworkRes(t)
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF070D17)),
                                border = BorderStroke(
                                    width = if (isSelected) 1.4.dp else 1.dp,
                                    color = if (isSelected) c.color else Color.White.copy(alpha = 0.14f)
                                ),
                                modifier = Modifier
                                    .height(42.dp)
                                    .clip(RoundedCornerShape(14.dp))
                                    .clickable {
                                        selectedTypes = linkedSetOf(t)
                                    }
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    ArtworkImage(
                                        res = art,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.matchParentSize(),
                                        alpha = if (isSelected) 0.80f else 0.45f
                                    )
                                    Box(
                                        Modifier
                                            .matchParentSize()
                                            .background(
                                                if (isSelected) Color(0x99040811) else Color(0xCC040811)
                                            )
                                    )
                                    Row(
                                        modifier = Modifier.padding(horizontal = 11.dp, vertical = 6.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = c.icon,
                                            contentDescription = null,
                                            tint = c.color,
                                            modifier = Modifier.size(15.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            text = c.shortLabel,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.SemiBold,
                                            color = if (isSelected) Color.White else Color(0xFFCBD5E1)
                                        )
                                    }
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(12.dp))

                    // SKLENĚNÁ LIŠTA ČASOVÉHO HORIZONTU (7D · 14D · 30D · 90D · 1R)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(Color(0xB3050912))
                            .padding(4.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        listOf(
                            7 to tr("7 dní", "7 days"),
                            14 to tr("14 dní", "14 days"),
                            30 to tr("30 dní", "30 days"),
                            90 to tr("90 dní", "90 days"),
                            365 to tr("1 rok", "1 year")
                        ).forEach { (d, label) ->
                            val isSel = daysCount == d
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(
                                        if (isSel) heroAccentColor.copy(alpha = 0.26f)
                                        else Color.Transparent
                                    )
                                    .clickable { daysCount = d }
                                    .padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isSel) FontWeight.ExtraBold else FontWeight.Medium,
                                    color = if (isSel) Color.White else Color(0xFF94A3B8)
                                )
                            }
                        }
                    }
                }
            }
        }

        // Aktivní štítky při více vybraných metrikách
        if (selectedTypes.size > 1) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.ui_porovnavane_rady), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                selectedTypes.forEach { t ->
                    val c = getMetricUiConfig(t)
                    FilterChip(
                        selected = true,
                        onClick = {
                            if (selectedTypes.size > 1) {
                                val next = LinkedHashSet(selectedTypes)
                                next.remove(t)
                                selectedTypes = next
                            }
                        },
                        leadingIcon = {
                            Icon(c.icon, contentDescription = null, tint = seriesStyles[t]?.color ?: c.color, modifier = Modifier.size(14.dp))
                        },
                        trailingIcon = {
                            Icon(Icons.Outlined.Close, contentDescription = tr("Odebrat", "Remove"), modifier = Modifier.size(14.dp))
                        },
                        label = { Text(c.shortLabel, style = MaterialTheme.typography.labelSmall) }
                    )
                }
            }
        }

        val bundle = multiBundle
        if (bundle == null) {
            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                shape = RoundedCornerShape(20.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101D))
            ) {
                val failed = bundleState as? LoadState.Failed
                if (failed == null) {
                    Text(stringResource(R.string.ui_nacitani_biometrickych_dat), modifier = Modifier.padding(16.dp), style = MaterialTheme.typography.bodyMedium)
                } else {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.ui_biometricka_data_se_nepodarilo_nacist), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { bundleRetry++ }) { Text(stringResource(R.string.ui_zkusit_znovu)) }
                    }
                }
            }
        } else if (bundle.entries.size >= 2) {
            val entries = bundle.entries
            val hasBodyComp = selectedTypes.any { isConvertibleBodyCompMetric(it) || it == MetricType.WEIGHT }
            val datesLabels = entries.firstOrNull()?.series?.dates?.map { it.toString().takeLast(5) }.orEmpty()

            // Hlavní přepínač měřítka a jednotek pro korelační porovnání
            FitColumns(Modifier.fillMaxWidth().padding(vertical = 4.dp), spacing = 8.dp) {
                FilterChip(
                    selected = !normalizeMultiChart,
                    onClick = {
                        normalizeMultiChart = false
                        bodyUnitMode = BodyUnitMode.KG
                    },
                    leadingIcon = { Icon(PulseIcons.UnitPhysical, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(tr("Skutečné hodnoty (${fmt.weightUnit()}, bpm)", "Actual values (${fmt.weightUnit()}, bpm)"), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.fillMaxWidth()
                )
                FilterChip(
                    selected = normalizeMultiChart,
                    onClick = {
                        normalizeMultiChart = true
                        bodyUnitMode = BodyUnitMode.PERCENT
                    },
                    leadingIcon = { Icon(PulseIcons.UnitPercent, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(stringResource(R.string.ui_relativni_0100), maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            // REŽIM VÍCE VYBRANÝCH METRIK NAJEDNOU (Korelační porovnání s fotografickým pozadím)
            val multiConverted = entries.map { entry ->
                entry to app.pulse4.ui.MultiMetricChart.convert(
                    type = entry.type,
                    dates = entry.series.dates,
                    values = entry.series.values,
                    normalize = normalizeMultiChart,
                    percentBody = bodyUnitMode == BodyUnitMode.PERCENT,
                    weightsByDate = bundle.weightsByDate,
                    refWeightKg = bundle.refWeightKg,
                    fmt = fmt,
                    nativeUnit = getMetricUiConfig(entry.type).unit,
                )
            }
            val multiSeries = multiConverted.map { (entry, conv) ->
                val c = getMetricUiConfig(entry.type)
                SeriesItem(
                    id = entry.type.name,
                    label = c.shortLabel,
                    color = seriesStyles[entry.type]?.color ?: c.color,
                    values = conv.values,
                    unit = conv.unit,
                )
            }
            val tooFewForRelative = multiConverted.filter { it.second.tooFewForRelative }.map { getMetricUiConfig(it.first.type).shortLabel }

            MultiSeriesLineChart(
                series = multiSeries,
                xLabels = datesLabels,
                artworkRes = heroArtworkRes,
                motifKind = heroMotifKind,
                title = if (normalizeMultiChart) {
                    tr("Porovnání změn (0–100 %)", "Changes compared (0–100 %)")
                } else {
                    tr("Porovnání vývoje (${metricsPeriodLabel(daysCount)})", "Trends compared (${metricsPeriodLabel(daysCount)})")
                },
                infoKey = if (normalizeMultiChart) ChartKey.METRICS_CORRELATION_NORMALIZED else ChartKey.METRICS_CORRELATION
            )
            if (tooFewForRelative.isNotEmpty()) {
                Text(
                    stringResource(R.string.ui2_relative_needs_two_points, tooFewForRelative.joinToString(", ")),
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFF94A3B8),
                    modifier = Modifier.padding(top = 4.dp),
                )
            }

            if (hasBodyComp) {
                Spacer(Modifier.height(8.dp))
                BodyCompositionStackedBar(
                    weightKg = bundle.refWeightKg,
                    muscleKg = bundle.latestMuscleKg,
                    fatPct = bundle.latestFatPct,
                    boneKg = bundle.latestBoneKg,
                    unitMode = bodyUnitMode,
                    onUnitModeChange = { mode ->
                        bodyUnitMode = mode
                        if (mode == BodyUnitMode.KG) normalizeMultiChart = false
                    }
                )

                Spacer(Modifier.height(8.dp))
                SegmentalBodyCompositionSection(
                    sl = sl,
                    initialModeFat = selectedTypes.contains(MetricType.BODY_FAT) && !selectedTypes.contains(MetricType.MUSCLE_MASS),
                    daysCount = daysCount,
                    externalUnitMode = bodyUnitMode,
                    onUnitModeChange = { mode ->
                        bodyUnitMode = mode
                        if (mode == BodyUnitMode.KG) normalizeMultiChart = false
                    }
                )
            }

            Spacer(Modifier.height(8.dp))
            SectionTitle(tr("Podrobné grafy (${entries.size})", "Detailed charts (${entries.size})"), icon = Icons.Outlined.FormatListBulleted)

            val wEntry = entries.firstOrNull { it.type == MetricType.WEIGHT }
            val mEntry = entries.firstOrNull { it.type == MetricType.MUSCLE_MASS }
            val fEntry = entries.firstOrNull { it.type == MetricType.BODY_FAT }
            // Bez rozboru svalů a tuku (běžná váha, Garmin, ruční zápis) se skládaný graf neukazuje (H1-07).
            val isBodyCompTriple = wEntry != null && mEntry != null && fEntry != null &&
                mEntry.series.hasData && fEntry.series.hasData

            if (isBodyCompTriple) {
                val fatKgValues = fEntry!!.series.dates.zip(fEntry.series.values).map { (d, f) ->
                    val w = bundle.weightsByDate[d.toString()] ?: bundle.refWeightKg
                    if (f != null && w != null) fmt.convertWeight(w * (f / 100.0)) else null
                }

                Card(
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(
                        1.dp,
                        Brush.horizontalGradient(
                            listOf(
                                MetricPalette.Weight.copy(alpha = 0.55f),
                                MetricPalette.Fat.copy(alpha = 0.35f)
                            )
                        )
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF070C15)),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_motif_body_silhouette,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.68f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    listOf(Color(0xCC060B14), Color(0xB3060B14), Color(0xE6050911))
                                )
                            )
                        }
                        Column(Modifier.padding(15.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(
                                    modifier = Modifier.weight(1f, fill = false),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(PulseIcons.BodyComposition, contentDescription = null, tint = MetricPalette.Weight, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text(stringResource(R.string.ui_vaha_svaly_a_tuk_v_case),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = MetricPalette.Weight,
                                        maxLines = 1
                                    )
                                }
                                Text(
                                    "${metricsPeriodLabel(daysCount)} · ${if (bodyUnitMode == BodyUnitMode.KG) fmt.weightUnit() else "%"}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFFCBD5E1)
                                )
                            }

                            FlowRow(
                                Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 4.dp),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Column {
                                    Text(stringResource(R.string.ui_celkova_vaha), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                    Text(bundle.refWeightKg?.let { fmt.weight(it) } ?: "—", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                }
                                Column {
                                    Text(stringResource(R.string.ui_svalova_hmota), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                    val lMuscle = bundle.latestMuscleKg
                                    val rw = bundle.refWeightKg
                                    val mTxt = if (lMuscle == null) "—"
                                    else if (bodyUnitMode == BodyUnitMode.KG || rw == null) fmt.weight(lMuscle)
                                    else "${fmt.number((lMuscle / rw) * 100.0, 1)} %"
                                    Text(mTxt, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = MetricPalette.Muscle)
                                }
                                Column {
                                    Text(stringResource(R.string.ui_telesny_tuk), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                    val lFat = bundle.latestFatPct
                                    val rw = bundle.refWeightKg
                                    val fTxt = if (lFat == null) "—"
                                    else if (bodyUnitMode == BodyUnitMode.KG && rw != null) {
                                        val fKg = rw * (lFat / 100.0)
                                        "${fmt.weight(fKg)} (${fmt.number(lFat, 1)} %)"
                                    } else {
                                        "${fmt.number(lFat, 1)} %"
                                    }
                                    Text(fTxt, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = MetricPalette.Fat)
                                }
                            }

                            Spacer(Modifier.height(6.dp))

                            WeightCompositionStackedAreaChart(
                                weightValues = wEntry!!.series.values.map { it?.let(fmt::convertWeight) },
                                muscleValues = mEntry!!.series.values.map { it?.let(fmt::convertWeight) },
                                fatValues = fatKgValues,
                                unit = fmt.weightUnit(),
                                xLabels = datesLabels
                            )

                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(top = 8.dp),
                                horizontalArrangement = Arrangement.End
                            ) {
                                Text(
                                    text = if (showSeparateCards) tr("Skrýt samostatné karty složek ▲", "Hide separate component cards ▲") else tr(
                                        "Zobrazit samostatné karty složek (váha, svaly, tuk) ▼",
                                        "Show separate component cards (weight, muscle, fat) ▼",
                                    ),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.SemiBold,
                                    color = Color(0xFF2DD4BF),
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(6.dp))
                                        .clickable { showSeparateCards = !showSeparateCards }
                                        .padding(horizontal = 8.dp, vertical = 4.dp)
                                )
                            }
                        }
                    }
                }
            }

            val filteredEntries = if (isBodyCompTriple && !showSeparateCards) {
                entries.filterNot { it.type in setOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BODY_FAT) }
            } else {
                entries
            }

            filteredEntries.forEach { entry ->
                val c = getMetricUiConfig(entry.type)
                val entryArt = getMetricArtworkRes(entry.type)
                val entryMotif = getMetricMotifKind(entry.type)
                val latestVal = entry.latestObs?.value
                val usual = entry.series.usual
                val isBodyComp = isConvertibleBodyCompMetric(entry.type) || entry.type == MetricType.WEIGHT
                val showKg = (!normalizeMultiChart || bodyUnitMode == BodyUnitMode.KG) && isBodyComp

                val rw = bundle.refWeightKg
                val formattedValueText = if (latestVal == null) {
                    "—"
                } else if (entry.type == MetricType.BODY_FAT) {
                    if (showKg && rw != null) {
                        val fatKg = rw * (latestVal / 100.0)
                        "${fmt.weight(fatKg)} (${fmt.number(latestVal, 1)} %)"
                    } else {
                        "${fmt.number(latestVal, 1)} %"
                    }
                } else if (entry.type == MetricType.BODY_WATER) {
                    if (showKg && rw != null) {
                        val waterKg = rw * (latestVal / 100.0)
                        "${fmt.weight(waterKg)} (${fmt.number(latestVal, 1)} %)"
                    } else {
                        "${fmt.number(latestVal, 1)} %"
                    }
                } else if (entry.type in setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS)) {
                    if (!showKg && rw != null) {
                        val pct = (latestVal / rw) * 100.0
                        "${fmt.number(pct, 1)} % (${fmt.weight(latestVal)})"
                    } else {
                        fmt.weight(latestVal)
                    }
                } else {
                    formatMetricValue(entry.type, latestVal)
                }

                val medianText = if (usual == null) {
                    tr("Sběr osobního pásma", "Collecting your personal range")
                } else if (entry.type == MetricType.BODY_FAT) {
                    if (showKg && rw != null) {
                        val medKg = rw * (usual.median / 100.0)
                        tr(
                            "Medián (${daysCount}d): ${fmt.weight(medKg)} (${fmt.number(usual.median, 1)} %)",
                            "Median (${daysCount}d): ${fmt.weight(medKg)} (${fmt.number(usual.median, 1)} %)",
                        )
                    } else {
                        tr("Medián (${daysCount}d): ${fmt.number(usual.median, 1)} %", "Median (${daysCount}d): ${fmt.number(usual.median, 1)} %")
                    }
                } else if (entry.type in setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS) && !showKg && rw != null) {
                    val medPct = (usual.median / rw) * 100.0
                    tr("Medián (${daysCount}d): ${fmt.number(medPct, 1)} %", "Median (${daysCount}d): ${fmt.number(medPct, 1)} %")
                } else {
                    tr("Medián (${daysCount}d): ${formatMetricValue(entry.type, usual.median)}", "Median (${daysCount}d): ${formatMetricValue(entry.type, usual.median)}")
                }

                val datesLabelsEntry = entry.series.dates.map { it.toString().takeLast(5) }
                val (chartValues, chartBand, chartUnit) = when (entry.type) {
                    MetricType.BODY_FAT -> {
                        if (showKg) {
                            val vals = entry.series.dates.zip(entry.series.values).map { (d, v) ->
                                val w = bundle.weightsByDate[d.toString()] ?: rw
                                if (v != null && w != null) fmt.convertWeight(w * (v / 100.0)) else null
                            }
                            val band = if (rw != null) usual?.let {
                                (fmt.convertWeight(rw * (it.low / 100.0)))..(fmt.convertWeight(rw * (it.high / 100.0)))
                            } else null
                            Triple(vals, band, if (rw != null) fmt.weightUnit() else "%")
                        } else {
                            Triple(entry.series.values, usual?.let { it.low..it.high }, "%")
                        }
                    }
                    MetricType.BODY_WATER -> {
                        if (showKg) {
                            val vals = entry.series.dates.zip(entry.series.values).map { (d, v) ->
                                val w = bundle.weightsByDate[d.toString()] ?: rw
                                if (v != null && w != null) fmt.convertWeight(w * (v / 100.0)) else null
                            }
                            val band = if (rw != null) usual?.let {
                                (fmt.convertWeight(rw * (it.low / 100.0)))..(fmt.convertWeight(rw * (it.high / 100.0)))
                            } else null
                            Triple(vals, band, if (rw != null) fmt.weightUnit() else "%")
                        } else {
                            Triple(entry.series.values, usual?.let { it.low..it.high }, "%")
                        }
                    }
                    MetricType.WEIGHT -> {
                        Triple(
                            entry.series.values.map { it?.let(fmt::convertWeight) },
                            usual?.let { fmt.convertWeight(it.low)..fmt.convertWeight(it.high) },
                            fmt.weightUnit()
                        )
                    }
                    MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS -> {
                        if (!showKg && rw != null) {
                            val vals = entry.series.values.map { v -> v?.let { (it / rw) * 100.0 } }
                            val band = usual?.let { ((it.low / rw) * 100.0)..((it.high / rw) * 100.0) }
                            Triple(vals, band, "%")
                        } else {
                            Triple(
                                entry.series.values.map { it?.let(fmt::convertWeight) },
                                usual?.let { fmt.convertWeight(it.low)..fmt.convertWeight(it.high) },
                                fmt.weightUnit()
                            )
                        }
                    }
                    MetricType.SLEEP_DURATION -> {
                        Triple(
                            entry.series.values.map { it?.div(3600.0) },
                            usual?.let { (it.low / 3600.0)..(it.high / 3600.0) },
                            "h"
                        )
                    }
                    else -> {
                        val scale = fmt.lengthScale(entry.type)
                        Triple(entry.series.values.map { it?.times(scale) }, usual?.let { it.low * scale..it.high * scale }, c.unit)
                    }
                }

                val finite = chartValues.filterNotNull()
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(
                        1.dp,
                        Brush.horizontalGradient(
                            listOf(c.color.copy(alpha = 0.55f), Color.White.copy(alpha = 0.14f))
                        )
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF070C15))
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = entryArt,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.76f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    listOf(Color(0xD9050912), Color(0xAA060B14), Color(0x44060B14))
                                )
                            )
                            drawMetricMotifIllustration(
                                motifKind = entryMotif,
                                primaryColor = c.color,
                                secondaryColor = Color.White,
                                alphaMultiplier = 0.75f
                            )
                        }
                        Column(Modifier.padding(15.dp)) {
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .background(c.color.copy(alpha = 0.20f), RoundedCornerShape(12.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(c.icon, contentDescription = null, tint = c.color, modifier = Modifier.size(20.dp))
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column(Modifier.weight(1f)) {
                                        Text(c.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(
                                            medianText,
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFCBD5E1),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(
                                        formattedValueText,
                                        style = MaterialTheme.typography.titleLarge.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = c.color,
                                        maxLines = 1,
                                        softWrap = false,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                    Spacer(Modifier.width(6.dp))
                                    MetricInfoIconButton(onClick = { multiInfoDialogType = entry.type })
                                }
                            }

                            if (finite.isNotEmpty()) {
                                Spacer(Modifier.height(8.dp))
                                LineChart(
                                    values = chartValues,
                                    band = chartBand,
                                    color = c.color,
                                    unit = chartUnit,
                                    xLabels = datesLabelsEntry,
                                    artworkRes = entryArt,
                                    motifKind = entryMotif,
                                    showInfo = false,
                                    embedded = true
                                )
                            }
                        }
                    }
                }
            }

            multiInfoDialogType?.let { t ->
                MetricInfoPopupDialog(type = t, cfg = getMetricUiConfig(t), onDismiss = { multiInfoDialogType = null })
            }
        } else {
            // =========================================================================
            // REŽIM JEDNÉ VYBRANÉ METRIKY (CHRONOGRAFICKÝ HERO DISPLEJ + HLUBOKÁ ANALÝZA)
            // =========================================================================
            var showInfoDialog by remember { mutableStateOf(false) }
            val single = bundle.entries.first()
            val type = single.type
            val isBodyComp = isConvertibleBodyCompMetric(type) || type == MetricType.WEIGHT
            val cfg = getMetricUiConfig(type)
            val singleArt = getMetricArtworkRes(type)
            val singleMotif = getMetricMotifKind(type)
            val series = single.series
            val latestObs = single.latestObs

            if (isConvertibleBodyCompMetric(type)) {
                BodyUnitChips(bodyUnitMode, fmt.weightUnit(), Modifier.padding(vertical = 4.dp)) { bodyUnitMode = it }
            }

            if (latestObs == null || (!series.hasData && !WatchWindows.isWindow(latestObs))) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp),
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, cfg.color.copy(alpha = 0.4f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF070C15))
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = singleArt,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.65f
                        )
                        Box(Modifier.matchParentSize().background(Color(0xCC050912)))
                        Column(Modifier.padding(18.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(36.dp)
                                        .background(cfg.color.copy(alpha = 0.20f), RoundedCornerShape(10.dp)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(cfg.icon, contentDescription = null, tint = cfg.color, modifier = Modifier.size(20.dp))
                                }
                                Spacer(Modifier.width(10.dp))
                                Text(cfg.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(stringResource(R.string.ui_pro_tuto_metriku_zatim_nejsou_v),
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                    }
                }
            } else {
                val latestValue = latestObs.value
                val usual = series.usual
                val rw = bundle.refWeightKg
                val latestFormatted = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        val fatKg = rw * (latestValue / 100.0)
                        "${fmt.weight(fatKg)} (${fmt.number(latestValue, 1)} %)"
                    } else {
                        "${fmt.number(latestValue, 1)} %"
                    }
                } else if (type in setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS) && bodyUnitMode == BodyUnitMode.PERCENT && rw != null) {
                    val pct = (latestValue / rw) * 100.0
                    "${fmt.number(pct, 1)} % (${fmt.weight(latestValue)})"
                } else {
                    formatMetricValue(type, latestValue)
                }

                val (statusText, statusColor) = metricStatusChip(rememberMetricStatus(sl, type, latestObs))

                val (deltaText, deltaColor) = if (usual != null && MetricStatuses.direction(type) != MetricDirection.CATEGORICAL) {
                    val diff = latestValue - usual.median
                    // Rozdíl je ve stejné jednotce jako hodnota nad ním (kg ↔ % váhy); rozdíl ztracený zaokrouhlením nemá barvu směru.
                    val bodyMode = app.pulse4.ui.MetricDelta.BodyMode(asShare = bodyUnitMode == BodyUnitMode.PERCENT, refWeightKg = rw)
                    val text = app.pulse4.ui.MetricDelta.vsMedian(type, diff, cfg.unit, fmt, bodyMode)
                    text to metricDeltaColor(type, if (app.pulse4.ui.MetricDelta.vanished(text)) 0.0 else diff)
                } else null to Color.Transparent

                val finite = series.values.filterNotNull()
                val minV = finite.minOrNull() ?: 0.0
                val maxV = finite.maxOrNull() ?: 100.0
                val gaugeProgress = remember(latestValue, minV, maxV) {
                    val span = (maxV - minV).takeIf { it > 1e-6 } ?: 1.0
                    ((latestValue - minV) / span).toFloat().coerceIn(0.12f, 1.0f)
                }

                val medianFormatted = if (usual != null) {
                    if (type == MetricType.BODY_FAT && bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        val medKg = rw * (usual.median / 100.0)
                        "${fmt.weight(medKg)} (${fmt.number(usual.median, 1)} %)"
                    } else if (type in setOf(MetricType.MUSCLE_MASS, MetricType.FAT_FREE_MASS, MetricType.BONE_MASS) && bodyUnitMode == BodyUnitMode.PERCENT && rw != null) {
                        "${fmt.number((usual.median / rw) * 100.0, 1)} %"
                    } else {
                        formatMetricValue(type, usual.median)
                    }
                } else "—"

                val minMaxFormatted = if (finite.isNotEmpty()) {
                    if (type == MetricType.BODY_FAT && bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        app.pulse4.ui.TextFit.range(fmt.weight(rw * (minV / 100.0)), fmt.weight(rw * (maxV / 100.0)))
                    } else {
                        app.pulse4.ui.TextFit.range(formatMetricValue(type, minV), formatMetricValue(type, maxV))
                    }
                } else "—"

                val usualFormatted = if (usual != null) {
                    if (type == MetricType.BODY_FAT && bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        app.pulse4.ui.TextFit.range(fmt.weight(rw * (usual.low / 100.0)), fmt.weight(rw * (usual.high / 100.0)))
                    } else {
                        app.pulse4.ui.TextFit.range(formatMetricValue(type, usual.low), formatMetricValue(type, usual.high))
                    }
                } else tr("Méně než 7 dní", "Fewer than 7 days")

                // AMBICIÓZNÍ FOTOGRAFICKÁ A CHRONOGRAFICKÁ KARTA METRIKY (2v1: Hero + 4 Statistické Dlaždice)
                Card(
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    shape = RoundedCornerShape(26.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B14)),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.linearGradient(
                            listOf(
                                cfg.color.copy(alpha = 0.65f),
                                Color.White.copy(alpha = 0.18f),
                                cfg.color.copy(alpha = 0.30f)
                            )
                        )
                    )
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        // Fotografické pozadí s vysokou viditelností
                        ArtworkImage(
                            res = singleArt,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.82f
                        )
                        // Sochařský závoj a procedurální kresba
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    colorStops = arrayOf(
                                        0.0f to Color(0xCC040811),
                                        0.45f to Color(0x80040811),
                                        1.0f to Color(0xE6040811)
                                    )
                                )
                            )
                            drawCircle(
                                brush = Brush.radialGradient(
                                    colors = listOf(
                                        cfg.color.copy(alpha = 0.28f),
                                        cfg.color.copy(alpha = 0.04f),
                                        Color.Transparent
                                    ),
                                    center = Offset(size.width * 0.80f, size.height * 0.30f),
                                    radius = size.width * 0.55f
                                ),
                                center = Offset(size.width * 0.80f, size.height * 0.30f),
                                radius = size.width * 0.55f
                            )
                            drawMetricMotifIllustration(
                                motifKind = singleMotif,
                                primaryColor = cfg.color,
                                secondaryColor = Color.White,
                                alphaMultiplier = 0.85f
                            )
                        }

                        Column(Modifier.padding(16.dp)) {
                            ContentWithActions(
                                Modifier.fillMaxWidth(),
                                actions = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text(
                                            text = statusText,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.Bold,
                                            color = statusColor,
                                            modifier = Modifier
                                                .background(Color(0xCC050912), RoundedCornerShape(12.dp))
                                                .padding(horizontal = 9.dp, vertical = 4.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        MetricInfoIconButton(onClick = { showInfoDialog = true })
                                    }
                                },
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(
                                        modifier = Modifier
                                            .size(38.dp)
                                            .background(cfg.color.copy(alpha = 0.22f), RoundedCornerShape(12.dp)),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Icon(cfg.icon, contentDescription = null, tint = cfg.color, modifier = Modifier.size(20.dp))
                                    }
                                    Spacer(Modifier.width(10.dp))
                                    Column {
                                        Text(cfg.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                        Text(app.pulse4.ui.MeasuredAt.label(latestObs, fmt), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                    }
                                }
                            }

                            Spacer(Modifier.height(16.dp))

                            // Hlavní hodnota + Chronografický 48-tick prstenec pozice v pásmu
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        text = latestFormatted,
                                        style = MaterialTheme.typography.displaySmall.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily,
                                            letterSpacing = (-1).sp
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    if (deltaText != null) {
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = deltaText,
                                            style = MaterialTheme.typography.labelMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = deltaColor,
                                            modifier = Modifier
                                                .background(Color(0xB3050912), RoundedCornerShape(8.dp))
                                                .padding(horizontal = 8.dp, vertical = 3.dp)
                                        )
                                    }
                                }

                                // Chronografický prstenec umístění v osobním rozpětí
                                Box(
                                    modifier = Modifier.size(84.dp),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Canvas(Modifier.fillMaxSize()) {
                                        val c = Offset(size.width / 2f, size.height / 2f)
                                        val r = size.minDimension / 2f - 6.dp.toPx()
                                        val tickCount = 36
                                        for (i in 0 until tickCount) {
                                            val angleDeg = i * (360f / tickCount) - 90f
                                            val rad = angleDeg * (Math.PI / 180.0)
                                            val isLit = (i.toFloat() / tickCount) <= gaugeProgress
                                            val inner = r - 4.dp.toPx()
                                            val outer = r + (if (i % 3 == 0) 2.dp.toPx() else 0.dp.toPx())
                                            drawLine(
                                                color = if (isLit) cfg.color.copy(alpha = 0.85f) else Color.White.copy(alpha = 0.16f),
                                                start = Offset(c.x + inner * kotlin.math.cos(rad).toFloat(), c.y + inner * kotlin.math.sin(rad).toFloat()),
                                                end = Offset(c.x + outer * kotlin.math.cos(rad).toFloat(), c.y + outer * kotlin.math.sin(rad).toFloat()),
                                                strokeWidth = if (i % 3 == 0) 2.dp.toPx() else 1.2.dp.toPx(),
                                                cap = StrokeCap.Round
                                            )
                                        }
                                        drawArc(
                                            brush = Brush.sweepGradient(
                                                listOf(cfg.color.copy(alpha = 0.3f), cfg.color, Color.White)
                                            ),
                                            startAngle = -90f,
                                            sweepAngle = 360f * gaugeProgress,
                                            useCenter = false,
                                            topLeft = Offset(c.x - (r - 8.dp.toPx()), c.y - (r - 8.dp.toPx())),
                                            size = androidx.compose.ui.geometry.Size((r - 8.dp.toPx()) * 2f, (r - 8.dp.toPx()) * 2f),
                                            style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round)
                                        )
                                    }
                                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                        Text(
                                            "${(gaugeProgress * 100).toInt()}%",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                            ),
                                            fontWeight = FontWeight.ExtraBold,
                                            color = Color.White
                                        )
                                        Text(stringResource(R.string.ui_pasmo),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFFCBD5E1),
                                            fontSize = 10.sp
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(14.dp))

                            // 4 Skleněné statistické dlaždice přímo uvnitř fotografické observatoře
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xB3050912))
                                        .padding(10.dp)
                                ) {
                                    StatBox(title = tr("Medián (${daysCount}d)", "Median (${daysCount}d)"), value = medianFormatted)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xB3050912))
                                        .padding(10.dp)
                                ) {
                                    StatBox(title = tr("Osobní pásmo P25–P75", "Personal range P25–P75"), value = usualFormatted)
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xB3050912))
                                        .padding(10.dp)
                                ) {
                                    StatBox(title = tr("Rozpětí Min – Max", "Range Min – Max"), value = minMaxFormatted)
                                }
                                Box(
                                    modifier = Modifier
                                        .weight(1f)
                                        .clip(RoundedCornerShape(14.dp))
                                        .background(Color(0xB3050912))
                                        .padding(10.dp)
                                ) {
                                    StatBox(title = tr("Počet měření (${daysCount}d)", "Measurements (${daysCount}d)"), value = pluralStringResource(R.plurals.ui2_records, finite.size, finite.size))
                                }
                            }
                        }
                    }
                }

                SectionTitle(tr(
                    "Historický průběh (${metricsPeriodLabel(daysCount)})",
                    "History (${metricsPeriodLabel(daysCount)})",
                ), icon = Icons.AutoMirrored.Outlined.ShowChart)
                val isWeightType = type in listOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BONE_MASS, MetricType.FAT_FREE_MASS)
                val chartValues = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG) {
                        series.dates.zip(series.values).map { (d, v) ->
                            val w = bundle.weightsByDate[d.toString()] ?: rw
                            if (v != null && w != null) fmt.convertWeight(w * (v / 100.0)) else null
                        }
                    } else {
                        series.values
                    }
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT && rw != null) {
                        series.values.map { it?.let { w -> (w / rw) * 100.0 } }
                    } else {
                        series.values.map { it?.let(fmt::convertWeight) }
                    }
                } else if (type == MetricType.SLEEP_DURATION) {
                    series.values.map { it?.div(3600.0) }
                } else series.values.map { it?.times(fmt.lengthScale(type)) }

                val chartBand = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG && rw != null) {
                        usual?.let { (fmt.convertWeight(rw * (it.low / 100.0)))..(fmt.convertWeight(rw * (it.high / 100.0))) }
                    } else {
                        usual?.let { it.low..it.high }
                    }
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT && rw != null) {
                        usual?.let { ((it.low / rw) * 100.0)..((it.high / rw) * 100.0) }
                    } else {
                        usual?.let { fmt.convertWeight(it.low)..fmt.convertWeight(it.high) }
                    }
                } else if (type == MetricType.SLEEP_DURATION) {
                    usual?.let { (it.low / 3600.0)..(it.high / 3600.0) }
                } else usual?.let { it.low * fmt.lengthScale(type)..it.high * fmt.lengthScale(type) }

                val chartUnit = if (type == MetricType.BODY_FAT) {
                    if (bodyUnitMode == BodyUnitMode.KG) fmt.weightUnit() else "%"
                } else if (isWeightType) {
                    if (bodyUnitMode == BodyUnitMode.PERCENT && type != MetricType.WEIGHT) "%" else fmt.weightUnit()
                } else if (type == MetricType.SLEEP_DURATION) "h" else cfg.unit

                LineChart(
                    values = chartValues,
                    band = chartBand,
                    color = cfg.color,
                    unit = chartUnit,
                    xLabels = series.dates.map { it.toString().takeLast(5) },
                    artworkRes = singleArt,
                    motifKind = singleMotif,
                    modifier = Modifier.padding(vertical = 4.dp)
                )

                if (isBodyComp) {
                    Spacer(Modifier.height(10.dp))
                    BodyCompositionStackedBar(
                        weightKg = bundle.refWeightKg,
                        muscleKg = bundle.latestMuscleKg,
                        fatPct = bundle.latestFatPct,
                        boneKg = bundle.latestBoneKg,
                        unitMode = bodyUnitMode,
                        onUnitModeChange = { bodyUnitMode = it }
                    )
                    Spacer(Modifier.height(10.dp))
                    SegmentalBodyCompositionSection(
                        sl = sl,
                        initialModeFat = (type == MetricType.BODY_FAT),
                        daysCount = daysCount,
                        externalUnitMode = bodyUnitMode,
                        onUnitModeChange = { bodyUnitMode = it }
                    )
                }

                Spacer(Modifier.height(10.dp))
                LazyMetricHistoryListCard(
                    sl = sl,
                    type = type,
                    usual = usual,
                    refWeightKg = bundle.refWeightKg,
                    weightsByDate = bundle.weightsByDate,
                    bodyUnitMode = bodyUnitMode
                )

                if (showInfoDialog) {
                    MetricInfoPopupDialog(type = type, cfg = cfg, onDismiss = { showInfoDialog = false })
                }
            }
        }
    }
}

fun Sport.czechName(): String = when (this) {
    Sport.RUNNING -> tr("Běh", "Running")
    Sport.CYCLING -> tr("Cyklistika", "Cycling")
    Sport.WALKING -> tr("Chůze", "Walking")
    Sport.HIKING -> tr("Turistika", "Hiking")
    Sport.SWIMMING -> tr("Plavání", "Swimming")
    Sport.STRENGTH -> tr("Silový trénink", "Strength training")
    Sport.OTHER -> tr("Ostatní aktivita", "Other activity")
}

fun Sport.icon(): String = ""

data class SportAtmosphere(
    @androidx.annotation.DrawableRes val artworkRes: Int,
    val primaryColor: Color,
    val secondaryColor: Color,
    val disciplineTag: String,
    val worldSubtitle: String
)

fun Sport.atmosphere(title: String = ""): SportAtmosphere {
    val lower = title.lowercase()
    return when (this) {
        Sport.RUNNING -> SportAtmosphere(
            artworkRes = R.drawable.img_motif_running_stride,
            primaryColor = Color(0xFFFF6B4A),
            secondaryColor = Color(0xFFF59E0B),
            disciplineTag = if ("trail" in lower || "les" in lower) tr("TRAIL BĚH", "TRAIL RUN") else if ("vtp" in lower || "interval" in lower || "tempo" in lower) tr("TEMPOVÝ BĚH", "TEMPO RUN") else tr("BĚH", "RUN"),
            worldSubtitle = tr("Krok, kadence a tepové zóny", "Stride, cadence and heart rate zones")
        )
        Sport.CYCLING -> SportAtmosphere(
            artworkRes = R.drawable.img_sport_cycling_hero,
            primaryColor = Color(0xFF00C3FF),
            secondaryColor = Color(0xFF2DD4BF),
            disciplineTag = if ("gravel" in lower) "GRAVEL" else if ("mtb" in lower || "horsk" in lower) "MTB" else tr("CYKLISTIKA", "CYCLING"),
            worldSubtitle = tr("Výkon ve wattech, kadence a rychlost", "Power in watts, cadence and speed")
        )
        Sport.WALKING -> SportAtmosphere(
            artworkRes = R.drawable.img_motif_steps_trail,
            primaryColor = Color(0xFF10B981),
            secondaryColor = Color(0xFF34D399),
            disciplineTag = tr("CHŮZE", "WALK"),
            worldSubtitle = tr("Tempo, krok a vytrvalost", "Pace, stride and endurance")
        )
        Sport.HIKING -> SportAtmosphere(
            artworkRes = R.drawable.img_alpine_trail_hero,
            primaryColor = Color(0xFF84CC16),
            secondaryColor = Color(0xFFFBBF24),
            disciplineTag = tr("HORSKÁ TURISTIKA", "MOUNTAIN HIKING"),
            worldSubtitle = tr("Výškový profil, stoupání a vytrvalost", "Elevation profile, ascent and endurance")
        )
        Sport.SWIMMING -> SportAtmosphere(
            artworkRes = R.drawable.img_sport_swimming_hero,
            primaryColor = Color(0xFF38BDF8),
            secondaryColor = Color(0xFF06B6D4),
            disciplineTag = if ("open" in lower || "jezer" in lower) tr("VOLNÁ VODA", "OPEN WATER") else tr("PLAVÁNÍ", "SWIMMING"),
            worldSubtitle = tr("Tempo, záběry a jejich účinnost", "Pace, strokes and their efficiency")
        )
        Sport.STRENGTH -> SportAtmosphere(
            artworkRes = R.drawable.img_sport_strength_hero,
            primaryColor = Color(0xFFF59E0B),
            secondaryColor = Color(0xFFF43F5E),
            disciplineTag = if ("hiit" in lower) tr("HIIT & KONDICE", "HIIT & FITNESS") else tr("SILOVÝ TRÉNINK", "STRENGTH TRAINING"),
            worldSubtitle = tr("Série, opakování a zvednutá váha", "Sets, reps and weight lifted")
        )
        Sport.OTHER -> SportAtmosphere(
            artworkRes = R.drawable.img_sport_tactical_hero,
            primaryColor = Color(0xFFA855F7),
            secondaryColor = Color(0xFF2DD4BF),
            disciplineTag = if ("taktic" in lower) tr("TAKTICKÁ AKCE", "TACTICAL ACTION") else "MULTISPORT",
            worldSubtitle = tr("Trasa v terénu a celková zátěž", "Route in terrain and total load")
        )
    }
}

fun androidx.compose.ui.graphics.drawscope.DrawScope.drawSportTelemetryOverlay(
    sport: Sport,
    primary: Color,
    secondary: Color
) {
    val w = size.width
    val h = size.height
    // Jemná horní a pravá světelná aura v barvě sportu
    drawCircle(
        brush = Brush.radialGradient(
            colors = listOf(primary.copy(alpha = 0.24f), secondary.copy(alpha = 0.08f), Color.Transparent),
            center = Offset(w * 0.84f, h * 0.28f),
            radius = w * 0.55f
        ),
        center = Offset(w * 0.84f, h * 0.28f),
        radius = w * 0.55f
    )

    when (sport) {
        Sport.RUNNING -> {
            // Rytmická křivka kadence a tempa v pravé horní části karty
            val path = Path()
            val pts = 28
            for (i in 0..pts) {
                val t = i.toFloat() / pts
                val x = w * (0.35f + t * 0.65f)
                val y = h * 0.34f - kotlin.math.sin(t * Math.PI * 3.5).toFloat() * (h * 0.11f) - t * (h * 0.08f)
                if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(
                path = path,
                brush = Brush.horizontalGradient(listOf(Color.Transparent, primary.copy(alpha = 0.42f), secondary.copy(alpha = 0.65f))),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            )
        }
        Sport.CYCLING -> {
            // Aerodynamické proudnice a wattové sloupce
            for (k in 0..2) {
                val path = Path()
                val yBase = h * (0.22f + k * 0.09f)
                path.moveTo(w * 0.40f, yBase + h * 0.08f)
                path.quadraticBezierTo(w * 0.70f, yBase - h * 0.06f, w, yBase)
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(listOf(Color.Transparent, primary.copy(alpha = 0.22f + k * 0.1f), secondary.copy(alpha = 0.50f))),
                    style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Sport.HIKING -> {
            // Vrstevnice horského hřebene
            for (layer in 0..2) {
                val path = Path()
                val base = h * (0.42f + layer * 0.07f)
                path.moveTo(w * 0.30f, base)
                path.lineTo(w * 0.52f, base - h * 0.14f)
                path.lineTo(w * 0.68f, base - h * 0.06f)
                path.lineTo(w * 0.86f, base - h * 0.20f)
                path.lineTo(w, base - h * 0.09f)
                drawPath(
                    path = path,
                    color = primary.copy(alpha = 0.38f - layer * 0.10f),
                    style = Stroke(width = 1.5.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Sport.SWIMMING -> {
            // Bioluminiscenční vodní vlny
            for (wave in 0..1) {
                val path = Path()
                val pts = 24
                for (i in 0..pts) {
                    val t = i.toFloat() / pts
                    val x = w * (0.30f + t * 0.70f)
                    val y = h * (0.28f + wave * 0.09f) + kotlin.math.sin(t * Math.PI * 4.0 + wave).toFloat() * (h * 0.05f)
                    if (i == 0) path.moveTo(x, y) else path.lineTo(x, y)
                }
                drawPath(
                    path = path,
                    brush = Brush.horizontalGradient(listOf(Color.Transparent, primary.copy(alpha = 0.45f), secondary.copy(alpha = 0.60f))),
                    style = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                )
            }
        }
        Sport.STRENGTH -> {
            // Izometrické sloupce silového objemu
            val heights = listOf(0.18f, 0.32f, 0.25f, 0.42f, 0.36f, 0.48f, 0.30f)
            heights.forEachIndexed { idx, ratio ->
                val x = w * (0.62f + idx * 0.05f)
                val barH = h * ratio
                drawLine(
                    brush = Brush.verticalGradient(listOf(primary.copy(alpha = 0.55f), secondary.copy(alpha = 0.10f))),
                    start = Offset(x, h * 0.48f - barH * 0.5f),
                    end = Offset(x, h * 0.48f + barH * 0.5f),
                    strokeWidth = 3.5.dp.toPx(),
                    cap = StrokeCap.Round
                )
            }
        }
        Sport.WALKING -> {
            // Plynulá lesní stezka
            val path = Path().apply {
                moveTo(w * 0.38f, h * 0.40f)
                cubicTo(w * 0.58f, h * 0.18f, w * 0.76f, h * 0.46f, w, h * 0.22f)
            }
            drawPath(
                path = path,
                brush = Brush.horizontalGradient(listOf(Color.Transparent, primary.copy(alpha = 0.45f), secondary.copy(alpha = 0.55f))),
                style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
            )
        }
        Sport.OTHER -> {
            // Taktický zaměřovací prstenec / azimut
            val c = Offset(w * 0.85f, h * 0.30f)
            drawCircle(
                color = primary.copy(alpha = 0.28f),
                radius = h * 0.22f,
                center = c,
                style = Stroke(width = 1.2.dp.toPx())
            )
            drawCircle(
                color = secondary.copy(alpha = 0.20f),
                radius = h * 0.12f,
                center = c,
                style = Stroke(width = 1.dp.toPx())
            )
        }
    }
}

fun Sport.badgeColor(): Color = when (this) {
    Sport.RUNNING -> Color(0xFFFF6B4A)
    Sport.CYCLING -> Color(0xFF00C3FF)
    Sport.WALKING -> Color(0xFF10B981)
    Sport.HIKING -> Color(0xFF84CC16)
    Sport.SWIMMING -> Color(0xFF38BDF8)
    Sport.STRENGTH -> Color(0xFFF59E0B)
    Sport.OTHER -> Color(0xFFA855F7)
}

/** Jednotný model položky v seznamu aktivit (vlastní i sdílené přes P2P). */
data class UnifiedActivityItem(
    val key: String, // "actId" pro vlastní, "shared:author:actId" pro sdílené
    val sport: Sport,
    val title: String,
    val locationName: String? = null,
    val ownerName: String,
    val isShared: Boolean,
    val startUtcMs: Long?,
    val localDate: String,
    val distanceM: Double?,
    val movingTimeS: Double?,
    val ascentM: Double?,
    val avgHeartRate: Int?,
    val maxHeartRate: Int?,
    val caloriesKcal: Double? = null,
    val aerobicTe: Double? = null,
    val anaerobicTe: Double? = null,
    val trainingLoad: Double? = null,
    val avgPowerW: Double? = null,
    val avgCadence: Double? = null,
    /** Pásmo, ve kterém aktivita proběhla; čas v seznamu se ukazuje v něm (H1-V09). */
    val zoneId: String? = null,
)

enum class ActivityDateFilter(private val labelText: Tr) {
    ALL(Tr("Vše", "All")),
    LAST_7D(Tr("7 dní", "7 days")),
    LAST_30D(Tr("30 dní", "30 days")),
    THIS_MONTH(Tr("Tento měsíc", "This month")),
    THIS_YEAR(Tr("Tento rok", "This year")),
    CUSTOM_DATE(Tr("Kalendář…", "Calendar…")),
    ;

    val label: String get() = labelText()
}

enum class SummaryPeriod(private val labelText: Tr) {
    WEEK(Tr("Týden", "Week")),
    MONTH(Tr("Měsíc", "Month")),
    YEAR(Tr("Rok", "Year")),
    ALL(Tr("Celkem", "Total")),
    ;

    val label: String get() = labelText()
}

@Composable
fun ActivitiesScreen(
    sl: ServiceLocator,
    onOpen: (String) -> Unit,
    onCompare: (List<String>) -> Unit = {},
) {
    val ctx = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var msg by remember { mutableStateOf<String?>(null) }
    var syncing by remember { mutableStateOf(false) }

    val initialActs = remember { ScreenMemoryCache.activitySummaries ?: emptyList() }
    val acts by remember(sl) { sl.db.activities().allSummaries() }.collectAsStateWithLifecycle(initialValue = initialActs)
    LaunchedEffect(acts) {
        ScreenMemoryCache.activitySummaries = acts
    }

    val sharedRows by remember(sl) { sl.db.inbox().objects("activity") }.collectAsStateWithLifecycle(initialValue = emptyList())
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(initialValue = emptyList())

    var sportsFilter by rememberSaveable(
        stateSaver = androidx.compose.runtime.saveable.Saver(
            save = { set -> set.map { it.name } },
            restore = { list -> list.mapNotNull { runCatchingCancellable { Sport.valueOf(it) }.getOrNull() }.toSet() }
        )
    ) { mutableStateOf(setOf<Sport>()) }
    var sourcesFilter by rememberSaveable(
        stateSaver = androidx.compose.runtime.saveable.Saver(
            save = { it.toList() },
            restore = { it.toSet() }
        )
    ) { mutableStateOf(setOf<String>()) } // empty / 2 items = ALL, "MINE", "SHARED"
    var dateFilter by rememberSaveable { mutableStateOf(ActivityDateFilter.ALL) }
    var customDate by rememberSaveable(
        stateSaver = androidx.compose.runtime.saveable.Saver(
            save = { it?.toString() ?: "" },
            restore = { s -> s.takeIf { it.isNotBlank() }?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } }
        )
    ) { mutableStateOf<LocalDate?>(null) }
    var summaryPeriod by rememberSaveable { mutableStateOf(SummaryPeriod.WEEK) }

    var sourceMenuExpanded by remember { mutableStateOf(false) }
    var sportMenuExpanded by remember { mutableStateOf(false) }
    var dateMenuExpanded by remember { mutableStateOf(false) }
    // Zaškrtnuté aktivity ke srovnání přežijí otevření detailu, návrat i otočení (H1-V10).
    var selectedForCompare by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(setOf<String>()) }

    // Pásmo z Nastavení jako stav: po jeho změně se „dnes“ i filtry přepočítají (H1-13).
    val today by rememberToday(sl)
    val showDatePicker = {
        val initial = customDate ?: today
        android.app.DatePickerDialog(
            ctx,
            { _, year, month, dayOfMonth ->
                customDate = LocalDate.of(year, month + 1, dayOfMonth)
                dateFilter = ActivityDateFilter.CUSTOM_DATE
            },
            initial.year,
            initial.monthValue - 1,
            initial.dayOfMonth
        ).show()
    }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            msg = withContext(Dispatchers.IO) {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readAtMost(app.pulse4.fit.FitImporter.MAX_BYTES) }
                    ?: return@withContext tr("Soubor nelze přečíst nebo je příliš velký", "The file cannot be read or is too large")
                when (val r = sl.importService.importFit(bytes, System.currentTimeMillis())) {
                    is FitImportResult.Imported -> tr("Soubor FIT byl úspěšně importován", "The FIT file was imported")
                    is FitImportResult.Rejected -> tr("Soubor odmítnut: ${r.reason}", "File rejected: ${r.reason}")
                }
            }
        }
    }

    val contactsMap = remember(contacts) { contacts.associate { it.identity to it.displayName } }
    val unifiedList by produceState<List<UnifiedActivityItem>>(
        initialValue = ScreenMemoryCache.unifiedActivities ?: emptyList(),
        acts,
        sharedRows,
        contactsMap
    ) {
        value = withContext(Dispatchers.Default) {
            val zoneCache = HashMap<String, ZoneId>()
            val defaultZone = ZoneId.systemDefault()
            val mine = filterTopLevelActivities(acts).map { row ->
                val sportEnum = runCatchingCancellable { Sport.valueOf(row.sport) }.getOrDefault(Sport.OTHER)
                val title = row.title?.takeIf { it.isNotBlank() } ?: sportEnum.czechName()
                val zone = row.zoneId?.let { zid ->
                    zoneCache.getOrPut(zid) {
                        runCatchingCancellable { ZoneId.of(zid) }.getOrDefault(defaultZone)
                    }
                } ?: defaultZone
                val localDateStr = java.time.Instant.ofEpochMilli(row.startUtcMs).atZone(zone).toLocalDate().toString()
                UnifiedActivityItem(
                    key = row.id,
                    sport = sportEnum,
                    title = title,
                    locationName = null,
                    ownerName = tr("Já", "Me"),
                    isShared = false,
                    startUtcMs = row.startUtcMs,
                    localDate = localDateStr,
                    distanceM = row.distanceM,
                    movingTimeS = row.effectiveMovingTimeS(),
                    ascentM = row.ascentM,
                    avgHeartRate = row.avgHeartRate,
                    maxHeartRate = row.maxHeartRate,
                    caloriesKcal = row.caloriesKcal,
                    aerobicTe = row.aerobicTe,
                    anaerobicTe = row.anaerobicTe,
                    trainingLoad = row.trainingLoad,
                    avgPowerW = row.avgPowerW,
                    avgCadence = row.avgCadence,
                    zoneId = row.zoneId,
                )
            }
            val shared = filterTopLevelReceivedActivities(sharedRows).mapNotNull { r ->
                val p = runCatchingCancellable { Wire.json.decodeFromString(ActivityProjection.serializer(), r.payload) }.getOrNull() ?: return@mapNotNull null
                if (isSharedMultisportLeg(r.objectId, p.activityId)) return@mapNotNull null
                val sp = runCatchingCancellable { Sport.valueOf(p.sport) }.getOrDefault(Sport.OTHER)
                val cName = contactsMap[r.author] ?: r.author.take(8)
                UnifiedActivityItem(
                    key = "shared:${r.author}:${r.objectId}",
                    sport = sp,
                    title = "${sp.czechName()} ($cName)",
                    ownerName = cName,
                    isShared = true,
                    startUtcMs = p.startUtcMs,
                    localDate = p.localDate,
                    distanceM = p.distanceM,
                    movingTimeS = p.movingTimeS?.takeIf { it > 0.0 } ?: p.totalTimeS,
                    ascentM = p.ascentM,
                    avgHeartRate = p.avgHeartRate,
                    maxHeartRate = null
                )
            }
            val viewerZone = runCatchingCancellable { ZoneId.of(sl.settings.zoneId) }.getOrDefault(defaultZone)
            sortActivitiesNewestFirst(mine + shared, viewerZone).also { ScreenMemoryCache.unifiedActivities = it }
        }
    }

    // Klíčem je i „dnes“: po půlnoci se filtry 7/30 dní, měsíc a rok posunou (H1-13).
    val filtered = remember(unifiedList, sportsFilter, sourcesFilter, dateFilter, customDate, today) {
        unifiedList.filter { item ->
            val matchSport = sportsFilter.isEmpty() || item.sport in sportsFilter
            val matchSource = when {
                sourcesFilter.isEmpty() || sourcesFilter.size == 2 -> true
                "MINE" in sourcesFilter -> !item.isShared
                "SHARED" in sourcesFilter -> item.isShared
                else -> true
            }
            val matchDate = activityDateMatches(dateFilter, item.localDate, today, customDate)
            matchSport && matchSource && matchDate
        }
    }

    // A5-6: Osobní souhrn (týden/měsíc/rok) sčítá jen vlastní aktivity, aby sdílené aktivity přátel
    // (které neobsahují kalorie) nezkreslovaly součty – s výjimkou explicitního filtru pouze na "SHARED".
    val summarySource = remember(filtered, sourcesFilter) {
        if (sourcesFilter == setOf("SHARED")) filtered else filtered.filter { !it.isShared }
    }

    val summaryActivities = remember(summarySource, summaryPeriod, today) {
        when (summaryPeriod) {
            SummaryPeriod.ALL -> summarySource
            SummaryPeriod.WEEK -> {
                val weekStart = today.minusDays(today.dayOfWeek.value.toLong() - 1)
                summarySource.filter { item ->
                    val d = runCatchingCancellable { LocalDate.parse(item.localDate) }.getOrNull()
                    d != null && !d.isBefore(weekStart) && !d.isAfter(today)
                }
            }
            SummaryPeriod.MONTH -> {
                summarySource.filter { item ->
                    val d = runCatchingCancellable { LocalDate.parse(item.localDate) }.getOrNull()
                    d != null && d.year == today.year && d.monthValue == today.monthValue
                }
            }
            SummaryPeriod.YEAR -> {
                summarySource.filter { item ->
                    val d = runCatchingCancellable { LocalDate.parse(item.localDate) }.getOrNull()
                    d != null && d.year == today.year
                }
            }
        }
    }

    val summaryStats = remember(summaryActivities) {
        var dist = 0.0
        var time = 0.0
        var asc = 0.0
        var cal = 0.0
        for (a in summaryActivities) {
            dist += a.distanceM ?: 0.0
            time += a.movingTimeS ?: 0.0
            asc += a.ascentM ?: 0.0
            cal += a.caloriesKcal ?: 0.0
        }
        ActivityAggregates(
            distM = dist,
            timeS = time,
            ascentM = asc,
            calories = cal,
            sportCounts = emptyMap(),
            myCount = 0,
            sharedCount = 0,
            availableSports = emptyList()
        )
    }

    val aggregates = remember(filtered, unifiedList) {
        val sportCounts = mutableMapOf<Sport, Int>()
        val sportOrder = mutableListOf<Sport>()
        var sharedCnt = 0
        for (item in unifiedList) {
            if (item.isShared) sharedCnt++
            val prev = sportCounts[item.sport] ?: 0
            if (prev == 0) sportOrder.add(item.sport)
            sportCounts[item.sport] = prev + 1
        }
        ActivityAggregates(
            distM = 0.0,
            timeS = 0.0,
            ascentM = 0.0,
            calories = 0.0,
            sportCounts = sportCounts,
            myCount = unifiedList.size - sharedCnt,
            sharedCount = sharedCnt,
            availableSports = sportOrder
        )
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        // Horní panel sjednocený s designem Dnešního Horizontu
        item(key = "header") {
            ContentWithActions(
                Modifier.fillMaxWidth(),
                actions = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF0E1B2C))
                                .border(BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.45f)), RoundedCornerShape(18.dp))
                                .clickable(enabled = !syncing) {
                                    scope.launch {
                                        syncing = true
                                        msg = null
                                        val count = withContext(Dispatchers.IO) { downloadActivities(sl) }
                                        msg = if (count == null) resources.getString(R.string.activities_no_source)
                                        else if (count > 0) ctx.resources.getQuantityString(R.plurals.ui2_activities_downloaded, count, count)
                                        else tr("Aktivity jsou aktuální.", "Activities are up to date.")
                                        syncing = false
                                    }
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Sync, contentDescription = tr("Načíst aktivity", "Load activities"), tint = Color(0xFF2DD4BF), modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(
                                    if (syncing) "…" else stringResource(R.string.activities_load),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                    ),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .height(36.dp)
                                .clip(RoundedCornerShape(18.dp))
                                .background(Color(0xFF0C1523))
                                .border(BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.45f)), RoundedCornerShape(18.dp))
                                .clickable { picker.launch(arrayOf("*/*")) }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.FolderOpen, contentDescription = "Import FIT", tint = Color(0xFF38BDF8), modifier = Modifier.size(15.dp))
                                Spacer(Modifier.width(5.dp))
                                Text(stringResource(R.string.ui_fit),
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                    ),
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                            }
                        }
                    }
                },
            ) {
                Column {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            Modifier
                                .size(7.dp)
                                .background(Color(0xFFF59E0B), CircleShape)
                        )
                        Text(
                            tr(
                                "MOJE:\u00A0${aggregates.myCount} · OD BLÍZKÝCH:\u00A0${aggregates.sharedCount}",
                                "MINE:\u00A0${aggregates.myCount} · FROM MY PEOPLE:\u00A0${aggregates.sharedCount}",
                            ),
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                            ),
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFFF59E0B),
                            letterSpacing = 1.0.sp,
                            fontSize = 10.sp
                        )
                    }
                    Text(stringResource(R.string.ui_aktivity_trasy),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
            }
            if (unifiedList.isNotEmpty()) ButtonNote(stringResource(R.string.note_activities_load))
        }

        msg?.let { m ->
            item(key = "msg") {
                Card(
                    Modifier.fillMaxWidth(),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer)
                ) {
                    Text(m, Modifier.padding(12.dp), style = MaterialTheme.typography.bodyMedium)
                }
            }
        }

        // Lišta porovnávání aktivit (Compare), když uživatel zaškrtne aktivity
        if (selectedForCompare.isNotEmpty()) {
            item(key = "compare_bar") {
                Card(
                    shape = RoundedCornerShape(16.dp),
                    border = BorderStroke(1.dp, Color(0xFF38BDF8)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2942)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(12.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text(
                                tr("Vybráno k porovnání: ${selectedForCompare.size}", "Selected for comparison: ${selectedForCompare.size}"),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color.White
                            )
                            Text(
                                if (selectedForCompare.size < 2) tr("Zaškrtněte ještě alespoň 1 aktivitu", "Tick at least 1 more activity")
                                else tr("Připraveno k porovnání metrik, křivek a tras", "Ready to compare metrics, curves and routes"),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF93C5FD)
                            )
                        }
                        Row {
                            TextButton(onClick = { selectedForCompare = emptySet() }) {
                                Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
                            }
                            Button(
                                enabled = selectedForCompare.size >= 2,
                                onClick = { onCompare(selectedForCompare.toList()) }
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(4.dp))
                                    Text(tr("Porovnat (${selectedForCompare.size})", "Compare (${selectedForCompare.size})"))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Hero Summary Card s dynamickou fotografickou scénou podle vybraného sportu a přepínátkem období
        item(key = "hero_summary") {
            val activeSingleSport = sportsFilter.singleOrNull()
            val heroAtmo = activeSingleSport?.atmosphere()
            val heroBgRes = heroAtmo?.artworkRes ?: R.drawable.img_alpine_trail_hero
            val heroPrimary = heroAtmo?.primaryColor ?: Color(0xFFF59E0B)
            val heroSecondary = heroAtmo?.secondaryColor ?: Color(0xFF38BDF8)

            Card(
                shape = RoundedCornerShape(26.dp),
                border = BorderStroke(
                    1.2.dp,
                    Brush.horizontalGradient(
                        listOf(
                            heroPrimary.copy(alpha = 0.65f),
                            heroSecondary.copy(alpha = 0.35f)
                        )
                    )
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(Modifier.fillMaxWidth()) {
                    ArtworkImage(
                        res = heroBgRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                        alpha = 0.84f
                    )
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.0f to Color(0x88050911),
                                0.45f to Color(0x99060B14),
                                1.0f to Color(0xEB050911)
                            )
                        )
                        drawSportTelemetryOverlay(
                            sport = activeSingleSport ?: Sport.HIKING,
                            primary = heroPrimary,
                            secondary = heroSecondary
                        )
                    }
                    Column(Modifier.padding(18.dp)) {
                        // Při větším písmu se volba období přesune pod nadpis, místo aby ho stlačila do úzkého sloupce.
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        Modifier
                                            .size(8.dp)
                                            .background(heroPrimary, CircleShape)
                                    )
                                    Text(
                                        heroAtmo?.disciplineTag ?: tr("PŘEHLED AKTIVIT", "ACTIVITY OVERVIEW"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = heroPrimary,
                                        letterSpacing = 1.1.sp,
                                        fontSize = 10.sp
                                    )
                                }
                                Spacer(Modifier.height(2.dp))
                                Text(
                                    app.pulse4.ui.CzechPlural.count(
                                        summaryActivities.size,
                                        "zaznamenaná aktivita", "zaznamenané aktivity", "zaznamenaných aktivit",
                                        "recorded activity", "recorded activities",
                                    ),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                            }
                            Row(
                                Modifier
                                    .background(Color(0xCC0A121E), RoundedCornerShape(12.dp))
                                    .border(BorderStroke(1.dp, Color.White.copy(alpha = 0.12f)), RoundedCornerShape(12.dp))
                                    .padding(3.dp),
                                horizontalArrangement = Arrangement.spacedBy(2.dp)
                            ) {
                                SummaryPeriod.entries.forEach { p ->
                                    val selected = summaryPeriod == p
                                    Box(
                                        modifier = Modifier
                                            .clip(RoundedCornerShape(9.dp))
                                            .background(if (selected) heroPrimary else Color.Transparent)
                                            .clickable { summaryPeriod = p }
                                            .padding(horizontal = 8.dp, vertical = 4.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            p.label,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                                            color = if (selected) Color(0xFF050911) else Color(0xFFE2E8F0)
                                        )
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(14.dp))
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xAA060B13),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            FitColumns(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                                Column {
                                    Text(
                                        fmt.km(summaryStats.distM),
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_vzdalenost), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                                Column {
                                    Text(
                                        fmt.duration(summaryStats.timeS),
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_cas_pohybu), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                                Column {
                                    Text(
                                        fmt.elevation(summaryStats.ascentM),
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFBBF24)
                                    )
                                    Text(stringResource(R.string.ui_prevyseni), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                                Column {
                                    Text(
                                        "${summaryStats.calories.toInt()} kcal",
                                        style = MaterialTheme.typography.titleMedium.copy(
                                            fontFamily = app.pulse4.android.ui.theme.JetBrainsMonoFamily
                                        ),
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFF2DD4BF)
                                    )
                                    Text(stringResource(R.string.ui_energie), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                                }
                            }
                        }
                        ActivityPeriodComparison(summarySource, unifiedList, summaryPeriod, today, wholeHistory = dateFilter == ActivityDateFilter.ALL)
                    }
                }
            }
        }

        // Fotografický pás "SPORTOVNÍ SVĚTY" (každý sport z Garmin API má vlastní scénu bez ikon!)
        if (aggregates.availableSports.isNotEmpty()) {
            item(key = "sport_worlds_strip") {
                Column(Modifier.fillMaxWidth()) {
                    FlowRow(
                        Modifier.fillMaxWidth().padding(bottom = 6.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(stringResource(R.string.ui_sportovni_svety_garmin_connect),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF94A3B8),
                            letterSpacing = 0.9.sp
                        )
                        if (sportsFilter.isNotEmpty()) {
                            Text(
                                tr("Zobrazit vše (${unifiedList.size})", "Show all (${unifiedList.size})"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF38BDF8),
                                modifier = Modifier.clickable { sportsFilter = emptySet() }
                            )
                        }
                    }
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        aggregates.availableSports.forEach { sp ->
                            val atmo = sp.atmosphere()
                            val cnt = aggregates.sportCounts[sp] ?: 0
                            val isSelected = sp in sportsFilter
                            Card(
                                shape = RoundedCornerShape(18.dp),
                                border = BorderStroke(
                                    if (isSelected) 1.6.dp else 1.dp,
                                    if (isSelected) {
                                        Brush.horizontalGradient(listOf(atmo.primaryColor, atmo.secondaryColor))
                                    } else {
                                        Brush.horizontalGradient(listOf(atmo.primaryColor.copy(alpha = 0.35f), Color(0xFF1E293B)))
                                    }
                                ),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
                                modifier = Modifier
                                    .width(136.dp)
                                    .height(72.dp)
                                    .clickable {
                                        sportsFilter = if (isSelected) sportsFilter - sp else sportsFilter + sp
                                    }
                            ) {
                                Box(Modifier.fillMaxSize()) {
                                    ArtworkImage(
                                        res = atmo.artworkRes,
                                        contentDescription = null,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.matchParentSize(),
                                        alpha = if (isSelected) 0.90f else 0.62f
                                    )
                                    Canvas(Modifier.matchParentSize()) {
                                        drawRect(
                                            brush = Brush.verticalGradient(
                                                listOf(
                                                    Color(0x55050911),
                                                    if (isSelected) atmo.primaryColor.copy(alpha = 0.28f) else Color(0xAA060B13),
                                                    Color(0xE6050911)
                                                )
                                            )
                                        )
                                    }
                                    Column(
                                        Modifier
                                            .fillMaxSize()
                                            .padding(horizontal = 10.dp, vertical = 8.dp),
                                        verticalArrangement = Arrangement.SpaceBetween
                                    ) {
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Box(
                                                Modifier
                                                    .size(7.dp)
                                                    .background(atmo.primaryColor, CircleShape)
                                            )
                                            Text(
                                                "$cnt×",
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = if (isSelected) Color.White else Color(0xFFCBD5E1),
                                                fontSize = 10.sp
                                            )
                                        }
                                        Text(
                                            sp.czechName(),
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = Color.White,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // Kompaktní filtry v moderních Dropdown Menu (Zdroj, Sport, Období — čistá typografie a barevné body bez sportovních ikonek)
        item(key = "filters") {
            Row(
                Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                // 1. ZDROJ (Vše / Moje / Sdílené)
                Box {
                    val isSourceFiltered = sourcesFilter.size == 1
                    FilterChip(
                        selected = isSourceFiltered,
                        onClick = { sourceMenuExpanded = true },
                        trailingIcon = {
                            Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        label = {
                            Text(
                                when {
                                    sourcesFilter == setOf("MINE") -> tr("Moje (${aggregates.myCount})", "Mine (${aggregates.myCount})")
                                    sourcesFilter == setOf("SHARED") -> tr("Sdílené se mnou (${aggregates.sharedCount})", "Shared with me (${aggregates.sharedCount})")
                                    else -> tr("Zdroj: Vše (${unifiedList.size})", "Source: All (${unifiedList.size})")
                                }
                            )
                        }
                    )
                    DropdownMenu(
                        expanded = sourceMenuExpanded,
                        onDismissRequest = { sourceMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(tr("Všechny zdroje (${unifiedList.size})", "All sources (${unifiedList.size})")) },
                            onClick = { sourcesFilter = emptySet(); sourceMenuExpanded = false }
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF232A3B)))
                        DropdownMenuItem(
                            text = { Text(tr("Moje aktivity (${aggregates.myCount})", "My activities (${aggregates.myCount})")) },
                            leadingIcon = {
                                Checkbox(
                                    checked = "MINE" in sourcesFilter,
                                    onCheckedChange = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            onClick = {
                                sourcesFilter = if ("MINE" in sourcesFilter) sourcesFilter - "MINE" else sourcesFilter + "MINE"
                            }
                        )
                        DropdownMenuItem(
                            text = { Text(tr("Sdílené se mnou (${aggregates.sharedCount})", "Shared with me (${aggregates.sharedCount})")) },
                            leadingIcon = {
                                Checkbox(
                                    checked = "SHARED" in sourcesFilter,
                                    onCheckedChange = null,
                                    modifier = Modifier.size(20.dp)
                                )
                            },
                            onClick = {
                                sourcesFilter = if ("SHARED" in sourcesFilter) sourcesFilter - "SHARED" else sourcesFilter + "SHARED"
                            }
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF232A3B)))
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_hotovo), color = Color(0xFF38BDF8)) },
                            onClick = { sourceMenuExpanded = false }
                        )
                    }
                }

                // 2. SPORT (s možností zaškrtnutí více sportů najednou — barevný bod místo ikony)
                Box {
                    val isSportFiltered = sportsFilter.isNotEmpty()
                    // Hodnota se čte jednou venku: ikona se překresluje dřív než čip a po zrušení filtru by first() shodilo aplikaci.
                    val onlySport = sportsFilter.singleOrNull()
                    FilterChip(
                        selected = isSportFiltered,
                        onClick = { sportMenuExpanded = true },
                        leadingIcon = onlySport?.let { sport ->
                            {
                                Box(
                                    Modifier
                                        .size(8.dp)
                                        .background(sport.badgeColor(), CircleShape)
                                )
                            }
                        },
                        trailingIcon = {
                            Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        label = {
                            Text(
                                when {
                                    sportsFilter.isEmpty() -> tr("Sport: Vše", "Sport: All")
                                    onlySport != null -> "${onlySport.czechName()} (${aggregates.sportCounts[onlySport] ?: 0})"
                                    else -> tr("Vybrané sporty (${sportsFilter.size})", "Selected sports (${sportsFilter.size})")
                                }
                            )
                        }
                    )
                    DropdownMenu(
                        expanded = sportMenuExpanded,
                        onDismissRequest = { sportMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(tr("Všechny sporty (${unifiedList.size})", "All sports (${unifiedList.size})")) },
                            onClick = { sportsFilter = emptySet(); sportMenuExpanded = false }
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF232A3B)))
                        aggregates.availableSports.forEach { s ->
                            val cnt = aggregates.sportCounts[s] ?: 0
                            val isChecked = s in sportsFilter
                            DropdownMenuItem(
                                text = {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Box(
                                            Modifier
                                                .size(9.dp)
                                                .background(s.badgeColor(), CircleShape)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("${s.czechName()} ($cnt)")
                                    }
                                },
                                leadingIcon = {
                                    Checkbox(
                                        checked = isChecked,
                                        onCheckedChange = null,
                                        modifier = Modifier.size(20.dp)
                                    )
                                },
                                onClick = {
                                    sportsFilter = if (isChecked) sportsFilter - s else sportsFilter + s
                                }
                            )
                        }
                        Box(Modifier.fillMaxWidth().height(1.dp).background(Color(0xFF232A3B)))
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_hotovo), color = Color(0xFF38BDF8)) },
                            onClick = { sportMenuExpanded = false }
                        )
                    }
                }

                // 3. DATUM / KALENDÁŘ
                Box {
                    val isCustom = dateFilter == ActivityDateFilter.CUSTOM_DATE && customDate != null
                    FilterChip(
                        selected = dateFilter != ActivityDateFilter.ALL,
                        onClick = { dateMenuExpanded = true },
                        trailingIcon = {
                            Icon(Icons.Outlined.ArrowDropDown, contentDescription = null, modifier = Modifier.size(18.dp))
                        },
                        label = {
                            Text(if (isCustom) customDate.toString() else tr("Období: ${dateFilter.label}", "Period: ${dateFilter.label}"))
                        }
                    )
                    DropdownMenu(
                        expanded = dateMenuExpanded,
                        onDismissRequest = { dateMenuExpanded = false }
                    ) {
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_cele_obdobi)) },
                            onClick = { dateFilter = ActivityDateFilter.ALL; dateMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_poslednich_7_dni)) },
                            onClick = { dateFilter = ActivityDateFilter.LAST_7D; dateMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_poslednich_30_dni)) },
                            onClick = { dateFilter = ActivityDateFilter.LAST_30D; dateMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_tento_mesic)) },
                            onClick = { dateFilter = ActivityDateFilter.THIS_MONTH; dateMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.ui_tento_rok)) },
                            onClick = { dateFilter = ActivityDateFilter.THIS_YEAR; dateMenuExpanded = false }
                        )
                        DropdownMenuItem(
                            text = { Text(if (customDate != null) tr("Den: $customDate", "Day: $customDate") else tr("Zvolit den v kalendáři…", "Pick a day in the calendar…")) },
                            onClick = {
                                dateMenuExpanded = false
                                showDatePicker()
                            }
                        )
                    }
                }

                if (sourcesFilter.size == 1 || sportsFilter.isNotEmpty() || dateFilter != ActivityDateFilter.ALL) {
                    TextButton(
                        onClick = {
                            sourcesFilter = emptySet()
                            sportsFilter = emptySet()
                            dateFilter = ActivityDateFilter.ALL
                            customDate = null
                        },
                        contentPadding = PaddingValues(horizontal = 8.dp)
                    ) {
                        Text(stringResource(R.string.ui_vymazat_filtry), style = MaterialTheme.typography.labelSmall, color = Color(0xFFFB7185))
                    }
                }
            }
        }

        if (filtered.isEmpty()) {
            item(key = "empty") {
                Card(
                    shape = RoundedCornerShape(18.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0B111C)),
                    border = BorderStroke(1.dp, Color(0xFF1E293B)),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 12.dp)
                ) {
                    Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.ui_zadne_aktivity_v_tomto_filtru), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        Spacer(Modifier.height(4.dp))
                        Text(stringResource(R.string.ui_kliknete_na_garmin_pro_stazeni_aktivit),
                            style = MaterialTheme.typography.bodySmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
            }
        } else {
            items(
                items = filtered,
                key = { it.key }
            ) { a ->
                ActivityCardItem(
                    a = a,
                    isChecked = a.key in selectedForCompare,
                    onToggleCompare = { checked ->
                        selectedForCompare = if (checked) {
                            if (selectedForCompare.size < 4) selectedForCompare + a.key else selectedForCompare
                        } else {
                            selectedForCompare - a.key
                        }
                    },
                    onClick = { onOpen(a.key) }
                )
            }
        }
    }
}

private data class ActivityAggregates(
    val distM: Double,
    val timeS: Double,
    val ascentM: Double,
    val calories: Double,
    val sportCounts: Map<Sport, Int>,
    val myCount: Int,
    val sharedCount: Int,
    val availableSports: List<Sport>
)

/**
 * Ambiciózní atmosférická karta aktivity bez ikonek:
 * Každý sport z Garmin Connect API má vlastní fotografickou scénu, procedurální telemetrickou vrstvu,
 * barevnou auru a sportovně specifický skleněný dok metrik.
 */
@Composable
internal fun ActivityCardItem(
    a: UnifiedActivityItem,
    isChecked: Boolean,
    onToggleCompare: (Boolean) -> Unit,
    onClick: () -> Unit
) {
    val atmo = a.sport.atmosphere(a.title)
    val dist = a.distanceM
    val paceSPerKm = if (dist != null && dist > 0 && a.movingTimeS != null) (a.movingTimeS / (dist / 1000.0)) else null
    val speedMps = if (dist != null && dist > 0 && a.movingTimeS != null && a.movingTimeS > 0) dist / a.movingTimeS else null

    Card(
        shape = RoundedCornerShape(24.dp),
        border = BorderStroke(
            width = if (isChecked) 1.8.dp else 1.2.dp,
            brush = if (isChecked) {
                Brush.horizontalGradient(listOf(Color(0xFF38BDF8), atmo.primaryColor))
            } else {
                Brush.horizontalGradient(
                    listOf(
                        atmo.primaryColor.copy(alpha = 0.62f),
                        atmo.secondaryColor.copy(alpha = 0.28f),
                        Color(0xFF1E293B).copy(alpha = 0.55f)
                    )
                )
            }
        ),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onClick() }
    ) {
        Box(Modifier.fillMaxWidth()) {
            // 1. Vlastní fotografická scéna daného sportu s vysokou viditelností
            ArtworkImage(
                res = atmo.artworkRes,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.78f
            )

            // 2. Atmosférický přechod + procedurální telemetrická kresba daného sportu
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color(0x99040810),
                        0.38f to Color(0xAA060B14),
                        0.72f to Color(0xD9050911),
                        1.0f to Color(0xF2050911)
                    )
                )
                drawSportTelemetryOverlay(
                    sport = a.sport,
                    primary = atmo.primaryColor,
                    secondary = atmo.secondaryColor
                )
            }

            // 3. Obsah karty (čistá typografie, barevné aury a skleněné kapsle — bez ikonek!)
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 14.dp)
            ) {
                // Horní řádek: disciplína z Garmin API + P2P odznak + čas + skleněné tlačítko Porovnat
                ContentWithActions(
                    Modifier.fillMaxWidth(),
                    actions = {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                fmt.timeOrDate(a.startUtcMs, a.zoneId, a.localDate),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFE2E8F0),
                                fontWeight = FontWeight.SemiBold
                            )
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(50),
                                color = if (isChecked) Color(0xFF38BDF8) else Color(0xAA0A1320),
                                border = BorderStroke(
                                    1.dp,
                                    if (isChecked) Color.White else Color.White.copy(alpha = 0.22f)
                                ),
                                modifier = Modifier.clickable { onToggleCompare(!isChecked) }
                            ) {
                                Text(
                                    text = if (isChecked) tr("✓ Porovnat", "✓ Compare") else tr("Porovnat", "Compare"),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    fontSize = 10.sp,
                                    color = if (isChecked) Color(0xFF050911) else Color(0xFFCBD5E1),
                                    modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp)
                                )
                            }
                        }
                    },
                ) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC060C16),
                            border = BorderStroke(1.dp, atmo.primaryColor.copy(alpha = 0.55f))
                        ) {
                            Row(
                                Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .background(atmo.primaryColor, CircleShape)
                                )
                                Text(
                                    atmo.disciplineTag,
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White,
                                    letterSpacing = 0.8.sp,
                                    fontSize = 10.sp
                                )
                            }
                        }

                        if (a.isShared) {
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(50),
                                color = Color(0xCC06281E),
                                border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.6f))
                            ) {
                                Text(
                                    tr("Od: ${a.ownerName}", "From: ${a.ownerName}"),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontSize = 10.sp,
                                    color = Color(0xFF34D399),
                                    fontWeight = FontWeight.ExtraBold,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                )
                            }
                        }
                    }
                }

                Spacer(Modifier.height(10.dp))

                // Hlavní titulek aktivity a podtitul sportovního světa
                Text(
                    a.title,
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color.White,
                    fontSize = 18.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    atmo.worldSubtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFCBD5E1),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(Modifier.height(12.dp))

                // Skleněný dok hlavních metrik přizpůsobený typu sportu z Garmin API
                androidx.compose.material3.Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = Color(0xB8060B13),
                    border = BorderStroke(
                        1.dp,
                        Brush.horizontalGradient(
                            listOf(
                                atmo.primaryColor.copy(alpha = 0.35f),
                                Color.White.copy(alpha = 0.08f)
                            )
                        )
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    FitColumns(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                        when (a.sport) {
                            Sport.STRENGTH -> {
                                Column {
                                    Text(
                                        a.movingTimeS?.let(fmt::duration) ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_cas_treninku), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.caloriesKcal?.let { "${it.toInt()} kcal" } ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = atmo.primaryColor
                                    )
                                    Text(stringResource(R.string.ui_kalorie), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.avgHeartRate?.let { "$it bpm" } ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFB7185)
                                    )
                                    Text(stringResource(R.string.ui_prum_tep), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.maxHeartRate?.let { "$it bpm" } ?: (a.trainingLoad?.let { "TL ${it.toInt()}" } ?: "—"),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFE2E8F0)
                                    )
                                    Text(if (a.maxHeartRate != null) tr("Max tep", "Max HR") else tr("Zátěž", "Load"), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                            Sport.CYCLING -> {
                                Column {
                                    Text(
                                        fmt.km(a.distanceM),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_vzdalenost_2), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.movingTimeS?.let(fmt::duration) ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_cas_jizdy), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        fmt.speed(speedMps),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = atmo.primaryColor
                                    )
                                    Text(stringResource(R.string.ui_rychlost), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.avgPowerW?.let { "${it.toInt()} W" } ?: (a.avgHeartRate?.let { "$it bpm" } ?: "—"),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = if (a.avgPowerW != null) Color(0xFF2DD4BF) else Color(0xFFFB7185)
                                    )
                                    Text(if (a.avgPowerW != null) tr("Výkon", "Power") else tr("Prům. tep", "Avg. HR"), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                            else -> {
                                Column {
                                    Text(
                                        fmt.km(a.distanceM),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_vzdalenost_2), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.movingTimeS?.let(fmt::duration) ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                    Text(stringResource(R.string.ui_cas_pohybu_2), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        fmt.pace(paceSPerKm),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = atmo.primaryColor
                                    )
                                    Text(stringResource(R.string.ui_tempo), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                                Column {
                                    Text(
                                        a.avgHeartRate?.let { "$it bpm" } ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFB7185)
                                    )
                                    Text(stringResource(R.string.ui_prum_tep), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }
                        }
                    }
                }

                // Spodní pás Garmin Firstbeat telemetrie (čisté typografické kapsle bez ikonek)
                if (a.ascentM != null || a.caloriesKcal != null || a.aerobicTe != null || a.avgPowerW != null || a.trainingLoad != null) {
                    Spacer(Modifier.height(8.dp))
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        a.ascentM?.takeIf { it >= 5.0 }?.let { asc ->
                            TelemetryPillBadge(
                                text = "+${fmt.elevation(asc)}",
                                color = Color(0xFFFBBF24)
                            )
                        }
                        a.caloriesKcal?.takeIf { a.sport != Sport.STRENGTH }?.let { kcal ->
                            TelemetryPillBadge(
                                text = "${kcal.toInt()} kcal",
                                color = Color(0xFFF59E0B)
                            )
                        }
                        a.aerobicTe?.let { ae ->
                            val an = a.anaerobicTe ?: 0.0
                            TelemetryPillBadge(
                                text = "TE ${fmt.number(ae, 1)} · ${fmt.number(an, 1)}",
                                color = Color(0xFF10B981)
                            )
                        }
                        a.avgPowerW?.takeIf { a.sport != Sport.CYCLING }?.let { pwr ->
                            TelemetryPillBadge(
                                text = "${pwr.toInt()} W",
                                color = Color(0xFF38BDF8)
                            )
                        }
                        a.trainingLoad?.let { tl ->
                            TelemetryPillBadge(
                                text = tr("Zátěž ${tl.toInt()}", "Load ${tl.toInt()}"),
                                color = Color(0xFFC084FC)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryPillBadge(text: String, color: Color) {
    androidx.compose.material3.Surface(
        shape = RoundedCornerShape(8.dp),
        color = color.copy(alpha = 0.14f),
        border = BorderStroke(0.8.dp, color.copy(alpha = 0.42f))
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = color,
            fontSize = 10.sp,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.5.dp)
        )
    }
}


/** Jednotka kanálu podle soustavy uživatele; hodnoty grafu převádí [app.pulse4.ui.ActivityChannelUnits.convert] (H1-14). */
private fun Channel.unitLabel(): String = app.pulse4.ui.ActivityChannelUnits.unit(this, fmt)

private fun Channel.color(): Color = when (this) {
    Channel.HEART_RATE -> Color(0xFFFF5252)
    Channel.SPEED -> Color(0xFF38BDF8)
    Channel.ELEVATION -> Color(0xFF10B981)
    Channel.CADENCE -> Color(0xFFA855F7)
    Channel.POWER -> Color(0xFFF59E0B)
    Channel.STRIDE_LENGTH -> Color(0xFF06B6D4)
    Channel.GROUND_CONTACT_TIME -> Color(0xFFEC4899)
    Channel.GROUND_CONTACT_BALANCE -> Color(0xFF8B5CF6)
    Channel.VERTICAL_OSCILLATION -> Color(0xFF14B8A6)
    Channel.VERTICAL_RATIO -> Color(0xFFF97316)
    Channel.STAMINA -> Color(0xFF0EA5E9)
    Channel.PERFORMANCE_CONDITION -> Color(0xFF10B981)
}

/**
 * Sjednocený model načtené aktivity pro Detail i Porovnání (Compare) – pokrývá vlastní i P2P sdílenou aktivitu!
 */
data class LoadedActivityDetail(
    val key: String,
    val sport: Sport,
    val title: String,
    val ownerName: String,
    val isShared: Boolean,
    val startUtcMs: Long?,
    val localDate: String,
    val totalTimeS: Double,
    val movingTimeS: Double,
    val distanceM: Double?,
    val ascentM: Double?,
    val avgHeartRate: Int?,
    val maxHeartRate: Int?,
    val track: List<TrackPoint>,
    val sharedProjection: ActivityProjection? = null,
    val domainActivity: Activity? = null,
    val relativeEffort: Int? = null,
    val bestEfforts: List<app.pulse4.analytics.BestEffort> = emptyList(),
    val gapPaceSPerKm: Double? = null,
    val gapFromDevice: Boolean = false,
    /** Zóny ze zařízení, nebo odhad z osobního maxima tepu (F-06); u sdílené aktivity `null`. */
    val hrZones: ResolvedHrZones? = null,
)

fun loadUnifiedActivity(sl: ServiceLocator, key: String): LoadedActivityDetail? {
    PLog.i("Pulse4") { "loadUnifiedActivity called for key=$key" }
    if (key.startsWith("shared:")) {
        val parts = key.split(":", limit = 3)
        if (parts.size < 3) return null
        val author = parts[1]
        val actId = parts[2]
        val row = sl.db.inbox().received(author, "activity", actId) ?: return null
        val p = runCatchingCancellable { Wire.json.decodeFromString(ActivityProjection.serializer(), row.payload) }.getOrNull() ?: return null
        val sp = runCatchingCancellable { Sport.valueOf(p.sport) }.getOrDefault(Sport.OTHER)
        val cName = sl.db.contacts().allNow().firstOrNull { it.identity == author }?.displayName ?: author.take(8)

        // Trasa se ze sdílených dat neskládá: každá řada grafu má vlastní časy a sdílená trasa žádné (F-05/H1-01).
        val hrPts = p.charts?.firstOrNull { it.name == "heartRate" }?.points.orEmpty()
        val sharedTrack = app.pulse4.ui.SharedActivityTrack.fromCharts(p.charts)

        val sharedHrZones = emptyList<Double>() // D1: Bez uživatelského max HR nepočítat zóny z max HR aktivity

        val eff = app.pulse4.analytics.RunningDynamicsModel.computeStravaRelativeEffort(
            hrZonesTimesS = sharedHrZones,
            totalTimeS = p.totalTimeS ?: p.movingTimeS ?: 0.0
        )
        // Nejlepší úseky a GAP jen ty, které spočítal a poslal vlastník z úplné trasy.
        val be = p.receivedBestEfforts()
        val gp = p.receivedGapPaceSPerKm()

        return LoadedActivityDetail(
            key = key,
            sport = sp,
            title = "${sp.czechName()} ($cName)",
            ownerName = cName,
            isShared = true,
            startUtcMs = p.startUtcMs,
            localDate = p.localDate,
            totalTimeS = p.totalTimeS?.takeIf { it > 0.0 } ?: p.movingTimeS ?: 0.0,
            movingTimeS = p.movingTimeS?.takeIf { it > 0.0 } ?: p.totalTimeS ?: 0.0,
            distanceM = p.distanceM,
            ascentM = p.ascentM,
            avgHeartRate = p.avgHeartRate,
            maxHeartRate = hrPts.maxOfOrNull { it.second.toInt() },
            track = sharedTrack,
            sharedProjection = p,
            relativeEffort = eff,
            bestEfforts = be,
            gapPaceSPerKm = gp,
            gapFromDevice = gp != null && p.gapFromDevice == true,
        )
    } else {
        val row = sl.db.activities().get(key)
        if (row == null) {
            PLog.w("Pulse4") { "loadUnifiedActivity: row not found for key=$key in activities table" }
            return null
        }
        val a = runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), row.json) }.getOrElse {
            PLog.e("Pulse4", it) { "loadUnifiedActivity: failed to decode Activity json for key=$key" }
            return null
        }
        var t = sl.db.activities().track(key)?.let {
            runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(TrackPoint.serializer()), it.json) }.getOrElse { err ->
                PLog.e("Pulse4", err) { "loadUnifiedActivity: failed to decode track json for key=$key" }
                null
            }
        }.orEmpty()
        if (t.isEmpty() && key.startsWith("garmin-") && sl.secrets.getString(app.pulse4.android.security.SecretStore.GARMIN_EXT_TOKENS) != null) {
            val fetched = runCatchingCancellable { sl.importService.ensureActivityTrack(key) }.getOrDefault(false)
            if (fetched) {
                t = sl.db.activities().track(key)?.let {
                    runCatchingCancellable { Wire.json.decodeFromString(ListSerializer(TrackPoint.serializer()), it.json) }.getOrNull()
                }.orEmpty()
            }
        }
        val enrichedLocal = app.pulse4.analytics.RunningDynamicsModel.enrichTrack(
            track = t,
            sport = a.sport,
            avgCadence = a.avgCadence,
            avgStrideLengthCm = a.avgStrideLengthCm,
            avgGroundContactTimeMs = a.avgGroundContactTimeMs,
            avgVerticalOscillationCm = a.avgVerticalOscillationCm,
            avgVerticalRatioPct = a.avgVerticalRatioPct,
            aerobicTE = a.aerobicTrainingEffect,
            anaerobicTE = a.anaerobicTrainingEffect,
            maxHr = null // D1: Nepředávat max HR aktivity jako max HR uživatele
        )

        val localDay = java.time.Instant.ofEpochMilli(a.startUtcMs).atZone(ZoneId.of(a.zoneId)).toLocalDate()
        // Zóny ze zařízení, jinak odhad z osobního maxima tepu (Nastavení nebo věk), nikdy z maxima aktivity (F-06).
        val zones = ActivityHrZones.resolve(a.hrZoneTimesS, enrichedLocal, sl.settings.hrMaxReference(localDay))
        val eff = app.pulse4.analytics.RunningDynamicsModel.computeStravaRelativeEffort(
            hrZonesTimesS = zones?.timesS.orEmpty(),
            totalTimeS = a.totalTimeS
        )
        val insights = app.pulse4.analytics.RunInsights.of(a.sport, enrichedLocal, a.avgGradeAdjustedSpeedMps)

        return LoadedActivityDetail(
            key = key,
            sport = a.sport,
            title = a.title?.takeIf { it.isNotBlank() } ?: a.sport.czechName(),
            ownerName = tr("Já", "Me"),
            isShared = false,
            startUtcMs = a.startUtcMs,
            localDate = localDay.toString(),
            totalTimeS = a.totalTimeS,
            movingTimeS = a.movingTimeS?.takeIf { it > 0.0 } ?: a.totalTimeS,
            distanceM = a.distanceM,
            ascentM = a.ascentM,
            avgHeartRate = a.avgHeartRate,
            maxHeartRate = a.maxHeartRate,
            track = enrichedLocal,
            domainActivity = a,
            relativeEffort = eff,
            bestEfforts = insights.bestEfforts,
            gapPaceSPerKm = insights.gapPaceSPerKm,
            gapFromDevice = insights.gapFromDevice,
            hrZones = zones,
        )
    }
}

internal fun formatTrainingEffectLabel(raw: String?): String = when (raw?.uppercase()) {
    "RECOVERY" -> tr("Regenerační přínos", "Recovery benefit")
    "AEROBIC_BASE" -> tr("Základní vytrvalost", "Base endurance")
    "TEMPO" -> tr("Zlepšení tempové vytrvalosti", "Improving tempo endurance")
    "LACTATE_THRESHOLD" -> tr("Delší výdrž v rychlém tempu", "Longer stamina at a fast pace")
    "VO2MAX" -> tr("Rozvoj VO2 Max", "Building VO2 Max")
    "ANAEROBIC_CAPACITY" -> tr("Rozvoj rychlosti a síly", "Building speed and power")
    "SPEED" -> tr("Rozvoj maximální rychlosti", "Building top speed")
    else -> raw?.replace('_', ' ') ?: tr("Celkový tréninkový efekt", "Overall training effect")
}

private fun formatSplitTypeLabel(raw: String): String = when (raw.uppercase()) {
    "RWD_RUN" -> tr("Běh (rozpoznáno hodinkami)", "Running (detected by the watch)")
    "RWD_WALK" -> tr("Chůze (rozpoznáno hodinkami)", "Walking (detected by the watch)")
    "RWD_STAND" -> tr("Stání / Pauza", "Standing / Pause")
    "INTERVAL_ACTIVE" -> tr("Aktivní interval", "Active interval")
    "INTERVAL_WARMUP" -> tr("Rozklusání / Zahřátí", "Warm-up")
    "INTERVAL_COOLDOWN" -> tr("Výklus / Zklidnění", "Cool-down")
    "INTERVAL_RECOVERY" -> tr("Odpočinkový meziklus", "Recovery interval")
    "INTERVAL_REST" -> tr("Pauza mezi intervaly", "Pause between intervals")
    else -> raw.replace('_', ' ')
}

/**
 * Komplexní detail aktivity ve stylu Garmin Connect:
 * - Interaktivní mapový podklad (MapLibre) s možností okamžitého přepnutí mapového providera
 * - Garmin Firstbeat Training Effect (Aerobní + Anaerobní gauge), Tréninková zátěž, Body Battery dopad, Intenzivní minuty
 * - Všechny Garmin grafy pod sebou (Srdeční tep, Tempo/Rychlost, Nadmořská výška, Kadence, Výkon) + režim detailní lupy
 * - Grafy Tepových zón (Z1–Z5) a Výkonových zón (Z1–Z5) s procenty a časy
 * - Graf a tabulka Mezičasů / Kol (Laps & Splits), Fáze pohybu (Běh/Chůze/Intervaly) a Nejrychlejší úseky (1 km, 1 míle, 5 km)
 * - Podrobné karty Běžecké dynamiky (Kadence, Délka kroku, Vertikální oscilace, GCT, Vertikální poměr), Výkonu, Převýšení a Kalorií/Hydratace
 */
@Composable
fun ActivityDetailScreen(sl: ServiceLocator, id: String, onBack: () -> Unit = {}) {
    val scope = rememberCoroutineScope()
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val mapProvider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val customStyleUrl by io(mapProvider) { sl.settings.mapStyleUrl }

    var edited by remember { mutableIntStateOf(0) }
    val loaded by io(Triple(id, units, edited)) {
        try {
            val res = loadUnifiedActivity(sl, id)
            PLog.i("Pulse4") { "ActivityDetailScreen: loaded $id, pts=${res?.track?.size}" }
            res
        } catch (e: Throwable) {
            PLog.e("Pulse4", e) { "ActivityDetailScreen: error loading $id" }
            null
        }
    }
    val childLegs by io(id to edited) {
        if (id.startsWith("shared:") || ImportService.isMultisportLegId(id)) emptyList()
        else sl.db.activities().allSummariesNow()
            .filter { ImportService.parentIdFromLegId(it.id) == id }
            .sortedBy { it.id.substringAfterLast("-s").toIntOrNull() ?: Int.MAX_VALUE }
    }
    var cursor by remember { mutableStateOf<Int?>(null) }
    var range by remember { mutableStateOf<IntRange?>(null) }
    var select by remember { mutableStateOf(false) }
    // Volby grafu a záložka detailu přežijí otočení displeje (H1-V10); kurzor a výběr úseku jsou dočasné.
    var channel by rememberSaveable { mutableStateOf(Channel.HEART_RATE) }
    var axis by rememberSaveable { mutableStateOf(Axis.TIME) }
    var movingOnly by rememberSaveable { mutableStateOf(true) }
    var showAllChartsStacked by rememberSaveable { mutableStateOf(true) }
    var detailSectionTab by rememberSaveable { mutableStateOf(0) } // 0 = Vše pod sebou, 1 = Grafy & Zóny, 2 = Mezičasy & Kola, 3 = Garmin Statistiky
    var activeInfoTopic by remember { mutableStateOf<TelemetryTopic?>(null) }

    val act = loaded
    if (act == null) {
        Column(
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(60.dp))
            CircularProgressIndicator()
            Spacer(Modifier.height(14.dp))
            Text(stringResource(R.string.ui_nacitani_detailu_aktivity), style = MaterialTheme.typography.bodyMedium)
        }
        return
    }

    val dom = act.domainActivity
    val track = act.track
    val view = remember(track) { ActivityView(track) }
    val chart = remember(view, channel, axis) { view.chart(channel, axis) }
    val route = remember(view, act.sharedProjection) {
        act.sharedProjection?.route?.map { it.lat to it.lon } ?: view.route()
    }
    val trackCursor = cursor?.let { chart.trackIndex.getOrNull(it) }?.let { view.nearestWithPosition(it) }
    val trackRange = if (chart.trackIndex.isNotEmpty()) range?.let { chart.trackRange(it) } else null
    val summary = view.summary(trackRange, movingOnly)

    val dist = if (range != null) summary.distanceM else (act.distanceM ?: summary.distanceM)
    val durationS = if (range != null && track.isNotEmpty()) summary.timeS else (if (movingOnly) act.movingTimeS else act.totalTimeS)
    val pace = if (range != null) summary.paceSPerKm else (if (dist != null && dist > 0) (durationS / (dist / 1000.0)) else null)
    // Sdílená aktivita: jen souhrn odesílatele, ze zředěných sdílených grafů se stoupání nepočítá.
    val climb = app.pulse4.ui.ActivityClimb.of(act.isShared, range != null, track.isNotEmpty(), summary.ascentM, summary.descentM, act.ascentM, dom?.descentM)
    val ascent = climb.ascentM
    val descent = climb.descentM

    val stravaEffort = act.relativeEffort
    val stravaBestEfforts = act.bestEfforts
    val gapPace = act.gapPaceSPerKm
    val realPace = if (act.distanceM != null && act.movingTimeS > 0.0) act.movingTimeS / (act.distanceM / 1000.0) else null

    val detailAtmo = act.sport.atmosphere(act.title)
    val speedMps = if (dist != null && dist > 0 && durationS > 0) dist / durationS else null
    val aeValHero = dom?.aerobicTrainingEffect ?: act.sharedProjection?.aerobicTrainingEffect
    val anValHero = dom?.anaerobicTrainingEffect ?: act.sharedProjection?.anaerobicTrainingEffect

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 12.dp)
    ) {
        // 1. IMERZIVNÍ SPORTOVNÍ HERO SCÉNA S INTEGROVANÝM SKLENĚNÝM DOKEM HLAVNÍ TELEMETRIE (BEZ IKONEK)
        Card(
            shape = RoundedCornerShape(28.dp),
            border = BorderStroke(
                1.4.dp,
                Brush.horizontalGradient(
                    listOf(
                        detailAtmo.primaryColor.copy(alpha = 0.78f),
                        detailAtmo.secondaryColor.copy(alpha = 0.42f),
                        Color(0xFF1E293B).copy(alpha = 0.6f)
                    )
                )
            ),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF050911)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = detailAtmo.artworkRes,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                    alpha = 0.84f
                )
                Canvas(Modifier.matchParentSize()) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            0.0f to Color(0x88040810),
                            0.38f to Color(0xAA060B14),
                            0.72f to Color(0xD9050911),
                            1.0f to Color(0xF5050911)
                        )
                    )
                    drawSportTelemetryOverlay(
                        sport = act.sport,
                        primary = detailAtmo.primaryColor,
                        secondary = detailAtmo.secondaryColor
                    )
                }
                Column(Modifier.padding(18.dp)) {
                    // Horní lišta: Návrat + Disciplína + P2P odznak
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC060C16),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                            modifier = Modifier.clickable { onBack() }
                        ) {
                            Text(stringResource(R.string.ui_zpet_na_aktivity),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 6.5.dp)
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(50),
                                color = Color(0xCC060C16),
                                border = BorderStroke(1.dp, detailAtmo.primaryColor.copy(alpha = 0.65f))
                            ) {
                                Row(
                                    Modifier.padding(horizontal = 11.dp, vertical = 5.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Box(
                                        Modifier
                                            .size(7.dp)
                                            .background(detailAtmo.primaryColor, CircleShape)
                                    )
                                    Text(
                                        detailAtmo.disciplineTag,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White,
                                        letterSpacing = 0.8.sp,
                                        fontSize = 10.sp
                                    )
                                }
                            }
                            if (act.isShared) {
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(50),
                                    color = Color(0xCC06281E),
                                    border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.6f))
                                ) {
                                    Text(
                                        tr("Od: ${act.ownerName}", "From: ${act.ownerName}"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFF34D399),
                                        fontSize = 10.sp,
                                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp)
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(16.dp))

                    // Titulek a kontextový podtitul
                    Text(
                        detailAtmo.worldSubtitle.uppercase(),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = detailAtmo.secondaryColor,
                        letterSpacing = 1.1.sp,
                        fontSize = 10.sp
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        act.title,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Black,
                        color = Color.White
                    )
                    Spacer(Modifier.height(3.dp))
                    Text(
                        buildString {
                            if (dom?.locationName != null) append("${dom.locationName} · ")
                            append("${fmt.timeOrDate(act.startUtcMs, act.domainActivity?.zoneId, act.localDate)} · ${act.ownerName}")
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = Color(0xFFCBD5E1)
                    )

                    Spacer(Modifier.height(16.dp))

                    // Integrovaný skleněný dok 6 klíčových ukazatelů přímo v Hero scéně
                    androidx.compose.material3.Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = Color(0xC8050A12),
                        border = BorderStroke(
                            1.dp,
                            Brush.horizontalGradient(
                                listOf(
                                    detailAtmo.primaryColor.copy(alpha = 0.45f),
                                    Color.White.copy(alpha = 0.10f)
                                )
                            )
                        ),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
                            if (range != null) {
                                FlowRow(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(bottom = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    itemVerticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(stringResource(R.string.ui_aktivni_vyrez_useku_na_grafu),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFF38BDF8),
                                        fontSize = 10.sp
                                    )
                                    Text(stringResource(R.string.ui_zrusit_vyrez),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFFFB7185),
                                        modifier = Modifier.clickable { range = null }
                                    )
                                }
                            }
                            // 1. řada hlavních metrik
                            FitColumns(Modifier.fillMaxWidth()) {
                                Column {
                                    Text(
                                        if (act.sport == Sport.STRENGTH && (dist == null || dist <= 0.0)) {
                                            dom?.steps?.let { "$it" } ?: "—"
                                        } else {
                                            fmt.km(dist)
                                        },
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Black,
                                        color = Color.White
                                    )
                                    Text(
                                        if (act.sport == Sport.STRENGTH && (dist == null || dist <= 0.0)) tr("Kroky / Opak.", "Steps / Reps") else tr("Vzdálenost", "Distance"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                                Column {
                                    Text(
                                        fmt.duration(durationS),
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Black,
                                        color = Color.White
                                    )
                                    Text(
                                        if (movingOnly) tr("Čas pohybu", "Moving time") else tr("Celkový čas", "Total time"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                                Column {
                                    val thirdValue = when (act.sport) {
                                        Sport.CYCLING -> speedMps?.let { fmt.speed(it) } ?: fmt.pace(pace)
                                        Sport.STRENGTH -> dom?.avgPowerW?.let { "${it.toInt()} W" } ?: (dom?.trainingLoad?.let { "TL ${it.toInt()}" } ?: "—")
                                        else -> fmt.pace(pace)
                                    }
                                    val thirdLabel = when (act.sport) {
                                        Sport.CYCLING -> tr("Prům. rychlost", "Avg. speed")
                                        Sport.STRENGTH -> if (dom?.avgPowerW != null) tr("Prům. výkon", "Avg. power") else tr("Zátěž", "Load")
                                        else -> tr("Prům. tempo", "Avg. pace")
                                    }
                                    Text(
                                        thirdValue,
                                        style = MaterialTheme.typography.titleLarge,
                                        fontWeight = FontWeight.Black,
                                        color = detailAtmo.primaryColor
                                    )
                                    Text(thirdLabel, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                }
                            }

                            Spacer(Modifier.height(10.dp))
                            Box(
                                Modifier
                                    .fillMaxWidth()
                                    .height(1.dp)
                                    .background(Color.White.copy(alpha = 0.07f))
                            )
                            Spacer(Modifier.height(10.dp))

                            // 2. řada hlavních metrik
                            FitColumns(Modifier.fillMaxWidth()) {
                                Column {
                                    Text(
                                        act.avgHeartRate?.let { "$it bpm" } ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFB7185)
                                    )
                                    Text(
                                        tr("Prům. tep (max ${act.maxHeartRate ?: "—"})", "Avg. HR (max ${act.maxHeartRate ?: "—"})"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                                Column {
                                    Text(
                                        app.pulse4.ui.ActivityClimb.up(ascent, fmt),
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFBBF24)
                                    )
                                    Text(
                                        tr("Stoupání (${app.pulse4.ui.ActivityClimb.down(descent, fmt)})", "Ascent (${app.pulse4.ui.ActivityClimb.down(descent, fmt)})"),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                                Column {
                                    Text(
                                        dom?.caloriesKcal?.let { "${it.toInt()} kcal" } ?: "—",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFF34D399)
                                    )
                                    Text(stringResource(R.string.ui_spalene_kalorie),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF94A3B8)
                                    )
                                }
                            }
                        }
                    }

                    // Spodní rychlé telemetrické kapsle v Hero kartě
                    if (aeValHero != null || dom?.trainingLoad != null || dom?.avgPowerW != null || (stravaEffort ?: 0) > 0) {
                        Spacer(Modifier.height(10.dp))
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            aeValHero?.let { ae ->
                                val an = anValHero ?: 0.0
                                TelemetryPillBadge(
                                    text = tr("Tréninkový efekt ${fmt.number(ae, 1)} / ${fmt.number(an, 1)}", "Training effect ${fmt.number(ae, 1)} / ${fmt.number(an, 1)}"),
                                    color = Color(0xFF34D399)
                                )
                            }
                            dom?.trainingLoad?.let { tl ->
                                TelemetryPillBadge(
                                    text = tr("Zátěž ${tl.toInt()}", "Load ${tl.toInt()}"),
                                    color = Color(0xFF38BDF8)
                                )
                            }
                            dom?.avgPowerW?.let { pwr ->
                                TelemetryPillBadge(
                                    text = tr("Výkon ${pwr.toInt()} W", "Power ${pwr.toInt()} W"),
                                    color = Color(0xFFFBBF24)
                                )
                            }
                            if (stravaEffort != null && stravaEffort > 0) {
                                TelemetryPillBadge(
                                    text = tr("Kardio úsilí $stravaEffort (odhad)", "Cardio effort $stravaEffort (estimate)"),
                                    color = Color(0xFFFB7185)
                                )
                            }
                            gapPace?.let { gp ->
                                TelemetryPillBadge(
                                    text = "GAP ${fmt.pace(gp)}",
                                    color = Color(0xFFC084FC)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (dom != null) {
            Spacer(Modifier.height(10.dp))
            // Vybraný úsek patří k předchozí podobě trasy.
            ActivityEditSection(sl, dom, track) { cursor = null; range = null; edited++ }
        }

        Spacer(Modifier.height(12.dp))

        // 2. SKLENĚNÁ NAVIGAČNÍ LIŠTA 4 TELEMETRICKÝCH SVĚTŮ DETAILU (BEZ IKONEK)
        Row(
            Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            listOf(
                0 to tr("Přehled a mapa", "Overview and map"),
                1 to tr("Grafy a zóny", "Charts and zones"),
                2 to tr("Technika a data", "Technique and data"),
                3 to tr("Mezičasy a kola", "Laps and splits")
            ).forEach { (idx, label) ->
                val isSelected = detailSectionTab == idx
                androidx.compose.material3.Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isSelected) Color(0xFF0D1829) else Color(0x99070C14),
                    border = BorderStroke(
                        if (isSelected) 1.4.dp else 1.dp,
                        if (isSelected) {
                            Brush.horizontalGradient(listOf(detailAtmo.primaryColor, detailAtmo.secondaryColor))
                        } else {
                            Brush.horizontalGradient(listOf(Color(0xFF1E293B), Color(0xFF0F172A)))
                        }
                    ),
                    modifier = Modifier.clickable { detailSectionTab = idx }
                ) {
                    Row(
                        Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(7.dp)
                    ) {
                        Box(
                            Modifier
                                .size(if (isSelected) 7.dp else 5.dp)
                                .background(
                                    if (isSelected) detailAtmo.primaryColor else Color(0xFF475569),
                                    CircleShape
                                )
                        )
                        Text(
                            label,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = if (isSelected) FontWeight.ExtraBold else FontWeight.SemiBold,
                            color = if (isSelected) Color.White else Color(0xFF94A3B8),
                            maxLines = 1
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // =========================================================================================
        // SEKCE 0: PŘEHLED & MAPA (Interaktivní GPS trasa + Firstbeat Analytics + Stamina + Milníky)
        // =========================================================================================
        if (detailSectionTab == 0) {
            // Mapa trasy ve skleněném obsidiánovém rámu s přepínačem mapových vrstev
            Card(
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(
                    1.2.dp,
                    Brush.horizontalGradient(
                        listOf(detailAtmo.primaryColor.copy(alpha = 0.48f), Color(0xFF1E293B))
                    )
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    val pts = route.filterNotNull()
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                Modifier
                                    .size(8.dp)
                                    .background(detailAtmo.primaryColor, CircleShape)
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.ui_gps_telemetrie_mapa_trasy),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = detailAtmo.secondaryColor,
                                letterSpacing = 0.8.sp
                            )
                        }
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC0A1220),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.1f))
                        ) {
                            Text(
                                if (pts.isNotEmpty()) tr(
                                    "${pts.size} GPS bodů · ${mapProvider.shortLabel}",
                                    "${pts.size} GPS points · ${mapProvider.shortLabel}",
                                ) else tr("Uvnitř / bez GPS", "Indoors / no GPS"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = if (pts.isNotEmpty()) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.5.dp)
                            )
                        }
                    }

                    MapSourceSwitch(sl, detailAtmo.primaryColor)

                    if (pts.size >= 2) {
                        val cursorCoord = trackCursor?.let { route.getOrNull(it) }
                        // Sdílená trasa nenese časy: výběr v grafu na ni nejde promítnout.
                        val highlightPts = trackRange?.takeIf { !act.isShared }?.let { rng ->
                            route.subList(rng.first.coerceIn(0, route.size), (rng.last + 1).coerceIn(0, route.size)).filterNotNull()
                        }.orEmpty()

                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(18.dp))
                                .border(1.dp, Color.White.copy(alpha = 0.1f), RoundedCornerShape(18.dp))
                        ) {
                            if (mapProvider != MapProvider.OFFLINE_CANVAS) {
                                MapLibreRoute(
                                    provider = mapProvider,
                                    customStyleUrl = customStyleUrl,
                                    route = pts,
                                    cursorCoord = cursorCoord,
                                    highlightSegment = highlightPts
                                )
                            } else {
                                RouteCanvas(route, cursor = trackCursor, range = trackRange?.takeIf { !act.isShared })
                            }
                        }
                        MapSourceNotice(sl, Modifier.padding(top = 10.dp))
                        OfflineMapCard(sl, pts, Modifier.padding(top = 10.dp))

                        Spacer(Modifier.height(8.dp))
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).background(Color(0xFF10B981), CircleShape))
                                    Spacer(Modifier.width(5.dp))
                                    Text(stringResource(R.string.ui_start_trasy),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFF34D399),
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).background(Color(0xFFFB7185), CircleShape))
                                    Spacer(Modifier.width(5.dp))
                                    Text(stringResource(R.string.ui_cil_trasy),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color(0xFFFB7185),
                                        fontWeight = FontWeight.Bold,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                    } else {
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xB8080F1C),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.07f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                Text(stringResource(R.string.ui_indoor_stacionarni_aktivita_bez_gps_krivky),
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Bold,
                                    color = Color.White
                                )
                                Spacer(Modifier.height(2.dp))
                                Text(stringResource(R.string.ui_veskera_fyziologicka_telemetrie_srdecni_tep_vykon),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))

            val legs = childLegs.orEmpty()
            if (legs.isNotEmpty()) {
                Card(
                    shape = RoundedCornerShape(22.dp),
                    border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.40f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF070D18)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            tr("ÚSEKY MULTISPORTU (${legs.size})", "MULTISPORT LEGS (${legs.size})"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF38BDF8),
                            letterSpacing = 0.8.sp
                        )
                        for (leg in legs) {
                            val legSport = runCatchingCancellable { Sport.valueOf(leg.sport) }.getOrDefault(Sport.OTHER)
                            val legTitle = leg.title?.takeIf { it.isNotBlank() } ?: legSport.czechName()
                            val legDetails = buildList {
                                leg.distanceM?.takeIf { it > 0 }?.let { add(fmt.km(it)) }
                                leg.effectiveMovingTimeS()?.takeIf { it > 0 }?.let { add(fmt.duration(it)) }
                                leg.avgHeartRate?.let { add("$it bpm") }
                                leg.ascentM?.takeIf { it > 0 }?.let { add("+${fmt.elevation(it)}") }
                            }.joinToString(" · ")
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(legTitle, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
                                if (legDetails.isNotBlank()) {
                                    Text(legDetails, style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Garmin Firstbeat Training Effect, Stamina, Kondice, Kardio úsilí, GAP a Best Efforts
            val aeVal = dom?.aerobicTrainingEffect ?: act.sharedProjection?.aerobicTrainingEffect
            val anVal = dom?.anaerobicTrainingEffect ?: act.sharedProjection?.anaerobicTrainingEffect
            val teLbl = dom?.trainingEffectLabel ?: act.sharedProjection?.trainingEffectLabel
            val aeMsg = dom?.aerobicTrainingEffectMessage
            val anMsg = dom?.anaerobicTrainingEffectMessage

            if (aeVal != null && anVal != null) {
                GarminTrainingEffectCard(
                    aerobic = aeVal,
                    anaerobic = anVal,
                    label = teLbl,
                    aerobicMsg = aeMsg,
                    anaerobicMsg = anMsg,
                    trainingLoad = dom?.trainingLoad,
                    bodyBatteryImpact = dom?.bodyBatteryImpact,
                    moderateMinutes = dom?.moderateIntensityMinutes,
                    vigorousMinutes = dom?.vigorousIntensityMinutes
                )
                Spacer(Modifier.height(12.dp))
            }

            val curStam = track.lastOrNull { it.staminaPct != null }?.staminaPct
            val potStam = track.lastOrNull { it.staminaPotentialPct != null }?.staminaPotentialPct
            if (curStam != null && potStam != null) {
                GarminStaminaCard(
                    currentStaminaPct = curStam,
                    potentialStaminaPct = potStam,
                    distanceM = act.distanceM,
                    durationS = act.totalTimeS
                )
                Spacer(Modifier.height(12.dp))
            }

            val perfCond = track.lastOrNull { it.performanceCondition != null }?.performanceCondition
            if (perfCond != null) {
                GarminPerformanceConditionCard(condition = perfCond)
                Spacer(Modifier.height(12.dp))
            }

            if (stravaEffort != null) {
                RelativeEffortCard(
                    score = stravaEffort,
                    hrZonesTimesS = act.hrZones?.timesS.orEmpty(),
                    totalTimeS = act.totalTimeS,
                    zonesEstimate = act.hrZones?.estimate,
                )
                Spacer(Modifier.height(12.dp))
            }

            if (gapPace != null) {
                GapCard(
                    realPaceSPerKm = realPace,
                    gapPaceSPerKm = gapPace,
                    ascentM = act.ascentM,
                    fromDevice = act.gapFromDevice,
                )
                Spacer(Modifier.height(12.dp))
            }

            if (stravaBestEfforts.isNotEmpty()) {
                BestEffortsCard(bestEfforts = stravaBestEfforts)
                Spacer(Modifier.height(12.dp))
            }

            // Atmosférické portály do hloubkových sekcí (bez ikonek)
            FitColumns(Modifier.fillMaxWidth(), spacing = 10.dp, rowSpacing = 10.dp, minColumnWidth = 130.dp) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { detailSectionTab = 1 },
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.5f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_motif_heart_pulse,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.55f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    listOf(Color(0xAA050911), Color(0xEE050911))
                                )
                            )
                        }
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(7.dp).background(Color(0xFF38BDF8), CircleShape))
                                Text(stringResource(R.string.ui_grafy_zony),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color(0xFF38BDF8),
                                    letterSpacing = 0.8.sp
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(stringResource(R.string.ui_krivky_z1z5),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(stringResource(R.string.ui_tep_tempo_vyska_kadence_vykon_a),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                    }
                }

                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { detailSectionTab = 2 },
                    shape = RoundedCornerShape(20.dp),
                    border = BorderStroke(1.dp, detailAtmo.primaryColor.copy(alpha = 0.5f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13))
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = detailAtmo.artworkRes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.55f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    listOf(Color(0xAA050911), Color(0xEE050911))
                                )
                            )
                        }
                        Column(Modifier.padding(14.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                Box(Modifier.size(7.dp).background(detailAtmo.primaryColor, CircleShape))
                                Text(stringResource(R.string.ui_biomechanika),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = detailAtmo.secondaryColor,
                                    letterSpacing = 0.8.sp
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(stringResource(R.string.ui_dynamika_data),
                                style = MaterialTheme.typography.titleSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                            Spacer(Modifier.height(2.dp))
                            Text(stringResource(R.string.ui_kadence_krok_gct_symetrie_l_p),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // =========================================================================================
        // SEKCE 1: GRAFY & ZÓNY (Synchronizované křivky v obsidiánových kartách + Spektrum Z1–Z5)
        // =========================================================================================
        if (detailSectionTab == 1) {
            val availableChannels = Channel.entries.filter { view.hasChannel(it) && it != Channel.GROUND_CONTACT_BALANCE }
            Card(
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(
                    1.2.dp,
                    Brush.horizontalGradient(listOf(detailAtmo.primaryColor.copy(alpha = 0.55f), Color(0xFF38BDF8).copy(alpha = 0.35f)))
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(Modifier.fillMaxWidth()) {
                    ArtworkImage(
                        res = detailAtmo.artworkRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                        alpha = 0.38f
                    )
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.0f to Color(0xCC050911),
                                1.0f to Color(0xF5050911)
                            )
                        )
                    }
                    Column(Modifier.padding(16.dp)) {
                        // Hlavička studia křivek + (i) + přepínač Osy X (Čas / Vzdálenost); FlowRow: na 320 dp se přepínač zalomí
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(8.dp).background(detailAtmo.primaryColor, CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    tr("GRAFY PRŮBĚHU (${availableChannels.size})", "CHARTS (${availableChannels.size})"),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = detailAtmo.secondaryColor,
                                    letterSpacing = 0.8.sp
                                )
                                if (availableChannels.isNotEmpty()) {
                                    ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.ACTIVITY_TELEMETRY_CURVES) })
                                }
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                listOf(
                                    Axis.TIME to tr("Podle času", "By time"),
                                    Axis.DISTANCE to tr("Podle vzdálenosti", "By distance")
                                ).forEach { (ax, lbl) ->
                                    val sel = axis == ax
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(50),
                                        color = if (sel) detailAtmo.primaryColor.copy(alpha = 0.22f) else Color(0xCC08101C),
                                        border = BorderStroke(1.dp, if (sel) detailAtmo.primaryColor else Color(0xFF1E293B)),
                                        modifier = Modifier.clickable { axis = ax; range = null }
                                    ) {
                                        Text(
                                            lbl,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (sel) FontWeight.ExtraBold else FontWeight.Medium,
                                            color = if (sel) Color.White else Color(0xFF94A3B8),
                                            fontSize = 10.sp,
                                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.5.dp)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(10.dp))

                        // Přepínač režimu: Všechny grafy pod sebou vs. Detailní lupa úseku
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            listOf(
                                true to tr("Všechny křivky pod sebou", "All curves stacked"),
                                false to tr("Přiblížit úsek", "Zoom into a section")
                            ).forEach { (mode, lbl) ->
                                val sel = showAllChartsStacked == mode
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(50),
                                    color = if (sel) Color(0xFF0E1D34) else Color(0x99070D17),
                                    border = BorderStroke(1.dp, if (sel) Color(0xFF38BDF8) else Color(0xFF1E293B)),
                                    modifier = Modifier
                                        .weight(1f)
                                        .clickable { showAllChartsStacked = mode }
                                ) {
                                    Box(
                                        Modifier.padding(vertical = 7.dp, horizontal = 10.dp),
                                        contentAlignment = Alignment.Center
                                    ) {
                                        Text(
                                            lbl,
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = if (sel) FontWeight.ExtraBold else FontWeight.Medium,
                                            color = if (sel) Color.White else Color(0xFF94A3B8)
                                        )
                                    }
                                }
                            }
                        }

                        Spacer(Modifier.height(12.dp))

                        if (availableChannels.isEmpty()) {
                            Text(stringResource(R.string.ui_pro_tento_zaznam_nejsou_k_dispozici),
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF94A3B8),
                                modifier = Modifier.padding(vertical = 6.dp)
                            )
                        } else if (showAllChartsStacked) {
                            // Vykreslit VŠECHNY dostupné Garmin grafy pod sebou v samostatných skleněných kartách
                            availableChannels.forEach { ch ->
                                val chChart = remember(view, ch, axis) { view.chart(ch, axis, buckets = 160) }
                                val chartStats: String? = remember(chChart, ch) {
                                    val finite = chChart.values.filterNotNull().filter { it.isFinite() }
                                    if (finite.isEmpty()) null
                                    else {
                                        val avgVal = finite.average()
                                        val maxVal = finite.max()
                                        val minVal = finite.min()
                                        when (ch) {
                                            Channel.HEART_RATE -> tr(
                                                "Průměr ${fmt.number(avgVal, 0)} bpm · Max ${fmt.number(maxVal, 0)} bpm",
                                                "Average ${fmt.number(avgVal, 0)} bpm · Max ${fmt.number(maxVal, 0)} bpm",
                                            )
                                            Channel.SPEED -> {
                                                val avgPace = if (avgVal > 0.2) 1000.0 / avgVal else null
                                                tr("Prům. ${fmt.pace(avgPace)} · Max ${fmt.speed(maxVal)}", "Avg. ${fmt.pace(avgPace)} · Max ${fmt.speed(maxVal)}")
                                            }
                                            Channel.ELEVATION -> "Min ${fmt.elevation(minVal)} · Max ${fmt.elevation(maxVal)}"
                                            Channel.CADENCE -> tr(
                                                "Průměr ${fmt.number(avgVal, 0)} spm · Max ${fmt.number(maxVal, 0)} spm",
                                                "Average ${fmt.number(avgVal, 0)} spm · Max ${fmt.number(maxVal, 0)} spm",
                                            )
                                            Channel.POWER -> tr(
                                                "Průměr ${fmt.number(avgVal, 0)} W · Max ${fmt.number(maxVal, 0)} W",
                                                "Average ${fmt.number(avgVal, 0)} W · Max ${fmt.number(maxVal, 0)} W",
                                            )
                                            Channel.STRIDE_LENGTH -> tr(
                                                "Průměr ${fmt.stride(avgVal)} · Max ${fmt.stride(maxVal)}",
                                                "Average ${fmt.stride(avgVal)} · Max ${fmt.stride(maxVal)}",
                                            )
                                            Channel.GROUND_CONTACT_TIME -> tr(
                                                "Průměr ${fmt.number(avgVal, 0)} ms · Min ${fmt.number(minVal, 0)} ms",
                                                "Average ${fmt.number(avgVal, 0)} ms · Min ${fmt.number(minVal, 0)} ms",
                                            )
                                            Channel.GROUND_CONTACT_BALANCE -> tr(
                                                "Průměr ${fmt.number(avgVal, 1)} % L / ${fmt.number(100.0 - avgVal, 1)} % P",
                                                "Average ${fmt.number(avgVal, 1)} % L / ${fmt.number(100.0 - avgVal, 1)} % R",
                                            )
                                            Channel.VERTICAL_OSCILLATION -> tr(
                                                "Průměr ${fmt.number(avgVal, 1)} cm · Max ${fmt.number(maxVal, 1)} cm",
                                                "Average ${fmt.number(avgVal, 1)} cm · Max ${fmt.number(maxVal, 1)} cm",
                                            )
                                            Channel.VERTICAL_RATIO -> tr(
                                                "Průměr ${fmt.number(avgVal, 1)} % · Min ${fmt.number(minVal, 1)} %",
                                                "Average ${fmt.number(avgVal, 1)} % · Min ${fmt.number(minVal, 1)} %",
                                            )
                                            Channel.STAMINA -> tr(
                                                "Konec ${fmt.number(finite.last(), 0)} % · Min ${fmt.number(minVal, 0)} %",
                                                "End ${fmt.number(finite.last(), 0)} % · Min ${fmt.number(minVal, 0)} %",
                                            )
                                            Channel.PERFORMANCE_CONDITION -> tr(
                                                "Start ${fmt.number(finite.first(), 0)} · Konec ${fmt.number(finite.last(), 0)}",
                                                "Start ${fmt.number(finite.first(), 0)} · End ${fmt.number(finite.last(), 0)}",
                                            )
                                        }
                                    }
                                }
                                if (chartStats != null) {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = Color(0xCC070D18),
                                        border = BorderStroke(1.dp, ch.color().copy(alpha = 0.32f)),
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .padding(vertical = 5.dp)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            FlowRow(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                itemVerticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically) {
                                                    Box(
                                                        Modifier
                                                            .size(8.dp)
                                                            .background(ch.color(), CircleShape)
                                                    )
                                                    Spacer(Modifier.width(7.dp))
                                                    Text(
                                                        ch.label(),
                                                        style = MaterialTheme.typography.titleSmall,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        color = Color.White
                                                    )
                                                    ch.toTelemetryTopic()?.let { topic ->
                                                        Spacer(Modifier.width(6.dp))
                                                        InfoBadgeButton(onClick = { activeInfoTopic = topic })
                                                    }
                                                }
                                                androidx.compose.material3.Surface(
                                                    shape = RoundedCornerShape(50),
                                                    color = ch.color().copy(alpha = 0.14f),
                                                    border = BorderStroke(0.8.dp, ch.color().copy(alpha = 0.4f))
                                                ) {
                                                    Text(
                                                        chartStats,
                                                        style = MaterialTheme.typography.labelSmall,
                                                        color = ch.color(),
                                                        fontWeight = FontWeight.Bold,
                                                        fontSize = 10.sp,
                                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp)
                                                    )
                                                }
                                            }
                                            Spacer(Modifier.height(6.dp))
                                            val secVals = remember(chChart, track, ch) {
                                                if (ch == Channel.STAMINA) {
                                                    chChart.trackIndex.map { ti -> track.getOrNull(ti)?.staminaPotentialPct }
                                                } else null
                                            }
                                            // Převod jednotek jen při změně dat nebo soustavy, ne při každém pohybu kurzoru.
                                            val chUnits = fmt
                                            val chValues = remember(ch, chChart, chUnits) { app.pulse4.ui.ActivityChannelUnits.convert(ch, chChart.values, chUnits) }
                                            LineChart(
                                                values = chValues,
                                                cursor = cursor,
                                                color = ch.color(),
                                                isScatter = ch.isScatter(),
                                                unit = ch.unitLabel(),
                                                channel = ch,
                                                secondaryValues = secVals,
                                                secondaryLabel = if (ch == Channel.STAMINA) tr("Potenciální", "Potential") else "",
                                                showInfo = false, // the channel header has its own (i) + the card-level chart (i)
                                                embedded = true,
                                                onCursor = { cursor = it }
                                            )
                                        }
                                    }
                                }
                            }

                            cursor?.let { c ->
                                chart.trackIndex.getOrNull(c)?.let { ti ->
                                    Spacer(Modifier.height(8.dp))
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xE60A1322),
                                        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.55f)),
                                        modifier = Modifier.fillMaxWidth()
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            FlowRow(
                                                Modifier.fillMaxWidth(),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                itemVerticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                    Box(Modifier.size(7.dp).background(Color(0xFF38BDF8), CircleShape))
                                                    Text(stringResource(R.string.ui_synchronizovany_odecet_bodu_na_krivkach),
                                                        style = MaterialTheme.typography.labelSmall,
                                                        fontWeight = FontWeight.ExtraBold,
                                                        color = Color(0xFF38BDF8)
                                                    )
                                                }
                                                Text(stringResource(R.string.ui_zavrit),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    color = Color(0xFF94A3B8),
                                                    modifier = Modifier.clickable { cursor = null }
                                                )
                                            }
                                            Spacer(Modifier.height(6.dp))
                                            view.point(ti, fmt).forEach { (k, v) -> LabeledRow(k, v) }
                                        }
                                    }
                                }
                            }
                        } else {
                            // Režim jednoho grafu s označováním úseku
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                FlowRow(
                                    Modifier.weight(1f),
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    availableChannels.forEach { c ->
                                        val isSel = channel == c
                                        androidx.compose.material3.Surface(
                                            shape = RoundedCornerShape(50),
                                            color = if (isSel) c.color().copy(alpha = 0.22f) else Color(0xCC08101C),
                                            border = BorderStroke(1.dp, if (isSel) c.color() else Color(0xFF1E293B)),
                                            modifier = Modifier.clickable { channel = c }
                                        ) {
                                            Row(
                                                Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(5.dp)
                                            ) {
                                                Box(Modifier.size(6.dp).background(c.color(), CircleShape))
                                                Text(
                                                    c.label(),
                                                    style = MaterialTheme.typography.labelSmall,
                                                    fontWeight = if (isSel) FontWeight.ExtraBold else FontWeight.Medium,
                                                    color = if (isSel) Color.White else Color(0xFF94A3B8)
                                                )
                                            }
                                        }
                                    }
                                }
                                channel.toTelemetryTopic()?.let { topic ->
                                    InfoBadgeButton(onClick = { activeInfoTopic = topic }, modifier = Modifier.padding(start = 6.dp))
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            val secValsSingle = remember(chart, track) {
                                if (channel == Channel.STAMINA) {
                                    chart.trackIndex.map { ti -> track.getOrNull(ti)?.staminaPotentialPct }
                                } else null
                            }
                            // Převod jednotek jen při změně dat nebo soustavy, ne při každém pohybu kurzoru.
                            val chartUnits = fmt
                            val chartValues = remember(channel, chart, chartUnits) { app.pulse4.ui.ActivityChannelUnits.convert(channel, chart.values, chartUnits) }
                            LineChart(
                                chartValues,
                                cursor = cursor,
                                range = range,
                                selectMode = select,
                                color = channel.color(),
                                isScatter = channel.isScatter(),
                                unit = channel.unitLabel(),
                                channel = channel,
                                secondaryValues = secValsSingle,
                                secondaryLabel = if (channel == Channel.STAMINA) tr("Potenciální", "Potential") else "",
                                showInfo = false, // the channel header has its own (i) + the card-level chart (i)
                                embedded = true,
                                onCursor = { cursor = it },
                                onRange = { range = it }
                            )
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.ui_oznacit_usek_tazenim), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                                    Switch(select, { select = it; if (!it) range = null }, Modifier.padding(start = 6.dp))
                                }
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.ui_jen_pohybovy_cas), style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
                                    Switch(movingOnly, { movingOnly = it }, Modifier.padding(start = 6.dp))
                                }
                            }
                            if (range != null) {
                                Spacer(Modifier.height(8.dp))
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xE60A1322),
                                    border = BorderStroke(1.dp, channel.color().copy(alpha = 0.55f)),
                                    modifier = Modifier.fillMaxWidth()
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(stringResource(R.string.ui_souhrn_oznaceneho_useku),
                                            style = MaterialTheme.typography.labelSmall,
                                            fontWeight = FontWeight.ExtraBold,
                                            color = channel.color()
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        LabeledRow(tr("Čas úseku", "Section time"), fmt.duration(summary.timeS))
                                        LabeledRow(tr("Vzdálenost úseku", "Section distance"), fmt.km(summary.distanceM))
                                        LabeledRow(tr("Tempo úseku", "Section pace"), fmt.pace(summary.paceSPerKm))
                                        LabeledRow(tr("Převýšení", "Elevation change"), "${app.pulse4.ui.ActivityClimb.up(ascent, fmt)} / ${app.pulse4.ui.ActivityClimb.down(descent, fmt)}")
                                    }
                                }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            // 5. SPEKTRUM TEPOVÝCH ZÓN (Z1–Z5) A VÝKONOVÝCH ZÓN (Z1–Z5) S ATMOSFÉRICKÝM POZADÍM
            val hrZones = act.hrZones?.timesS.orEmpty()
            val hrZonesEstimate = act.hrZones?.estimate

            if (hrZones.size == 5 && hrZones.sum() > 0.0) {
                val totalZ = hrZones.sum().coerceAtLeast(1.0)
                val zoneConfigs = listOf(
                    Triple(tr("Zóna 5 · Maximum (>90 %)", "Zone 5 · Maximum (>90 %)"), hrZones[4], Color(0xFFEF4444)),
                    Triple(tr("Zóna 4 · Práh (80–90 %)", "Zone 4 · Threshold (80–90 %)"), hrZones[3], Color(0xFFF97316)),
                    Triple(tr("Zóna 3 · Aerobní (70–80 %)", "Zone 3 · Aerobic (70–80 %)"), hrZones[2], Color(0xFF10B981)),
                    Triple(tr("Zóna 2 · Vytrvalost (60–70 %)", "Zone 2 · Endurance (60–70 %)"), hrZones[1], Color(0xFF38BDF8)),
                    Triple(tr("Zóna 1 · Regenerace (50–60 %)", "Zone 1 · Recovery (50–60 %)"), hrZones[0], Color(0xFF94A3B8))
                )
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFFFB7185).copy(alpha = 0.55f), Color(0xFFF97316).copy(alpha = 0.4f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_motif_heart_pulse,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.55f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF2050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(9.dp).background(Color(0xFFFB7185), CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(if (hrZonesEstimate == null) R.string.ui_spektrum_tepovych_zon_garmin_z1z5 else R.string.misc_hrzones_estimated_title),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFB7185),
                                        letterSpacing = 0.8.sp
                                    )
                                }
                                InfoBadgeButton(onClick = { activeInfoTopic = TelemetryTopic.HR_ZONES })
                            }
                            if (hrZonesEstimate != null) HrZonesEstimateNote(hrZonesEstimate)

                            Spacer(Modifier.height(12.dp))

                            // Složená spektrální lišta Z1–Z5 (vizuální poměr všech zón najednou)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .height(12.dp)
                                    .clip(RoundedCornerShape(6.dp))
                                    .background(Color(0xFF0F172A))
                            ) {
                                zoneConfigs.reversed().forEach { (_, zSec, zColor) ->
                                    val wFrac = (zSec / totalZ).toFloat().coerceAtLeast(0.01f)
                                    if (zSec > 0.0) {
                                        Box(
                                            Modifier
                                                .weight(wFrac)
                                                .height(12.dp)
                                                .background(zColor)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(12.dp))

                            zoneConfigs.forEach { (zTitle, zSec, zColor) ->
                                val pct = (zSec / totalZ).toFloat().coerceIn(0f, 1f)
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xB8060C16),
                                    border = BorderStroke(1.dp, zColor.copy(alpha = if (pct > 0.15f) 0.38f else 0.15f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            itemVerticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Box(Modifier.size(7.dp).background(zColor, CircleShape))
                                                Text(zTitle, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White)
                                            }
                                            Text(
                                                "${fmt.duration(zSec)} · ${(pct * 100).toInt()} %",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = zColor,
                                                fontWeight = FontWeight.ExtraBold
                                            )
                                        }
                                        Spacer(Modifier.height(5.dp))
                                        LinearProgressIndicator(
                                            progress = { pct },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                            color = zColor,
                                            trackColor = Color(0xFF1E293B)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Výkonové zóny (pokud jsou k dispozici)
            val pwrZones = dom?.powerZoneTimesS.orEmpty()
            if (pwrZones.size == 5 && pwrZones.sum() > 0.0) {
                val totalP = pwrZones.sum().coerceAtLeast(1.0)
                val pwrConfigs = listOf(
                    Triple(tr("Zóna 5 · Anaerobní výkon", "Zone 5 · Anaerobic power"), pwrZones[4], Color(0xFFEC4899)),
                    Triple(tr("Zóna 4 · Prahový výkon (FTP)", "Zone 4 · Threshold power (FTP)"), pwrZones[3], Color(0xFFF59E0B)),
                    Triple(tr("Zóna 3 · Tempový výkon", "Zone 3 · Tempo power"), pwrZones[2], Color(0xFF10B981)),
                    Triple(tr("Zóna 2 · Vytrvalostní výkon", "Zone 2 · Endurance power"), pwrZones[1], Color(0xFF38BDF8)),
                    Triple(tr("Zóna 1 · Aktivní regenerace", "Zone 1 · Active recovery"), pwrZones[0], Color(0xFF94A3B8))
                )
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFFF59E0B).copy(alpha = 0.55f), Color(0xFFEC4899).copy(alpha = 0.4f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_sport_cycling_hero,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.50f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF2050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(9.dp).background(Color(0xFFF59E0B), CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.ui_spektrum_vykonovych_zon_watty_z1z5),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFBBF24),
                                        letterSpacing = 0.8.sp
                                    )
                                }
                                InfoBadgeButton(onClick = { activeInfoTopic = TelemetryTopic.POWER_ZONES })
                            }
                            Spacer(Modifier.height(12.dp))
                            pwrConfigs.forEach { (zTitle, zSec, zColor) ->
                                val pct = (zSec / totalP).toFloat().coerceIn(0f, 1f)
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xB8060C16),
                                    border = BorderStroke(1.dp, zColor.copy(alpha = if (pct > 0.15f) 0.38f else 0.15f)),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween
                                        ) {
                                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                                Box(Modifier.size(7.dp).background(zColor, CircleShape))
                                                Text(zTitle, style = MaterialTheme.typography.bodySmall, fontWeight = FontWeight.Bold, color = Color.White)
                                            }
                                            Text(
                                                "${fmt.duration(zSec)} · ${(pct * 100).toInt()} %",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = zColor,
                                                fontWeight = FontWeight.ExtraBold
                                            )
                                        }
                                        Spacer(Modifier.height(5.dp))
                                        LinearProgressIndicator(
                                            progress = { pct },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(6.dp)
                                                .clip(RoundedCornerShape(3.dp)),
                                            color = zColor,
                                            trackColor = Color(0xFF1E293B)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // =========================================================================================
        // SEKCE 3: MEZIČASY & KOLA (Rekordní úseky + Telemetrická matice kol + Fáze pohybu)
        // =========================================================================================
        if (detailSectionTab == 3) {
            // Nejrychlejší úseky (Best Splits z Garminu)
            if (dom?.fastestSplit1kS != null || dom?.fastestSplit1miS != null || dom?.fastestSplit5kS != null) {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFFF59E0B).copy(alpha = 0.6f), detailAtmo.primaryColor.copy(alpha = 0.4f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = detailAtmo.artworkRes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.55f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF2050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(9.dp).background(Color(0xFFF59E0B), CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.ui_garmin_best_splits_nejrychlejsi_useky),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFFBBF24),
                                        letterSpacing = 0.8.sp
                                    )
                                }
                                InfoBadgeButton(onClick = { activeInfoTopic = TelemetryTopic.BEST_EFFORTS })
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                dom.fastestSplit1kS?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_t_1_km_rekord), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = Color(0xFFFBBF24), fontSize = 10.sp)
                                            Spacer(Modifier.height(4.dp))
                                            Text(fmt.duration(it), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                                dom.fastestSplit1miS?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_t_1_mile_rekord), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = Color(0xFF38BDF8), fontSize = 10.sp)
                                            Spacer(Modifier.height(4.dp))
                                            Text(fmt.duration(it), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                                dom.fastestSplit5kS?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFF10B981).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_t_5_km_rekord), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.ExtraBold, color = Color(0xFF34D399), fontSize = 10.sp)
                                            Spacer(Modifier.height(4.dp))
                                            Text(fmt.duration(it), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Tabulka a graf Kol / Mezičasů (Laps) v atmosférické kartě
            val laps = dom?.laps.orEmpty()
            if (laps.isNotEmpty()) {
                val maxSpeedInLaps = laps.mapNotNull { it.avgSpeedMps }.maxOrNull()?.coerceAtLeast(0.5) ?: 4.0
                val fastestLapIdx = laps.maxByOrNull { it.avgSpeedMps ?: 0.0 }?.index

                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(detailAtmo.primaryColor.copy(alpha = 0.55f), Color(0xFF1E293B)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = detailAtmo.artworkRes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.38f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xCC050911),
                                    1.0f to Color(0xF5050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(9.dp).background(detailAtmo.primaryColor, CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        tr("MEZIČASY A KOLA (${laps.size}×)", "LAPS AND SPLITS (${laps.size}×)"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = detailAtmo.secondaryColor,
                                        letterSpacing = 0.8.sp
                                    )
                                }
                                InfoBadgeButton(onClick = { activeInfoTopic = TelemetryTopic.LAPS })
                            }
                            Spacer(Modifier.height(10.dp))

                            // Hlavička tabulky kol
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 10.dp, vertical = 4.dp)
                            ) {
                                Text(stringResource(R.string.ui_kolo), Modifier.width(42.dp), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedText, fontSize = 10.sp)
                                Text(stringResource(R.string.ui_cas), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedText, fontSize = 10.sp)
                                Text(stringResource(R.string.ui_vzdal), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedText, fontSize = 10.sp)
                                Text(stringResource(R.string.ui_tempo_2), Modifier.weight(1.1f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedText, fontSize = 10.sp)
                                Text(stringResource(R.string.ui_tep), Modifier.weight(0.9f), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = MutedText, fontSize = 10.sp)
                            }

                            laps.take(25).forEach { lap ->
                                val lapDist = lap.distanceM
                                val lapPace = if (lapDist != null && lapDist > 10.0) lap.durationS / (lapDist / 1000.0) else null
                                val spdRatio = ((lap.avgSpeedMps ?: 1.0) / maxSpeedInLaps).toFloat().coerceIn(0.15f, 1f)
                                val isFastest = lap.index == fastestLapIdx && laps.size > 1
                                val rowAccent = if (isFastest) Color(0xFF10B981) else detailAtmo.primaryColor

                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(14.dp),
                                    color = Color(0xB8060C16),
                                    border = BorderStroke(
                                        1.dp,
                                        if (isFastest) Color(0xFF10B981).copy(alpha = 0.55f) else Color.White.copy(alpha = 0.06f)
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(vertical = 3.dp)
                                ) {
                                    Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                            Row(Modifier.width(42.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                                                Box(Modifier.size(6.dp).background(rowAccent, CircleShape))
                                                Text(
                                                    "#${lap.index}",
                                                    style = MaterialTheme.typography.bodySmall,
                                                    fontWeight = FontWeight.ExtraBold,
                                                    color = if (isFastest) Color(0xFF34D399) else Color.White
                                                )
                                            }
                                            Text(fmt.duration(lap.durationS), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2E8F0))
                                            Text(fmt.km(lap.distanceM), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2E8F0))
                                            Text(
                                                fmt.pace(lapPace),
                                                Modifier.weight(1.1f),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.ExtraBold,
                                                color = if (isFastest) Color(0xFF34D399) else detailAtmo.secondaryColor
                                            )
                                            Text(
                                                lap.avgHeartRate?.let { "$it bpm" } ?: "—",
                                                Modifier.weight(0.9f),
                                                style = MaterialTheme.typography.bodySmall,
                                                fontWeight = FontWeight.Bold,
                                                color = Color(0xFFFB7185)
                                            )
                                        }
                                        Spacer(Modifier.height(5.dp))
                                        LinearProgressIndicator(
                                            progress = { spdRatio },
                                            modifier = Modifier
                                                .fillMaxWidth()
                                                .height(4.dp)
                                                .clip(RoundedCornerShape(2.dp)),
                                            color = rowAccent.copy(alpha = 0.85f),
                                            trackColor = Color(0xFF1E293B)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // Rozpad podle typu pohybu / intervalů z Garminu (Split Summaries: Běh / Chůze / Stání / Intervaly)
            val splits = dom?.splits.orEmpty()
            if (splits.isNotEmpty()) {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(1.2.dp, Color(0xFF38BDF8).copy(alpha = 0.45f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(9.dp).background(Color(0xFF38BDF8), CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.ui_rozpad_fazi_pohybu_garmin_split_summaries),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF38BDF8),
                                letterSpacing = 0.8.sp
                            )
                        }
                        Spacer(Modifier.height(10.dp))
                        splits.forEach { sp ->
                            val spDist = sp.distanceM
                            val spPace = if (spDist != null && spDist > 10.0) sp.durationS / (spDist / 1000.0) else null
                            androidx.compose.material3.Surface(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 3.5.dp),
                                shape = RoundedCornerShape(14.dp),
                                color = Color(0xCC08101D),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f))
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(formatSplitTypeLabel(sp.splitType), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                        Text(tr(
                                            "${sp.noOfSplits}× úsek · ${fmt.duration(sp.durationS)}",
                                            "${sp.noOfSplits}× segment · ${fmt.duration(sp.durationS)}",
                                        ), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8))
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text(tr("Vzdál.: ${fmt.km(sp.distanceM)}", "Dist.: ${fmt.km(sp.distanceM)}"), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                        Text(tr("Tempo: ${fmt.pace(spPace)}", "Pace: ${fmt.pace(spPace)}"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF34D399))
                                        sp.avgCadence?.takeIf { it > 0 }?.let {
                                            Text(tr("Kadence: ${fmt.number(it, 0)} spm", "Cadence: ${fmt.number(it, 0)} spm"), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFC084FC))
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        // =========================================================================================
        // SEKCE 2: BIOMECHANIKA & DATA (Atmosférický Bento Grid + Running Dynamics + Power + Výdej)
        // =========================================================================================
        if (detailSectionTab == 2) {
            // A) Dynamika běhu / chůze (Running Dynamics) s Bento mřížkou
            if (dom?.avgCadence != null || dom?.avgStrideLengthCm != null || dom?.avgVerticalOscillationCm != null || dom?.steps != null || track.any { it.cadence != null || it.strideLengthM != null }) {
                val cadVals = track.mapNotNull { it.cadence?.toDouble() }
                val strideVals = track.mapNotNull { it.strideLengthM }
                val voVals = track.mapNotNull { it.verticalOscillationCm }
                val vrVals = track.mapNotNull { it.verticalRatioPct }
                val gctVals = track.mapNotNull { it.groundContactTimeMs }
                val balVals = track.mapNotNull { it.groundContactBalancePct }
                val stamVals = track.mapNotNull { it.staminaPct }
                val condVals = track.mapNotNull { it.performanceCondition }

                val effCad = dom?.avgCadence ?: cadVals.takeIf { it.isNotEmpty() }?.average()
                val effMaxCad = dom?.maxCadence ?: cadVals.maxOrNull()
                val effStrideM = dom?.avgStrideLengthCm?.let { it / 100.0 } ?: strideVals.takeIf { it.isNotEmpty() }?.average()
                val effVo = dom?.avgVerticalOscillationCm ?: voVals.takeIf { it.isNotEmpty() }?.average()
                val effVr = dom?.avgVerticalRatioPct ?: vrVals.takeIf { it.isNotEmpty() }?.average()
                val effGct = dom?.avgGroundContactTimeMs ?: gctVals.takeIf { it.isNotEmpty() }?.average()
                val effBal = balVals.takeIf { it.isNotEmpty() }?.average()

                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFFA855F7).copy(alpha = 0.6f), detailAtmo.primaryColor.copy(alpha = 0.4f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = detailAtmo.artworkRes,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.50f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF5050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(9.dp).background(Color(0xFFC084FC), CircleShape))
                                    Spacer(Modifier.width(8.dp))
                                    Text(stringResource(R.string.ui_biomechanika_pohybu_garmin_running_dynamics),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color(0xFFC084FC),
                                        letterSpacing = 0.8.sp
                                    )
                                }
                                InfoBadgeButton(onClick = { activeInfoTopic = TelemetryTopic.RUNNING_DYNAMICS })
                            }

                            Spacer(Modifier.height(12.dp))

                            // 2×2 Bento mřížka klíčové biomechaniky
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xCC060C16),
                                    border = BorderStroke(1.dp, Color(0xFFC084FC).copy(alpha = 0.35f)),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(stringResource(R.string.ui_kadence), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFC084FC), fontSize = 10.sp)
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            effCad?.let { "${fmt.number(it, 0)} spm" } ?: "—",
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Black,
                                            color = Color.White
                                        )
                                        Text(
                                            effMaxCad?.let { "Max ${fmt.number(it, 0)} spm" } ?: tr("Frekvence kroků", "Step rate"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF94A3B8)
                                        )
                                    }
                                }
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xCC060C16),
                                    border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(stringResource(R.string.ui_delka_kroku), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8), fontSize = 10.sp)
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            fmt.stride(effStrideM),
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Black,
                                            color = Color.White
                                        )
                                        Text(
                                            effStrideM?.let { tr("${fmt.number(it * 100.0, 0)} cm na odraz", "${fmt.number(it * 100.0, 0)} cm per step") } ?: tr("Vzdálenost došlapu", "Distance per step"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF94A3B8)
                                        )
                                    }
                                }
                            }

                            Spacer(Modifier.height(8.dp))

                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xCC060C16),
                                    border = BorderStroke(1.dp, Color(0xFFEC4899).copy(alpha = 0.35f)),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(stringResource(R.string.ui_kontakt_se_zemi_gct), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFF472B6), fontSize = 10.sp)
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            effGct?.let { "${fmt.number(it, 0)} ms" } ?: "—",
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Black,
                                            color = Color.White
                                        )
                                        Text(stringResource(R.string.ui_elasticita_odrazu), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
                                    }
                                }
                                androidx.compose.material3.Surface(
                                    shape = RoundedCornerShape(16.dp),
                                    color = Color(0xCC060C16),
                                    border = BorderStroke(1.dp, Color(0xFF14B8A6).copy(alpha = 0.35f)),
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Column(Modifier.padding(12.dp)) {
                                        Text(stringResource(R.string.ui_vertikalni_oscilace), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF2DD4BF), fontSize = 10.sp)
                                        Spacer(Modifier.height(3.dp))
                                        Text(
                                            effVo?.let { "${fmt.number(it, 1)} cm" } ?: "—",
                                            style = MaterialTheme.typography.titleLarge,
                                            fontWeight = FontWeight.Black,
                                            color = Color.White
                                        )
                                        Text(
                                            effVr?.let { tr("Vert. poměr ${fmt.number(it, 1)} %", "Vert. ratio ${fmt.number(it, 1)} %") } ?: tr("Posun těžiště", "Vertical movement"),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = Color(0xFF94A3B8)
                                        )
                                    }
                                }
                            }

                            effBal?.let {
                                Spacer(Modifier.height(10.dp))
                                GarminGroundContactBalanceMeter(
                                    balanceLeftPct = it,
                                    onInfoClick = { activeInfoTopic = TelemetryTopic.GROUND_CONTACT_BALANCE }
                                )
                            }

                            Spacer(Modifier.height(10.dp))
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color(0xB8060C16),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    if (stamVals.isNotEmpty()) {
                                        LabeledRow(tr("Stamina (Zbývající výdrž)", "Stamina (remaining)"), tr(
                                            "Start 100 % → Konec ${fmt.number(stamVals.last(), 0)} % (min ${fmt.number(stamVals.min(), 0)} %)",
                                            "Start 100 % → End ${fmt.number(stamVals.last(), 0)} % (min ${fmt.number(stamVals.min(), 0)} %)",
                                        ))
                                    }
                                    if (condVals.isNotEmpty()) {
                                        val lastC = condVals.last()
                                        LabeledRow(tr("Zhodnocení kondice", "Performance condition"), if (lastC > 0) "+$lastC" else "$lastC")
                                    }
                                    dom?.steps?.let { LabeledRow(tr("Celkový počet kroků v aktivitě", "Total steps in the activity"), pluralStringResource(R.plurals.ui2_steps, it, it)) }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))

                if (stravaBestEfforts.isNotEmpty()) {
                    BestEffortsCard(stravaBestEfforts)
                    Spacer(Modifier.height(12.dp))
                }
            }

            // B) Výkon (Running / Cycling Power) v atmosférické kartě
            if (dom?.avgPowerW != null || dom?.normPowerW != null || dom?.maxPowerW != null) {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFFF59E0B).copy(alpha = 0.6f), Color(0xFF38BDF8).copy(alpha = 0.35f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_sport_cycling_hero,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.52f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF5050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(9.dp).background(Color(0xFFF59E0B), CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.ui_mechanicky_vykon_garmin_power_metrics),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color(0xFFFBBF24),
                                    letterSpacing = 0.8.sp
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                dom.avgPowerW?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_prumerny), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFFBBF24), fontSize = 10.sp)
                                            Spacer(Modifier.height(3.dp))
                                            Text("${fmt.number(it, 0)} W", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                                dom.normPowerW?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_norm_np), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8), fontSize = 10.sp)
                                            Spacer(Modifier.height(3.dp))
                                            Text("${fmt.number(it, 0)} W", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                                dom.maxPowerW?.let {
                                    androidx.compose.material3.Surface(
                                        shape = RoundedCornerShape(16.dp),
                                        color = Color(0xCC060C16),
                                        border = BorderStroke(1.dp, Color(0xFFFB7185).copy(alpha = 0.4f)),
                                        modifier = Modifier.weight(1f)
                                    ) {
                                        Column(Modifier.padding(12.dp)) {
                                            Text(stringResource(R.string.ui_maximalni), style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold, color = Color(0xFFFB7185), fontSize = 10.sp)
                                            Spacer(Modifier.height(3.dp))
                                            Text("${fmt.number(it, 0)} W", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Black, color = Color.White)
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }

            // C) Tempo, Rychlost & Výškový profil v horském atmosférickém rámu
            Card(
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(
                    1.2.dp,
                    Brush.horizontalGradient(listOf(Color(0xFF38BDF8).copy(alpha = 0.55f), Color(0xFF10B981).copy(alpha = 0.4f)))
                ),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Box(Modifier.fillMaxWidth()) {
                    ArtworkImage(
                        res = R.drawable.img_alpine_trail_hero,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                        alpha = 0.55f
                    )
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                0.0f to Color(0xBF050911),
                                1.0f to Color(0xF5050911)
                            )
                        )
                    }
                    Column(Modifier.padding(16.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(9.dp).background(Color(0xFF38BDF8), CircleShape))
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.ui_tempo_rychlost_vyskova_telemetrie),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF38BDF8),
                                letterSpacing = 0.8.sp
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(16.dp),
                            color = Color(0xCC060C16),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(Modifier.padding(12.dp)) {
                                LabeledRow(tr("Průměrné tempo", "Average pace"), fmt.pace(pace))
                                dom?.avgGradeAdjustedSpeedMps?.takeIf { it > 0.2 }?.let { gapSpd ->
                                    LabeledRow(tr("Tempo upravené o sklon (GAP)", "Grade adjusted pace (GAP)"), fmt.pace(1000.0 / gapSpd))
                                }
                                dom?.avgSpeedMps?.let { LabeledRow(tr("Průměrná rychlost", "Average speed"), fmt.speed(it)) }
                                dom?.maxSpeedMps?.let {
                                    val bestPace = if (it > 0.3) 1000.0 / it else null
                                    LabeledRow(tr("Maximální rychlost / Nejlepší tempo", "Maximum speed / Best pace"), "${fmt.speed(it)} (${fmt.pace(bestPace)})")
                                }
                                LabeledRow(tr("Čas v pohybu", "Moving time"), fmt.duration(act.movingTimeS))
                                LabeledRow(tr("Celkový uplynulý čas", "Total elapsed time"), fmt.duration(act.totalTimeS))
                                LabeledRow(tr("Celkové stoupání", "Total ascent"), app.pulse4.ui.ActivityClimb.up(ascent, fmt))
                                LabeledRow(tr("Celkové klesání", "Total descent"), app.pulse4.ui.ActivityClimb.down(descent, fmt))
                                dom?.minElevationM?.let { LabeledRow(tr("Minimální nadmořská výška", "Minimum elevation"), fmt.elevation(it)) }
                                dom?.maxElevationM?.let { LabeledRow(tr("Maximální nadmořská výška", "Maximum elevation"), fmt.elevation(it)) }
                                dom?.avgElevationM?.let { LabeledRow(tr("Průměrná nadmořská výška", "Average elevation"), fmt.elevation(it)) }
                            }
                        }
                    }
                }
            }
            Spacer(Modifier.height(12.dp))

            // D) Kalorie, Výživa & Hydratace s vitálním atmosférickým pozadím
            if (dom?.caloriesKcal != null || dom?.waterEstimatedMl != null) {
                Card(
                    shape = RoundedCornerShape(24.dp),
                    border = BorderStroke(
                        1.2.dp,
                        Brush.horizontalGradient(listOf(Color(0xFF10B981).copy(alpha = 0.55f), Color(0xFFF59E0B).copy(alpha = 0.4f)))
                    ),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = R.drawable.img_motif_body_battery,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.55f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.verticalGradient(
                                    0.0f to Color(0xBF050911),
                                    1.0f to Color(0xF5050911)
                                )
                            )
                        }
                        Column(Modifier.padding(16.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(9.dp).background(Color(0xFF10B981), CircleShape))
                                Spacer(Modifier.width(8.dp))
                                Text(stringResource(R.string.ui_energeticky_vydej_metabolismus_hydratace),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color(0xFF34D399),
                                    letterSpacing = 0.8.sp
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            val totalCal = dom.caloriesKcal ?: 0.0
                            val bmrCal = dom.bmrCaloriesKcal ?: 0.0
                            val activeCal = (totalCal - bmrCal).coerceAtLeast(0.0)
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color(0xCC060C16),
                                border = BorderStroke(1.dp, Color.White.copy(alpha = 0.08f)),
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Column(Modifier.padding(12.dp)) {
                                    if (bmrCal > 0) {
                                        LabeledRow(tr("Aktivní spálené kalorie", "Active calories burned"), "${activeCal.toInt()} kcal")
                                        LabeledRow(tr("Klidový metabolismus (BMR)", "Resting metabolism (BMR)"), "${bmrCal.toInt()} kcal")
                                    }
                                    LabeledRow(tr("Celkem spálené kalorie", "Total calories burned"), "${totalCal.toInt()} kcal")
                                    dom.waterEstimatedMl?.let { LabeledRow(tr("Odhad ztráty tekutin (pocení)", "Estimated fluid loss (sweat)"), "${it.toInt()} ml (${fmt.number(it / 1000.0, 2)} l)") }
                                    dom.bodyBatteryImpact?.let { LabeledRow(tr("Změna Body Battery", "Body Battery change"), pluralStringResource(R.plurals.ui2_points, kotlin.math.abs(it), it)) }
                                }
                            }
                        }
                    }
                }
                Spacer(Modifier.height(12.dp))
            }
        }

        activeInfoTopic?.let { topic ->
            TelemetryInfoDialog(topic = topic, onDismiss = { activeInfoTopic = null })
        }
    }
}

/**
 * Obrazovka Porovnání Aktivit (Compare):
 * Umožňuje porovnat 2 až 4 aktivity (vlastní i sdílené přes P2P) v atmosférické tabulce vedle sebe,
 * na společném překryvném grafu křivek (Grafana styl) a na společné mapě tras — bez sportovních ikonek!
 */
@Composable
fun ActivityCompareScreen(
    sl: ServiceLocator,
    ids: List<String>,
    onBack: () -> Unit,
) {
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    val mapProvider by sl.settings.mapProviderFlow.collectAsStateWithLifecycle()
    val customStyleUrl by io(mapProvider) { sl.settings.mapStyleUrl }

    val loadedList by io(ids to units) {
        ids.mapNotNull { loadUnifiedActivity(sl, it) }
    }
    var channel by rememberSaveable { mutableStateOf(Channel.HEART_RATE) }

    val palette = listOf(
        Color(0xFF38BDF8), // Cyan
        Color(0xFF10B981), // Emerald
        Color(0xFFF59E0B), // Amber
        Color(0xFFEC4899)  // Pink
    )
    val paletteHex = listOf("#38BDF8", "#10B981", "#F59E0B", "#EC4899")

    val items = loadedList
    if (items == null) {
        Column(Modifier.fillMaxSize().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            Spacer(Modifier.height(48.dp))
            CircularProgressIndicator()
            Spacer(Modifier.height(12.dp))
            Text(stringResource(R.string.ui_nacitani_porovnani_aktivit))
        }
        return
    }

    val leadAtmo = items.firstOrNull()?.let { it.sport.atmosphere(it.title) } ?: Sport.RUNNING.atmosphere()

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(14.dp)
    ) {
        // Atmosférická Hero hlavička srovnání aktivit
        Card(
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(
                1.2.dp,
                Brush.horizontalGradient(listOf( Color(0xFF38BDF8).copy(alpha = 0.65f), leadAtmo.primaryColor.copy(alpha = 0.45f)))
            ),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF060B13)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = leadAtmo.artworkRes,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                    alpha = 0.65f
                )
                Canvas(Modifier.matchParentSize()) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            0.0f to Color(0x99040810),
                            1.0f to Color(0xF2050911)
                        )
                    )
                }
                Column(Modifier.padding(16.dp)) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC060C16),
                            border = BorderStroke(1.dp, Color.White.copy(alpha = 0.22f)),
                            modifier = Modifier.clickable { onBack() }
                        ) {
                            Text(stringResource(R.string.ui_zpet_na_aktivity),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White,
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                        androidx.compose.material3.Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC060C16),
                            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.55f))
                        ) {
                            Text(
                                tr("POROVNÁNÍ AKTIVIT (${items.size})", "ACTIVITY COMPARISON (${items.size})"),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF38BDF8),
                                fontSize = 10.sp,
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                            )
                        }
                    }
                    Spacer(Modifier.height(12.dp))
                    Text(stringResource(R.string.ui_synchronizovane_porovnani_aktivit),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Black,
                        color = Color.White
                    )
                    Text(stringResource(R.string.ui_prekryvna_telemetrie_krivek_tempa_tepu_a),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFCBD5E1)
                    )
                }
            }
        }

        Spacer(Modifier.height(12.dp))

        // Tabulkové srovnání metrik vedle sebe (bez ikonek, s barevnou aurou každé aktivity)
        Card(
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.2.dp, Color(0xFF1E293B)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.ui_srovnavaci_matice_ukazatelu),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFF38BDF8),
                    letterSpacing = 0.8.sp
                )
                Spacer(Modifier.height(12.dp))

                // Hlavička sloupců
                Row(Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.ui_parametr), Modifier.weight(1.1f), style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), maxLines = 1)
                    items.forEachIndexed { idx, act ->
                        val col = palette[idx % palette.size]
                        Column(Modifier.weight(1f).padding(horizontal = 2.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                                Box(
                                    Modifier
                                        .size(7.dp)
                                        .background(col, CircleShape)
                                )
                                Text(
                                    act.title.take(12),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = col,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            Text(
                                fmt.timeOrDate(act.startUtcMs, act.domainActivity?.zoneId, act.localDate),
                                style = MaterialTheme.typography.labelSmall,
                                color = MutedText,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                Spacer(Modifier.height(8.dp))

                @Composable
                fun CompareRow(label: String, vals: List<String>) {
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(label, Modifier.weight(1.1f), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        vals.forEach { v ->
                            Text(
                                v,
                                Modifier.weight(1f).padding(horizontal = 2.dp),
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }

                CompareRow(tr("Vzdálenost", "Distance"), items.map { fmt.km(it.distanceM) })
                CompareRow(tr("Pohybový čas", "Moving time"), items.map { fmt.duration(it.movingTimeS) })
                CompareRow(tr("Prům. tempo", "Avg. pace"), items.map { a ->
                    val d = a.distanceM
                    val p = if (d != null && d > 0) a.movingTimeS / (d / 1000.0) else null
                    fmt.pace(p)
                })
                CompareRow(tr("Prům. tep", "Avg. HR"), items.map { it.avgHeartRate?.let { hr -> "$hr bpm" } ?: "—" })
                CompareRow(tr("Max. tep", "Max. HR"), items.map { it.maxHeartRate?.let { hr -> "$hr bpm" } ?: "—" })
                CompareRow(tr("Stoupání", "Ascent"), items.map { app.pulse4.ui.ActivityClimb.up(it.ascentM, fmt) })
                CompareRow(tr("Kalorie", "Calories"), items.map { it.domainActivity?.caloriesKcal?.let { c -> "${c.toInt()} kcal" } ?: "—" })
                CompareRow(tr("Prům. výkon", "Avg. power"), items.map { it.domainActivity?.avgPowerW?.let { w -> "${w.toInt()} W" } ?: "—" })
                CompareRow(tr("Kadence", "Cadence"), items.map { it.domainActivity?.avgCadence?.let { c -> "${c.toInt()} spm" } ?: "—" })
            }
        }

        Spacer(Modifier.height(14.dp))

        // Společný překryvný graf křivek (Grafana styl)
        SectionTitle(tr("Překryvné porovnání křivek", "Curves overlaid"))
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.padding(bottom = 8.dp)
        ) {
            Channel.entries.forEach { c ->
                val isSel = channel == c
                androidx.compose.material3.Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isSel) c.color().copy(alpha = 0.22f) else Color(0xCC08101C),
                    border = BorderStroke(1.dp, if (isSel) c.color() else Color(0xFF1E293B)),
                    modifier = Modifier.clickable { channel = c }
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp)
                    ) {
                        Box(Modifier.size(6.dp).background(c.color(), CircleShape))
                        Text(
                            c.label(),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = if (isSel) FontWeight.ExtraBold else FontWeight.Medium,
                            color = if (isSel) Color.White else Color(0xFF94A3B8)
                        )
                    }
                }
            }
        }

        val unitForChannel = channel.unitLabel()

        val compareSeries = remember(items, channel, units) {
            items.mapIndexed { idx, act ->
                val v = ActivityView(act.track)
                val raw = if (v.hasChannel(channel)) v.chart(channel, Axis.TIME, buckets = 100).values else emptyList()
                val converted = app.pulse4.ui.ActivityChannelUnits.convert(channel, raw, fmt)
                SeriesItem(
                    id = act.key,
                    label = "${act.title.take(10)} (${fmt.date(act.localDate)})",
                    color = palette[idx % palette.size],
                    values = converted,
                    unit = unitForChannel
                )
            }
        }

        MultiSeriesLineChart(
            series = compareSeries,
            title = tr("Porovnání: ${channel.label()}", "Comparison: ${channel.label()}"),
            infoKey = ChartKey.ACTIVITY_COMPARE_CHANNEL,
            // Jeden kanál = jedna jednotka: společná osa, aby byl vidět rozdíl úrovní mezi aktivitami (H1-V05).
            defaultIndependentScale = false,
        )

        Spacer(Modifier.height(14.dp))

        // Překryvné GPS trasy s mapovým podkladem
        val multiRoutes = remember(items) {
            items.mapIndexedNotNull { idx, act ->
                val r = act.sharedProjection?.route?.map { it.lat to it.lon } ?: ActivityView(act.track).route()
                if (r.count { it != null } >= 2) Triple(palette[idx % palette.size], paletteHex[idx % paletteHex.size], r) else null
            }
        }

        if (multiRoutes.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(24.dp),
                border = BorderStroke(1.2.dp, Color(0xFF1E293B)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Box(Modifier.size(8.dp).background(Color(0xFF38BDF8), CircleShape))
                        Text(
                            tr("PŘEKRYVNÉ POROVNÁNÍ GPS TRAS (${mapProvider.shortLabel})", "GPS ROUTES OVERLAID (${mapProvider.shortLabel})"),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color(0xFF38BDF8),
                            letterSpacing = 0.8.sp,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        ChartInfoAction(remember { ChartInfoTexts.build(ChartKey.ACTIVITY_COMPARE_ROUTES) })
                    }
                    MapSourceSwitch(sl, Color(0xFF38BDF8))
                    if (mapProvider != MapProvider.OFFLINE_CANVAS) {
                        MapLibreMultiRoute(
                            provider = mapProvider,
                            customStyleUrl = customStyleUrl,
                            routes = multiRoutes.map { (_, hex, pts) -> hex to pts.filterNotNull() }
                        )
                    } else {
                        MultiRouteCanvas(routes = multiRoutes.map { (col, _, pts) -> col to pts })
                    }
                    MapSourceNotice(sl, Modifier.padding(top = 10.dp))
                    OfflineMapCard(sl, remember(multiRoutes) { multiRoutes.flatMap { it.third.filterNotNull() } }, Modifier.padding(top = 10.dp))
                }
            }
        }
    }
}
