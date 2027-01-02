@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class, androidx.compose.material3.ExperimentalMaterial3Api::class)

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.analytics.DailyTraining
import app.pulse4.android.R
import app.pulse4.android.brand.signedIn
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.tr
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.PlanAgenda
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset
import app.pulse4.ui.WorkoutText
import app.pulse4.ui.recentExercises
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Vzhled rychlé předvolby; obsah a cíle počítá [WorkoutPreset]. */
private data class WorkoutTemplatePreset(
    val preset: WorkoutPreset,
    val title: String,
    /** Popis, když předvolba nemá číselný cíl. */
    val plainSubtitle: String,
    val tag: String,
    val accent: Color,
    val artworkRes: Int,
)

private val WORKOUT_TEMPLATES get() = listOf(
    WorkoutTemplatePreset(WorkoutPreset.THRESHOLD_RUN, tr("Prahové 4×1 km", "Threshold 4×1 km"), tr("Běh · Svižně, ale udržitelně", "Running · Brisk but sustainable"), "4×1000m · Z4", Color(0xFF2DD4BF), R.drawable.img_motif_running_stride),
    WorkoutTemplatePreset(WorkoutPreset.VO2MAX_RUN, "VO2max 6×400 m", tr("Běh · Rychlé úseky", "Running · Fast segments"), "6×400m · Z5", Color(0xFFF59E0B), R.drawable.img_alpine_trail_hero),
    WorkoutTemplatePreset(WorkoutPreset.TEMPO_RUN, tr("Běh v tempu", "Tempo run"), tr("Běh · 20 min svižně", "Running · 20 min brisk"), "20 MIN · Z3–Z4", Color(0xFF34D399), R.drawable.img_motif_running_stride),
    WorkoutTemplatePreset(WorkoutPreset.EASY_RUN, tr("Regenerační Z2", "Recovery Z2"), tr("Běh · 45 min souvisle", "Running · 45 min continuous"), "45 MIN · Z2", Color(0xFF38BDF8), R.drawable.img_nordic_wellness_hero),
    WorkoutTemplatePreset(WorkoutPreset.SWEETSPOT_RIDE, "Sweetspot 3×10 min", tr("Kolo · Těsně pod hranicí", "Cycling · Just below the limit"), "3×10m · FTP", Color(0xFFA855F7), R.drawable.img_sport_cycling_hero),
    WorkoutTemplatePreset(WorkoutPreset.STRENGTH_FULL, tr("Celé tělo", "Full body"), tr("Síla · 6 cviků", "Strength · 6 exercises"), tr("3 SÉRIE", "3 SETS"), Color(0xFFF97316), R.drawable.img_sport_strength_hero),
    WorkoutTemplatePreset(WorkoutPreset.STRENGTH_UPPER, tr("Horní polovina", "Upper body"), tr("Síla · 6 cviků", "Strength · 6 exercises"), tr("3 SÉRIE", "3 SETS"), Color(0xFFF97316), R.drawable.img_sport_strength_hero),
    WorkoutTemplatePreset(WorkoutPreset.STRENGTH_LEGS, tr("Nohy a střed těla", "Legs and core"), tr("Síla · 6 cviků", "Strength · 6 exercises"), tr("3 SÉRIE", "3 SETS"), Color(0xFFF97316), R.drawable.img_sport_strength_hero),
    WorkoutTemplatePreset(WorkoutPreset.STRENGTH_HOME, tr("Doma bez náčiní", "Home, no equipment"), tr("Síla · 6 cviků", "Strength · 6 exercises"), tr("3 SÉRIE", "3 SETS"), Color(0xFFF97316), R.drawable.img_sport_tactical_hero),
    WorkoutTemplatePreset(WorkoutPreset.CARDIO_CIRCUIT, tr("Kardio kruh", "Cardio circuit"), tr("Kardio · 5 cviků", "Cardio · 5 exercises"), tr("4 KOLA", "4 ROUNDS"), Color(0xFFF43F5E), R.drawable.img_motif_heart_pulse),
    WorkoutTemplatePreset(WorkoutPreset.HIIT_40_20, "HIIT 40/20", tr("HIIT · 5 cviků", "HIIT · 5 exercises"), tr("3 KOLA", "3 ROUNDS"), Color(0xFFF59E0B), R.drawable.img_sport_tactical_hero),
    WorkoutTemplatePreset(WorkoutPreset.HIIT_TABATA, "Tabata", tr("HIIT · Angličáky", "HIIT · Burpees"), "8×20 s", Color(0xFFF59E0B), R.drawable.img_sport_tactical_hero),
    WorkoutTemplatePreset(WorkoutPreset.SWIM_INTERVALS, tr("Plavání 8×50 m", "Swimming 8×50 m"), tr("Plavání · Bazén 25 m", "Swimming · 25 m pool"), "800 m", Color(0xFF38BDF8), R.drawable.img_sport_swimming_hero),
    WorkoutTemplatePreset(WorkoutPreset.YOGA_FLOW, tr("Na uvolnění", "Relaxing"), tr("Jóga · 10 poloh", "Yoga · 10 poses"), "12 MIN", Color(0xFFA78BFA), R.drawable.img_nordic_wellness_hero),
    WorkoutTemplatePreset(WorkoutPreset.PILATES_CORE, tr("Střed těla", "Core"), tr("Pilates · 5 cviků", "Pilates · 5 exercises"), tr("3 KOLA", "3 ROUNDS"), Color(0xFFF472B6), R.drawable.img_motif_body_silhouette),
    WorkoutTemplatePreset(WorkoutPreset.MOBILITY_SHORT, tr("Rozhýbání", "Loosen up"), tr("Mobilita · 8 cviků", "Mobility · 8 exercises"), "10 MIN", Color(0xFF34D399), R.drawable.img_nordic_wellness_hero),
)

