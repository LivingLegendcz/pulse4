@file:OptIn(ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import app.pulse4.domain.tr
import app.pulse4.training.StepType
import app.pulse4.training.Workout
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.AthleteThresholds
import app.pulse4.ui.ExerciseForm
import app.pulse4.ui.NodePath
import app.pulse4.ui.WorkoutDraft
import app.pulse4.ui.WorkoutEstimate
import app.pulse4.ui.WorkoutText
import app.pulse4.ui.dates
import java.time.LocalDate
import kotlinx.coroutines.launch

private val EditorMuted = Color(0xFF94A3B8)
private val EditorRow = Color(0xFF0D1524)
private val RepeatAccent = Color(0xFFA855F7)

private fun StepType.accent() = when (this) {
    StepType.WARMUP -> Color(0xFFF59E0B)
    StepType.WORK -> Color(0xFF2DD4BF)
    StepType.REST, StepType.RECOVERY -> Color(0xFF38BDF8)
    StepType.COOLDOWN -> Color(0xFF94A3B8)
}

/** Který panel je otevřený: úprava uzlu na místě [at], nebo nový krok či cvik (do bloku [block], jinak na konec). */
private sealed interface Panel {
    data class Step(val at: NodePath? = null, val block: Int? = null) : Panel
    data class Exercise(val at: NodePath? = null, val block: Int? = null) : Panel
}

/**
 * Skládání tréninku: druh, název, přehled délky, kroky a tlačítka pro přidání. Každý krok se upraví klepnutím, počet
 * opakování se mění rovnou v bloku a podržením se krok přesune.
 */
@Suppress("FunctionNaming")
@Composable
internal fun WorkoutEditor(draft: WorkoutDraft, thresholds: AthleteThresholds, recent: List<WorkoutNode.Step>, onChange: (WorkoutDraft) -> Unit) {
    val scope = rememberCoroutineScope()
    val snackbar = LocalPulseSnackbar.current
    var panel by remember { mutableStateOf<Panel?>(null) }
    val kind = draft.workout.kind
    fun undoable(next: WorkoutDraft, message: String) {
        onChange(next)
        if (draft.workout.nodes.isNotEmpty() && next != draft) scope.launch { if (snackbar.offerUndo(message)) onChange(draft) }
    }
    WorkoutKindPicker(kind) { undoable(draft.kind(it), tr("Kroky předchozího tréninku smazány", "Steps of the previous workout deleted")) }
    OutlinedTextField(
        draft.workout.name, { onChange(draft.rename(it)) }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
        label = { Text(tr("Název tréninku", "Workout name")) }, singleLine = true,
    )
    WorkoutOverview(draft.workout, thresholds)
    if (draft.workout.nodes.isEmpty()) {
        Text(
            if (kind?.hasExercises == true) tr("Začněte cvikem, nebo si vezměte hotový trénink výše.", "Start with an exercise, or take a ready-made workout above.")
            else tr("Začněte rozcvičením, nebo si vezměte hotový trénink výše.", "Start with a warm-up, or take a ready-made workout above."),
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFF060B13)).padding(18.dp),
            style = MaterialTheme.typography.bodySmall, color = EditorMuted,
        )
    }
    MovableNodes(draft, onMove = { i, by -> onChange(draft.move(NodePath(i), by)) }) { i, node ->
        NodeCard(
            draft, i, node, onChange,
            onOpen = { path -> panel = if ((draft.at(path) as? WorkoutNode.Step ?: (node as? WorkoutNode.Repeat)?.steps?.first())?.exercise != null) Panel.Exercise(path) else Panel.Step(path) },
            onAdd = { exercise -> panel = if (exercise) Panel.Exercise(block = i) else Panel.Step(block = i) },
            onRemove = { undoable(draft.remove(it), tr("Smazáno", "Deleted")) },
        )
    }
    AddButtons(kind, onStep = { panel = Panel.Step() }, onExercise = { panel = Panel.Exercise() }, onInterval = { onChange(draft.addInterval()) })
    draft.issues.filter { it.path != "nodes" || draft.workout.nodes.isNotEmpty() }.map { it.message }.distinct().forEach {
        Text(it, Modifier.padding(top = 6.dp), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
    }
    when (val p = panel) {
        is Panel.Step -> StepSheet(p.at?.let(draft::at) as? WorkoutNode.Step, kind, draft.workout.nodes.isEmpty(), { panel = null }) { s ->
            onChange(if (p.at != null) draft.set(p.at, s) else if (p.block != null) draft.addTo(p.block, s) else draft.add(s))
            panel = null
        }
        is Panel.Exercise -> ExerciseSheet(p.at?.let(draft::at)?.let { ExerciseForm.of(it, p.at.child != null) }, kind, p.block != null || p.at?.child != null, recent, { panel = null }) { n, more ->
            onChange(if (p.at != null) draft.set(p.at, n) else if (p.block != null && n is WorkoutNode.Step) draft.addTo(p.block, n) else draft.add(n))
            if (!more) panel = null
        }
        null -> Unit
    }
}

