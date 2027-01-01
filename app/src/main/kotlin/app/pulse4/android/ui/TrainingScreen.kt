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
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.CalendarToday
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.CloudUpload
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.analytics.DailyTraining
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.training.ExportLevel
import app.pulse4.training.ExportRunner
import app.pulse4.training.TargetSpec
import app.pulse4.training.WorkoutKind
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.GarminCalendarHint
import app.pulse4.ui.Labels
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutPreset
import app.pulse4.ui.WorkoutText
import app.pulse4.ui.kindTitle
import app.pulse4.ui.recentExercises
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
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

/**
 * Tréninková Architektura & Garmin Export:
 * Ambiciózní Nordic-Cybernetic Observatory editor strukturovaných tréninků,
 * fotografické 1-tap šablony, týmový P2P plán a přímý binární FIT export do Garmin Connect.
 */
private val WorkoutDraftSaver: Saver<WorkoutDraft, String> = Saver(
    save = { draft -> app.pulse4.sync.Wire.json.encodeToString(app.pulse4.training.Workout.serializer(), draft.workout) },
    restore = { raw ->
        runCatchingCancellable {
            WorkoutDraft(app.pulse4.sync.Wire.json.decodeFromString(app.pulse4.training.Workout.serializer(), raw))
        }.getOrElse { WorkoutDraft.empty() }
    }
)