/** První řada předvoleb; ostatní druhy mají vlastní, aby nebyly schované za během a kolem. */
private val ENDURANCE_KINDS = setOf(WorkoutKind.RUN, WorkoutKind.RIDE)

private val HeroAccent = Color(0xFF2DD4BF)

@Suppress("FunctionNaming")
@Composable
private fun HeroNumber(value: String, label: String, color: Color) = Column {
    Text(value, style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily), fontWeight = FontWeight.ExtraBold, color = color)
    Text(label, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
}

/**
 * Tréninky: co dnes („Dnešní trénink“), co je v plánu a z čeho si vzít další trénink. Jiný než dnešní trénink se otevře
 * na vlastní stránce ([WorkoutPage]), aby vedle sebe nikdy nestály dva rozpracované výběry.
 */
@Composable
fun TrainingScreen(sl: ServiceLocator, onOpenActivity: (String) -> Unit) {
    // Otevřený trénink; na Trénincích samotných platí jediný výběr, ten na kartě „Dnešní trénink“.
    var opened by rememberSaveable(stateSaver = OpenedWorkoutSaver) { mutableStateOf<OpenedWorkout?>(null) }
    var browsing by rememberSaveable { mutableStateOf(false) }
    var editingThresholds by rememberSaveable { mutableStateOf(false) }
    // „Dnes“ podle pásma z Nastavení, které se samo přepne o půlnoci; pásmo telefonu se může lišit.
    val today by rememberCurrentDate(remember(sl.settings.zoneId) { java.time.ZoneId.of(sl.settings.zoneId) })

    // Stav plánu a akce drží TrainingViewModel (bod 41); obrazovka jen zobrazuje.
    val vm: TrainingViewModel = androidx.lifecycle.viewmodel.compose.viewModel { TrainingViewModel(sl) }
    val planId by vm.planId.collectAsStateWithLifecycle()
    val head by vm.head.collectAsStateWithLifecycle()
    val exportRecords by vm.records.collectAsStateWithLifecycle()
    val status by vm.status.collectAsStateWithLifecycle()
    val proposals by vm.proposals.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val userTemplates by vm.templates.collectAsStateWithLifecycle()
    // Spolupráce na plánech (H2-04): sdílení vlastního plánu, plány od ostatních a vlastní návrhy.
    val collab: PlanCollaborationViewModel = androidx.lifecycle.viewmodel.compose.viewModel { PlanCollaborationViewModel(sl) }
    LaunchedEffect(planId) { collab.bindOwnPlan(planId) }
    val scheduledList = head?.workouts?.sortedBy { it.date }.orEmpty()
    val agenda = remember(head, today) { PlanAgenda.split(head, today) }

    val thresholds by vm.thresholds.collectAsStateWithLifecycle()
    // Nedotčená předvolba převezme cíle, jakmile jsou hodnoty známé nebo je uživatel změní.
    var appliedThresholds by remember { mutableStateOf(AthleteThresholds.NONE) }
    LaunchedEffect(thresholds) {
        opened = opened?.retarget(appliedThresholds, thresholds)
        appliedThresholds = thresholds
    }

    val trainingDay by vm.trainingDay.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val garminConnected by produceState(false, trainingDay) { value = withContext(Dispatchers.IO) { sl.garminExt.connected } }
    val watchNearby by produceState(false, trainingDay) { value = withContext(Dispatchers.IO) { sl.garminDirect.canUpload } }
    val corosReady by produceState(false, trainingDay) { value = withContext(Dispatchers.IO) { sl.brandSources.of(SourceBrand.COROS)?.signedIn == true } }
    val mobilityOnWatch by vm.mobilityOnWatch.collectAsStateWithLifecycle()
    val link = WatchLink(account = garminConnected && planId != null, direct = watchNearby && planId != null, corosReady && planId != null, mobilityOnWatch, vm::rememberActivity)
    val plannedPosition = remember { BringIntoViewRequester() }
    var showPlanned by remember { mutableStateOf(false) }
    val scroll = rememberScrollState()

    /** Bez určeného dne dnešek; když už je dnes hotovo nebo naplánováno, zítřek. */
    fun open(draft: WorkoutDraft, day: LocalDate? = null) {
        val taken = (trainingDay?.training as? DailyTraining.Result.Advice)?.doneToday == true || agenda.upcoming.any { it.date == today.toString() }
        vm.clearStatus()
        val new = WorkoutDraft(link.usual(draft.workout))
        opened = OpenedWorkout(new, new, (day ?: if (taken) today.plusDays(1) else today).toString())
    }

    AskForAccount(sending, vm::sendViaAccount, vm::declineAccount)
    opened?.let { current ->
        val recent = remember(head, userTemplates) { recentExercises(scheduledList.sortedByDescending { it.date }.map { it.workout } + userTemplates.mapNotNull { TrainingViewModel.templateWorkout(it) }) }
        fun saved() {
            opened = null
            showPlanned = true
        }
        return WorkoutPage(
            current, today, thresholds, recent, agenda, link, ready = planId != null && !busy, message = status ?: sending.unsaved(), collab,
            onChange = { opened = if (it.workout.kind == current.workout.kind) it else it.copy(workout = link.usual(it.workout)) }, onClose = { opened = null }, onSaveTemplate = vm::saveTemplate,
            onSave = { w, day -> vm.saveToPlan(w, day.toString(), ::saved) }, onSend = { w, day -> vm.send(w, day, ::saved) },
        )
    }
    if (browsing) return ExerciseListScreen(thresholds.equipment) { browsing = false }
    LaunchedEffect(showPlanned) {
        if (showPlanned) {
            withFrameNanos { }
            plannedPosition.bringIntoView()
            showPlanned = false
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(scroll)
            .padding(14.dp)
    ) {
        // 1. Ambiciózní Observatory Hero Banner (sjednocený se záložkami Metriky, Aktivity, Skupiny a Nastavení)
        Card(
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
            border = BorderStroke(
                1.2.dp,
                Brush.linearGradient(
                    listOf(
                        HeroAccent.copy(alpha = 0.60f),
                        Color(0xFFA855F7).copy(alpha = 0.35f),
                        Color(0xFF1E293B)
                    )
                )
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = R.drawable.img_alpine_trail_hero,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                    alpha = 0.76f
                )
                Canvas(Modifier.matchParentSize()) {
                    val w = size.width
                    val h = size.height
                    drawRect(
                        brush = Brush.verticalGradient(
                            0.0f to Color(0x99050911),
                            0.45f to Color(0xB3060B14),
                            1.0f to Color(0xF2050911)
                        )
                    )
                    // Procedurální radarové prstence a telemetrická křivka na pozadí
                    val center = Offset(w * 0.84f, h * 0.28f)
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(HeroAccent.copy(alpha = 0.25f), Color.Transparent),
                            center = center,
                            radius = w * 0.45f
                        ),
                        center = center,
                        radius = w * 0.45f
                    )
                    listOf(0.14f, 0.24f, 0.35f).forEachIndexed { idx, rFrac ->
                        drawCircle(
                            color = HeroAccent.copy(alpha = 0.16f - idx * 0.04f),
                            radius = w * rFrac,
                            center = center,
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                    val wave = Path()
                    val pts = 24
                    for (i in 0..pts) {
                        val t = i.toFloat() / pts
                        val x = w * (0.38f + t * 0.62f)
                        val y = h * 0.32f - kotlin.math.sin(t * Math.PI * 3.0).toFloat() * (h * 0.09f)
                        if (i == 0) wave.moveTo(x, y) else wave.lineTo(x, y)
                    }
                    drawPath(
                        path = wave,
                        brush = Brush.horizontalGradient(
                            listOf(Color.Transparent, HeroAccent.copy(alpha = 0.45f), Color(0xFFA855F7).copy(alpha = 0.55f))
                        ),
                        style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round)
                    )
                }

                Column(Modifier.padding(18.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            Modifier.weight(1f).padding(end = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Box(
                                Modifier
                                    .size(7.dp)
                                    .background(HeroAccent, CircleShape)
                            )
                            Text(stringResource(R.string.ui_garmin_workout_codec_p2p_plan),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = HeroAccent,
                                letterSpacing = 1.3.sp,
                                fontSize = 10.sp
                            )
                        }
                    }

                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.ui_treninkova_architektura),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.ui_sestavte_strukturovany_trenink_s_intervaly_a),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1)
                    )

                    Spacer(Modifier.height(14.dp))

                    // 3-sloupcový skleněný KPI Bento pás (sjednocený se Skupinami a Aktivitami)
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color(0xB3060B13),
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.10f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        FitColumns(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 10.dp)) {
                            HeroNumber("${agenda.upcoming.size}", stringResource(R.string.ui_v_kalendari), HeroAccent)
                            HeroNumber(agenda.upcoming.firstOrNull()?.let { planDay(it.date, today) } ?: tr("Nic", "None"), tr("NEJBLIŽŠÍ TRÉNINK", "NEXT WORKOUT"), Color.White)
                            if (proposals.isNotEmpty()) HeroNumber("${proposals.size}", tr("NÁVRHY ČEKAJÍ", "PROPOSALS WAITING"), PlanWarning)
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // „Dnešní trénink“: návrh podle poslední aktivity, času od ní a stavu po noci
        trainingDay?.let { day ->
            val training = day.training
            val planned = scheduledList.firstOrNull { it.id == (training as? DailyTraining.Result.Advice)?.planned?.id }
            val watch = WatchDelivery(
                link, busy, sending?.takeIf { it.date == today.toString() }, planned, planned?.let { exportRecords[it.id]?.current(it) },
                onSend = { vm.send(it, today) }, onSendPlanned = vm::sendPlanned, onAccount = vm::sendViaAccount, onActivity = vm::watchActivity,
            )
            DailyTrainingCard(training, java.time.ZoneId.of(sl.settings.zoneId), today, thresholds, watch, onOpenActivity, { change -> sl.settings.illness = change(sl.settings.illness) }) { open(it, today) }
            Spacer(Modifier.height(14.dp))
            RunPlanCard(day, thresholds, vm::setRunGoal)
            Spacer(Modifier.height(14.dp))
        }

        RunRecordsCard(vm.runs, thresholds.pace, onOpenActivity)

        Box(Modifier.bringIntoViewRequester(plannedPosition)) {
            PlannedWorkouts(agenda, head, exportRecords, today, link, sending, status, busy, vm)
        }
        Spacer(Modifier.height(18.dp))

        // Hotové tréninky: klepnutí trénink otevře, na téhle stránce nic nevybírá ani nemění.
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.ui_rychle_sablony_jednotek_1_tap),
                modifier = Modifier.weight(1f).padding(end = 8.dp),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF94A3B8),
                letterSpacing = 1.1.sp
            )
            Text(
                tr("${WORKOUT_TEMPLATES.size} PŘEDVOLEB", "${WORKOUT_TEMPLATES.size} PRESETS"),
                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                fontWeight = FontWeight.Bold,
                color = MutedText,
                fontSize = 10.sp,
                maxLines = 1
            )
        }
        Spacer(Modifier.height(8.dp))

        WORKOUT_TEMPLATES.groupBy { it.preset.kind in ENDURANCE_KINDS }.values.forEach { row ->
            PresetRow(row, thresholds) { open(it) }
            Spacer(Modifier.height(10.dp))
        }
        EquipmentRow(sl.settings)
        Spacer(Modifier.height(10.dp))
        ThresholdsRow(thresholds, onEdit = { editingThresholds = true })
        UserTemplatesRow(userTemplates, onLoad = { open(WorkoutDraft(it)) }, onDelete = { vm.deleteTemplate(it.id) })

        OutlinedButton(onClick = { open(WorkoutDraft.empty()) }, Modifier.fillMaxWidth().padding(top = 10.dp), shape = RoundedCornerShape(12.dp)) {
            Text(tr("Sestavit vlastní trénink", "Build your own workout"), fontWeight = FontWeight.Bold)
        }

        Spacer(Modifier.height(18.dp))
        ExerciseListRow { browsing = true }

        TrainingCollaboration(collab, head, proposals, busy, today, onNew = { open(WorkoutDraft.empty()) }, onDecide = vm::decide)
    }

    if (editingThresholds) ThresholdsDialog(thresholds, { editingThresholds = false }) { pace, ftp -> vm.setThresholds(pace, ftp); editingThresholds = false }
}