/** Délka tréninku slovy a sloupec za každý krok: šířka je čas, výška náročnost. */
@Suppress("FunctionNaming")
@Composable
private fun WorkoutOverview(workout: Workout, thresholds: AthleteThresholds) {
    val estimate = remember(workout, thresholds) { WorkoutEstimate.of(workout, thresholds) }
    if (estimate.bars.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
        estimate.text?.let { Text(it, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White) }
        val total = estimate.bars.sumOf { it.seconds }.coerceAtLeast(1)
        Canvas(Modifier.fillMaxWidth().height(CHART_DP.dp).padding(top = 6.dp)) {
            var x = 0f
            val gap = if (estimate.bars.size > MANY_BARS) 0f else 1.dp.toPx()
            estimate.bars.forEach { bar ->
                val width = size.width * bar.seconds / total
                val height = size.height * bar.type.effort()
                drawRoundRect(bar.type.accent(), Offset(x, size.height - height), Size((width - gap).coerceAtLeast(1f), height), CornerRadius(2.dp.toPx()))
                x += width
            }
        }
    }
}

private fun StepType.effort() = when (this) {
    StepType.WORK -> 1f
    StepType.WARMUP -> 0.5f
    StepType.COOLDOWN -> 0.4f
    StepType.RECOVERY -> 0.3f
    StepType.REST -> 0.15f
}

/** Karty kroků, které jdou podržením a tažením přeskládat. */
@Suppress("FunctionNaming")
@Composable
private fun MovableNodes(draft: WorkoutDraft, onMove: (Int, Int) -> Unit, card: @Composable (Int, WorkoutNode) -> Unit) {
    val heights = remember { mutableStateMapOf<Int, Int>() }
    var dragged by remember { mutableIntStateOf(-1) }
    var offset by remember { mutableFloatStateOf(0f) }
    val move by rememberUpdatedState(onMove)
    val count by rememberUpdatedState(draft.workout.nodes.size)
    Column(
        Modifier.pointerInput(Unit) {
            detectDragGesturesAfterLongPress(
                onDragStart = { start ->
                    var y = start.y
                    dragged = (0 until count).firstOrNull { i -> (heights[i] ?: 0).let { h -> (y < h).also { y -= h } } } ?: -1
                    offset = 0f
                },
                onDragEnd = { dragged = -1 }, onDragCancel = { dragged = -1 },
            ) { change, by ->
                if (dragged < 0) return@detectDragGesturesAfterLongPress
                change.consume()
                offset += by.y
                val side = if (offset > 0) 1 else -1
                val neighbour = heights[dragged + side]?.takeIf { dragged + side in 0 until count } ?: return@detectDragGesturesAfterLongPress
                if (offset * side > neighbour / 2) {
                    // Výšky se prohodí hned, aby další pohyb nečekal na nové rozložení.
                    heights[dragged + side] = heights[dragged] ?: neighbour
                    heights[dragged] = neighbour
                    move(dragged, side)
                    dragged += side
                    offset -= side * neighbour
                }
            }
        },
    ) {
        draft.workout.nodes.forEachIndexed { i, node ->
            val lifted = i == dragged
            Box(Modifier.zIndex(if (lifted) 1f else 0f).graphicsLayer { translationY = if (lifted) offset else 0f; alpha = if (lifted) LIFTED else 1f }.onSizeChanged { heights[i] = it.height }.padding(vertical = 4.dp)) { card(i, node) }
        }
    }
}