@Composable
fun TrainingScreen(sl: ServiceLocator, onOpenActivity: (String) -> Unit) {
    val scope = rememberCoroutineScope()
    var draft by rememberSaveable(stateSaver = WorkoutDraftSaver) {
        mutableStateOf(WorkoutPreset.THRESHOLD_RUN.build(AthleteThresholds.NONE))
    }
    var editingThresholds by rememberSaveable { mutableStateOf(false) }
    // „Dnes“ podle pásma z Nastavení, které se samo přepne o půlnoci; pásmo telefonu se může lišit.
    val today by rememberCurrentDate(remember(sl.settings.zoneId) { java.time.ZoneId.of(sl.settings.zoneId) })
    var dayText by rememberSaveable { mutableStateOf(today.plusDays(1).toString()) }
    val day = java.time.LocalDate.parse(dayText)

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

    val thresholds by vm.thresholds.collectAsStateWithLifecycle()
    // Nedotčená předvolba (i výchozí trénink) převezme cíle, jakmile jsou hodnoty známé nebo je uživatel změní.
    var appliedThresholds by remember { mutableStateOf(AthleteThresholds.NONE) }
    LaunchedEffect(thresholds) {
        draft = WorkoutPreset.retarget(draft, appliedThresholds, thresholds)
        appliedThresholds = thresholds
    }

    val dailyTraining by vm.dailyTraining.collectAsStateWithLifecycle()
    val sending by vm.sending.collectAsStateWithLifecycle()
    val garminConnected by produceState(false, dailyTraining) { value = withContext(Dispatchers.IO) { sl.garminExt.connected } }
    val watchNearby by produceState(false, dailyTraining) { value = withContext(Dispatchers.IO) { sl.garminDirect.canUpload } }
    val editorPosition = remember { BringIntoViewRequester() }

    val look = draft.workout.look()
    val activeHeroArt = look.art
    val activeHeroAccent = look.accent

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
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
                        activeHeroAccent.copy(alpha = 0.60f),
                        Color(0xFFA855F7).copy(alpha = 0.35f),
                        Color(0xFF1E293B)
                    )
                )
            ),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = activeHeroArt,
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
                            colors = listOf(activeHeroAccent.copy(alpha = 0.25f), Color.Transparent),
                            center = center,
                            radius = w * 0.45f
                        ),
                        center = center,
                        radius = w * 0.45f
                    )
                    listOf(0.14f, 0.24f, 0.35f).forEachIndexed { idx, rFrac ->
                        drawCircle(
                            color = activeHeroAccent.copy(alpha = 0.16f - idx * 0.04f),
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
                            listOf(Color.Transparent, activeHeroAccent.copy(alpha = 0.45f), Color(0xFFA855F7).copy(alpha = 0.55f))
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
                                    .background(activeHeroAccent, CircleShape)
                            )
                            Text(stringResource(R.string.ui_garmin_workout_codec_p2p_plan),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = activeHeroAccent,
                                letterSpacing = 1.3.sp,
                                fontSize = 10.sp
                            )
                        }
                        Surface(
                            shape = RoundedCornerShape(999.dp),
                            color = Color(0xCC0A1320),
                            border = BorderStroke(1.dp, activeHeroAccent.copy(alpha = 0.35f))
                        ) {
                            Text(
                                text = draft.workout.kindTitle().uppercase(),
                                style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                fontWeight = FontWeight.Bold,
                                color = activeHeroAccent,
                                fontSize = 10.sp,
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 9.dp, vertical = 3.dp)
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
                            Column {
                                Text(
                                    "${draft.workout.nodes.size}",
                                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily),
                                    fontWeight = FontWeight.ExtraBold,
                                    color = activeHeroAccent
                                )
                                Text(stringResource(R.string.ui_kroky_v_editoru),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.sp
                                )
                            }
                            Column {
                                Text(
                                    "${scheduledList.size}",
                                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily),
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                                Text(stringResource(R.string.ui_v_kalendari),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.sp
                                )
                            }
                            Column {
                                Text(
                                    head?.let { "Verze ${it.revision}" } ?: tr("Prázdný", "Empty"),
                                    style = MaterialTheme.typography.titleMedium.copy(fontFamily = JetBrainsMonoFamily),
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (proposals.isNotEmpty()) Color(0xFFF59E0B) else Color(0xFFA855F7)
                                )
                                Text(
                                    if (proposals.isNotEmpty()) tr("${proposals.size} NÁVRHŮ ČEKÁ", "${proposals.size} PROPOSALS WAITING") else tr("STAV PLÁNU", "PLAN STATUS"),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(14.dp))

        // „Dnešní trénink“: návrh podle poslední aktivity, času od ní a stavu po noci
        dailyTraining?.let { training ->
            val planned = scheduledList.firstOrNull { it.id == (training as? DailyTraining.Result.Advice)?.planned?.id }
            val watch = WatchDelivery(
                account = garminConnected && planId != null, direct = watchNearby && planId != null, busy = busy, state = sending, planned = planned,
                record = planned?.let { exportRecords[it.id]?.movedTo(it.date) },
                onSend = { vm.sendToday(it, today) }, onSendPlanned = vm::sendPlanned, onAccount = vm::sendViaAccount, onDecline = vm::declineAccount,
            )
            AskForAccount(watch)
            DailyTrainingCard(training, java.time.ZoneId.of(sl.settings.zoneId), today, thresholds, watch, onOpenActivity, { change -> sl.settings.illness = change(sl.settings.illness) }) { suggested ->
                draft = suggested
                dayText = today.toString()
                scope.launch { editorPosition.bringIntoView() }
            }
            Spacer(Modifier.height(14.dp))
        }

        val runs by vm.runs.collectAsStateWithLifecycle()
        if (runs.isNotEmpty()) {
            RunRecordsCard(runs, thresholds.pace, onOpenActivity)
            Spacer(Modifier.height(14.dp))
        }

        // 2. Fotografické rychlé šablony (1-Tap Presets)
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
            PresetRow(row, draft, thresholds) { draft = it }
            Spacer(Modifier.height(10.dp))
        }
        ThresholdsRow(thresholds, onEdit = { editingThresholds = true })
        UserTemplatesRow(userTemplates, onLoad = { draft = WorkoutDraft(it) }, onDelete = { vm.deleteTemplate(it.id) })

        Spacer(Modifier.height(16.dp))

        // 3. Editor struktury tréninku (Obsidian Glass)
        Card(
            shape = RoundedCornerShape(24.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF090F1A)),
            border = BorderStroke(
                1.dp,
                Brush.horizontalGradient(
                    listOf(
                        activeHeroAccent.copy(alpha = 0.45f),
                        Color.White.copy(alpha = 0.12f),
                        Color(0xFF1B2B3D)
                    )
                )
            ),
            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(editorPosition)
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(stringResource(R.string.ui_editor_struktury_jednotky),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = activeHeroAccent,
                    letterSpacing = 1.1.sp
                )

                Spacer(Modifier.height(10.dp))
                val recent = remember(head, userTemplates) { recentExercises(scheduledList.sortedByDescending { it.date }.map { it.workout } + userTemplates.mapNotNull { TrainingViewModel.templateWorkout(it) }) }
                WorkoutEditor(draft, thresholds, recent) { draft = it }

                Spacer(Modifier.height(14.dp))
                Text(tr("Na který den", "For which day"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = Color.White)
                WorkoutDayPicker(day, today) { dayText = it.toString() }
                if (day.isBefore(today)) Text(stringResource(R.string.ui_poznamka_zvolene_datum_je_v_minulosti), style = MaterialTheme.typography.labelSmall, color = Color(0xFFF59E0B))
                Button(
                    enabled = draft.valid && planId != null && !busy,
                    onClick = { vm.saveToPlan(draft.workout, day.toString()) },
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    shape = RoundedCornerShape(12.dp),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp)
                ) {
                    Text(stringResource(R.string.ui_ulozit_do_planu), fontWeight = FontWeight.Bold)
                }
                TextButton(enabled = draft.valid, onClick = { vm.saveTemplate(draft.workout) }) {
                    Text(stringResource(R.string.plans_template_save), color = Color(0xFF94A3B8))
                }
                ButtonNote(stringResource(R.string.note_training_save))

                status?.let {
                    Spacer(Modifier.height(8.dp))
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.CheckCircle, contentDescription = null, tint = Color(0xFF10B981), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF10B981))
                    }
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        // 4. Naplánované tréninky & Garmin Export
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.ui_naplanovane_jednotky_v_kalendari),
                style = MaterialTheme.typography.labelSmall,
                fontWeight = FontWeight.Bold,
                color = Color(0xFF94A3B8),
                letterSpacing = 1.1.sp
            )
            head?.let {
                Text(
                    tr("VERZE ${it.revision}", "VERSION ${it.revision}"),
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                    fontWeight = FontWeight.Bold,
                    color = Color(0xFF2DD4BF),
                    fontSize = 10.sp
                )
            }
        }
        Spacer(Modifier.height(8.dp))

        if (scheduledList.isEmpty()) {
            Surface(
                shape = RoundedCornerShape(20.dp),
                color = Color(0xFF090F1A),
                border = BorderStroke(1.dp, Color(0xFF1A2838)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    Modifier.padding(18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(Icons.Outlined.CalendarToday, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(24.dp))
                    Spacer(Modifier.height(6.dp))
                    Text(stringResource(R.string.ui_plan_je_zatim_prazdny), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
                    Text(stringResource(R.string.ui_ulozte_pripravenou_sablonu_vyse_do_kalendare), style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
                }
            }
        } else {
            ButtonNote(stringResource(R.string.note_export_garmin))
            scheduledList.forEach { sw ->
                val stored = exportRecords[sw.id]
                // Trénink přesunutý v plánu: starý stav kalendáře neplatí, dokud se znovu neexportuje (ExportRecord.movedTo).
                val rec = stored?.movedTo(sw.date)
                val swAccent = sw.workout.look().accent
                val swArt = sw.workout.look().art

                Card(
                    shape = RoundedCornerShape(20.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF080E18)),
                    border = BorderStroke(1.dp, swAccent.copy(alpha = 0.40f)),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                ) {
                    Box(Modifier.fillMaxWidth()) {
                        ArtworkImage(
                            res = swArt,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.matchParentSize(),
                            alpha = 0.42f
                        )
                        Canvas(Modifier.matchParentSize()) {
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    listOf(Color(0xE6060B14), Color(0xB3070D17), Color(0x88070D17))
                                )
                            )
                        }
                        Column(Modifier.padding(15.dp)) {
                            ContentWithActions(
                                Modifier.fillMaxWidth(),
                                below = Alignment.Start,
                                rowSpacing = 6.dp,
                                actions = {
                                    Box(
                                        Modifier
                                            .clip(RoundedCornerShape(8.dp))
                                            .background(Color(0xCC0D1826))
                                            .border(BorderStroke(1.dp, swAccent.copy(alpha = 0.35f)), RoundedCornerShape(8.dp))
                                            .padding(horizontal = 8.dp, vertical = 4.dp)
                                    ) {
                                        Text(
                                            Labels.export(rec?.level ?: ExportLevel.LOCAL_ONLY),
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = swAccent,
                                            fontWeight = FontWeight.Bold,
                                            fontSize = 10.sp
                                        )
                                    }
                                },
                            ) {
                                Column {
                                    FlowRow(
                                        itemVerticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                                    ) {
                                        Icon(
                                            imageVector = sw.workout.look().icon,
                                            contentDescription = null,
                                            tint = swAccent,
                                            modifier = Modifier.size(14.dp)
                                        )
                                        Text(
                                            fmt.date(sw.date),
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                            fontWeight = FontWeight.ExtraBold,
                                            color = swAccent
                                        )
                                        Text(
                                            "· " + pluralStringResource(R.plurals.ui2_steps, sw.workout.nodes.size, sw.workout.nodes.size),
                                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFamily),
                                            color = Color(0xFFCBD5E1)
                                        )
                                    }
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        sw.workout.name,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                }
                            }

                            rec?.let {
                                if (it.blocked) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(stringResource(R.string.ui_vysledek_nejasny_nutno_overit_v_garmin),
                                        color = MaterialTheme.colorScheme.error,
                                        style = MaterialTheme.typography.bodySmall
                                    )
                                }
                                // Požádat Garmin o předání ještě neznamená, že trénink v hodinkách je.
                                (it.message ?: ExportRunner.DEVICE_SYNC_HINT.takeIf { _ -> it.level == ExportLevel.DEVICE_REQUESTED })?.let { m ->
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        if (m == ExportRunner.DEVICE_SYNC_HINT) stringResource(R.string.garmin_export_device_sync_hint) else m,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = Color(0xFFCBD5E1),
                                    )
                                }
                            }
                            GarminCalendarHintText(GarminCalendarHint.of(stored, sw.date))

                            Spacer(Modifier.height(10.dp))

                            // Zablokovaný záznam se nesmí stát slepou uličkou: tlačítko stav nejdřív jen čtením ověří
                            // a teprve při jednoznačném výsledku pokračuje (ExportRunner.resolveUncertain).
                            OutlinedButton(
                                onClick = { vm.export(sw) },
                                enabled = !busy,
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, swAccent.copy(alpha = 0.60f))
                            ) {
                                Icon(Icons.Outlined.CloudUpload, contentDescription = null, tint = swAccent, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(
                                        if (rec?.blocked == true) R.string.garmin_export_recheck
                                        else R.string.ui_exportovat_do_garmin_connect_experimentalni,
                                    ),
                                    color = swAccent,
                                    fontWeight = FontWeight.Bold,
                                )
                            }
                            if (rec?.blocked == true) ButtonNote(stringResource(R.string.note_export_recheck))
                            OwnWorkoutActions(
                                sw, today, busy, inGarmin = stored?.garminWorkoutId != null,
                                onMove = { vm.moveWorkout(sw, it) }, onDelete = { vm.deleteWorkout(sw) },
                            )
                        }
                    }
                }
            }
        }

        TrainingCollaboration(collab, head, proposals, busy, today, draft.workout.takeIf { draft.valid }, onDecide = vm::decide)
    }

    if (editingThresholds) ThresholdsDialog(thresholds, { editingThresholds = false }) { pace, ftp -> vm.setThresholds(pace, ftp); editingThresholds = false }
}