/** Jedna vodorovná řada hotových tréninků. */
@Suppress("FunctionNaming")
@Composable
private fun PresetRow(presets: List<WorkoutTemplatePreset>, thresholds: AthleteThresholds, onPick: (WorkoutDraft) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        presets.forEach { preset ->
            val target = preset.preset.target(thresholds)
            val cardScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF070D17)),
                border = BorderStroke(
                    1.dp, Brush.horizontalGradient(listOf(preset.accent.copy(alpha = 0.42f), Color(0xFF1E293B))),
                ),
                modifier = Modifier
                    .width(176.dp * cardScale)
                    .height(92.dp * cardScale)
                    .clip(RoundedCornerShape(18.dp))
                    .clickable { onPick(preset.preset.build(thresholds)) }
            ) {
                Box(Modifier.fillMaxSize()) {
                    ArtworkImage(
                        res = preset.artworkRes,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                        alpha = 0.58f
                    )
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(
                            brush = Brush.verticalGradient(
                                listOf(
                                    Color(0x66040811),
                                    Color(0xD9050912)
                                )
                            )
                        )
                    }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .padding(11.dp),
                        verticalArrangement = Arrangement.SpaceBetween
                    ) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Surface(
                                shape = CircleShape,
                                color = Color(0xCC060C16),
                                border = BorderStroke(1.dp, preset.accent.copy(alpha = 0.5f)),
                                modifier = Modifier.size(26.dp)
                            ) {
                                Box(contentAlignment = Alignment.Center) {
                                    Icon(
                                        imageVector = preset.preset.kind.look().icon,
                                        contentDescription = null,
                                        tint = preset.accent,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                            Text(
                                text = preset.tag,
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                fontWeight = FontWeight.Bold,
                                color = preset.accent,
                                fontSize = 10.sp,
                                modifier = Modifier
                                    .background(Color(0xCC050912), RoundedCornerShape(6.dp))
                                    .padding(horizontal = 6.dp, vertical = 2.dp)
                            )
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
                                presetSubtitle(preset, target, thresholds.equipment.limited),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFCBD5E1),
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
}

/** Trénink, který se sám skládá z vlastního vybavení. */
private val BY_EQUIPMENT = setOf(WorkoutPreset.STRENGTH_FULL, WorkoutPreset.STRENGTH_UPPER, WorkoutPreset.STRENGTH_LEGS)

private fun presetSubtitle(preset: WorkoutTemplatePreset, target: TargetSpec, ownEquipment: Boolean): String =
    if (ownEquipment && preset.preset in BY_EQUIPMENT) tr("Síla · S mým vybavením", "Strength · My equipment")
    else if (target == TargetSpec.None) preset.plainSubtitle
    else "${preset.preset.kind.title} · ${WorkoutText.target(target).removePrefix(" @ ")}"