/** Karta uzlu: krok, série jednoho cviku na jednom řádku, nebo blok s vnořenými kroky. */
@Suppress("FunctionNaming")
@Composable
private fun NodeCard(draft: WorkoutDraft, i: Int, node: WorkoutNode, onChange: (WorkoutDraft) -> Unit, onOpen: (NodePath) -> Unit, onAdd: (Boolean) -> Unit, onRemove: (NodePath) -> Unit) {
    val block = (node as? WorkoutNode.Repeat)?.takeIf { ExerciseForm.of(it) == null }
    val accent = if (block != null) RepeatAccent else if (node is WorkoutNode.Step) node.stepType.accent() else StepType.WORK.accent()
    val exercises = draft.workout.kind?.hasExercises == true
    fun menu(path: NodePath, siblings: Int): List<Pair<String, () -> Unit>> {
        val at = path.child ?: path.node
        return listOfNotNull(
            (tr("Posunout nahoru", "Move up") to { onChange(draft.move(path, -1)) }).takeIf { at > 0 },
            (tr("Posunout dolů", "Move down") to { onChange(draft.move(path, 1)) }).takeIf { at < siblings - 1 },
            tr("Duplikovat", "Duplicate") to { onChange(draft.duplicate(path)) },
            (tr("Opakovat víckrát", "Repeat more times") to { onChange(draft.wrap(i)) }).takeIf { path.child == null && node is WorkoutNode.Step },
            (tr("Přidat další cvik do série", "Add another exercise to the set") to { onAdd(true) }).takeIf { path.child == null && node is WorkoutNode.Repeat && exercises },
            tr("Smazat", "Delete") to { onRemove(path) },
        )
    }
    val path = NodePath(i)
    Surface(shape = RoundedCornerShape(15.dp), color = EditorRow, border = BorderStroke(1.dp, accent.copy(alpha = 0.38f)), modifier = Modifier.fillMaxWidth()) {
        if (block == null) {
            val step = if (node is WorkoutNode.Repeat) node.steps.first() else node as WorkoutNode.Step
            NodeRow(accent, WorkoutText.title(step), if (node is WorkoutNode.Repeat) WorkoutText.sets(node) else WorkoutText.detail(step), menu(path, draft.workout.nodes.size)) { onOpen(path) }
        } else Column(Modifier.padding(bottom = 4.dp)) {
            Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(WorkoutText.repeats(block), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = accent)
                IconButton({ onChange(draft.repeats(i, block.count - 1)) }, enabled = block.count > WorkoutDraft.REPEATS.first) { Icon(Icons.Outlined.Remove, tr("Méně opakování", "Fewer repeats"), tint = accent) }
                IconButton({ onChange(draft.repeats(i, block.count + 1)) }, enabled = block.count < WorkoutDraft.REPEATS.last) { Icon(Icons.Outlined.Add, tr("Více opakování", "More repeats"), tint = accent) }
                NodeMenu(menu(path, draft.workout.nodes.size))
            }
            block.steps.forEachIndexed { j, s -> NodeRow(s.stepType.accent(), WorkoutText.title(s), WorkoutText.detail(s), menu(NodePath(i, j), block.steps.size), inset = true) { onOpen(NodePath(i, j)) } }
            FlowRow(Modifier.padding(start = 14.dp)) {
                if (exercises) TextButton({ onAdd(true) }) { Text(tr("+ Cvik", "+ Exercise"), color = accent) }
                TextButton({ onAdd(false) }) { Text(tr("+ Krok", "+ Step"), color = accent) }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun NodeRow(accent: Color, title: String, detail: String, menu: List<Pair<String, () -> Unit>>, inset: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClickLabel = tr("Upravit", "Edit"), onClick = onClick).padding(start = if (inset) 24.dp else 12.dp, top = 4.dp, bottom = 4.dp, end = 2.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(Modifier.size(9.dp).background(accent, CircleShape))
        Column(Modifier.weight(1f).padding(vertical = 5.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
        }
        NodeMenu(menu)
    }
}

@Suppress("FunctionNaming")
@Composable
private fun NodeMenu(items: List<Pair<String, () -> Unit>>) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(Icons.Outlined.MoreVert, tr("Další možnosti", "More options"), tint = EditorMuted) }
        DropdownMenu(open, { open = false }) { items.forEach { (label, action) -> DropdownMenuItem({ Text(label) }, { open = false; action() }) } }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun AddButtons(kind: WorkoutKind?, onStep: () -> Unit, onExercise: () -> Unit, onInterval: () -> Unit) {
    val exercises = kind?.hasExercises == true
    // U síly, jógy a mobility se skládají série a polohy, opakovaný blok bez cviku by tam jen překážel.
    val intervals = !exercises || kind == WorkoutKind.CARDIO || kind == WorkoutKind.HIIT
    FitColumns(Modifier.padding(top = 8.dp), minColumnWidth = 96.dp) {
        if (exercises) AddButton(tr("Cvik", "Exercise"), StepType.WORK.accent(), onExercise)
        AddButton(tr("Krok", "Step"), if (exercises) EditorMuted else StepType.WORK.accent(), onStep)
        if (intervals) AddButton(tr("Intervaly", "Intervals"), RepeatAccent, onInterval)
    }
    ButtonNote(
        listOfNotNull(
            if (exercises) tr("Cvik má série, váhu a pauzu, krok je třeba rozcvičení.", "An exercise has sets, weight and rest, a step is for example a warm-up.") else tr("Krok je jeden úsek, třeba rozklusání.", "A step is one segment, for example an easy jog."),
            if (intervals) tr("Intervaly přidají rychlý úsek s volnem, čtyřikrát.", "Intervals add a fast segment with an easy one, four times.") else null,
            tr("Klepnutím cokoli upravíte, podržením přesunete.", "Tap anything to edit it, hold it to move it."),
        ).joinToString(" "),
    )
}

@Suppress("FunctionNaming")
@Composable
private fun AddButton(label: String, accent: Color, onClick: () -> Unit) = OutlinedButton(
    onClick, Modifier.fillMaxWidth(), shape = RoundedCornerShape(12.dp), border = BorderStroke(1.dp, accent.copy(alpha = 0.6f)),
) {
    Icon(Icons.Outlined.Add, contentDescription = null, tint = accent, modifier = Modifier.size(16.dp))
    Text(label, Modifier.padding(start = 4.dp), color = accent, fontWeight = FontWeight.Bold)
}

/** Den tréninku: nejbližší dny jedním klepnutím, ostatní v kalendáři. */
@Suppress("FunctionNaming")
@Composable
internal fun WorkoutDayPicker(day: LocalDate, today: LocalDate, onPick: (LocalDate) -> Unit) {
    val context = LocalContext.current
    val near = (0L..NEAR_DAYS).map(today::plusDays)
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        near.forEachIndexed { i, d ->
            val label = when (i) { 0 -> tr("Dnes", "Today"); 1 -> tr("Zítra", "Tomorrow"); else -> d.format(dates("EEE d. M.", "EEE, MMM d")) }
            FilterChip(d == day, { onPick(d) }, { Text(label) })
        }
        FilterChip(day !in near, { pickPlanDate(context, day, onPick) }, { Text(if (day in near) tr("Jiný den", "Another day") else day.format(dates("EEE d. M. yyyy", "EEE, MMM d, yyyy"))) })
    }
}

private const val CHART_DP = 44
private const val MANY_BARS = 60
private const val LIFTED = 0.85f
private const val NEAR_DAYS = 4L