/** Jedna vodorovná řada hotových tréninků. */
@Suppress("FunctionNaming")
@Composable
private fun PresetRow(presets: List<WorkoutTemplatePreset>, draft: WorkoutDraft, thresholds: AthleteThresholds, onPick: (WorkoutDraft) -> Unit) {
    Row(
        Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        presets.forEach { preset ->
            val isCurrentPreset = draft.workout.name == preset.preset.workoutName
            val target = preset.preset.target(thresholds)
            val cardScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            Card(
                shape = RoundedCornerShape(18.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF070D17)),
                border = BorderStroke(
                    if (isCurrentPreset) 1.5.dp else 1.dp,
                    Brush.horizontalGradient(
                        if (isCurrentPreset) {
                            listOf(preset.accent, Color.White.copy(alpha = 0.55f))
                        } else {
                            listOf(preset.accent.copy(alpha = 0.42f), Color(0xFF1E293B))
                        }
                    )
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
                        alpha = if (isCurrentPreset) 0.84f else 0.58f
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
                                presetSubtitle(preset, target),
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

private fun presetSubtitle(preset: WorkoutTemplatePreset, target: TargetSpec): String =
    if (target == TargetSpec.None) preset.plainSubtitle
    else "${preset.preset.kind.title} · ${WorkoutText.target(target).removePrefix(" @ ")}"
