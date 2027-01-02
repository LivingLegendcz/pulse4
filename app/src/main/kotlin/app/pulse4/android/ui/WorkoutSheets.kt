@file:OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)

package app.pulse4.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.Bolt
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedIconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text as MaterialText
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Velocity
import androidx.compose.ui.unit.dp
import app.pulse4.domain.tr
import app.pulse4.figure.Effect
import app.pulse4.figure.Muscle
import app.pulse4.training.Exercise
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.StepType
import app.pulse4.training.WorkoutKind
import app.pulse4.training.WorkoutNode
import app.pulse4.ui.Equipment
import app.pulse4.ui.ExerciseForm
import app.pulse4.ui.ExerciseNeed
import app.pulse4.ui.ExerciseSearch
import app.pulse4.ui.PaceInput
import app.pulse4.ui.StepForm
import app.pulse4.ui.StepForm.End
import app.pulse4.ui.StepForm.Field
import app.pulse4.ui.StepForm.Goal
import app.pulse4.ui.WorkoutText
import app.pulse4.ui.dynamic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val SheetText = Color(0xFFCBD5E1)
private val SheetMuted = Color(0xFF94A3B8)
private val SheetGood = Color(0xFF2DD4BF)
private val Dynamic = Color(0xFFC4B5FD)

/** Panel vysouvaný zdola: nadpis, obsah a tlačítka, která zůstávají vidět i při rolování a s klávesnicí. */
@Suppress("FunctionNaming")
@Composable
internal fun EditorSheet(title: String, onDismiss: () -> Unit, tall: Boolean = false, actions: (@Composable () -> Unit)? = null, content: @Composable ColumnScope.() -> Unit) {
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true), containerColor = Color(0xFF0A101B), contentColor = SheetText) {
        Column((if (tall) Modifier.fillMaxHeight(TALL) else Modifier).fillMaxWidth().imePadding().navigationBarsPadding().padding(horizontal = 18.dp)) {
            Text(title, Modifier.padding(bottom = 10.dp), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Column(Modifier.weight(1f, fill = tall).nestedScroll(remember { SheetFlingGuard() }), content = content)
            actions?.let { Column(Modifier.padding(vertical = 10.dp)) { it() } }
        }
    }
}

/**
 * Setrvačnost, která zbude po dojetí seznamu na kraj, by rozkmitala celý panel a seznam by skákal.
 * Panel ji dostane jen tehdy, když ho za seznam opravdu táhne prst dolů.
 */
internal class SheetFlingGuard : NestedScrollConnection {
    private var pulled = false

    override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
        if (source == NestedScrollSource.UserInput && available.y > 0f) pulled = true
        return Offset.Zero
    }

    override suspend fun onPostFling(consumed: Velocity, available: Velocity): Velocity {
        val toSheet = pulled && available.y > 0f
        pulled = false
        return if (toSheet) Velocity.Zero else Velocity(0f, available.y)
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Section(text: String) =
    Text(text, Modifier.padding(top = 14.dp, bottom = 4.dp), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = Color.White)

/** Řada voleb, z nichž platí jedna. */
@Suppress("FunctionNaming")
@Composable
private fun <T> Choices(options: List<Pair<T, String>>, selected: T?, onPick: (T) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) { options.forEach { (value, label) -> FilterChip(value == selected, { onPick(value) }, { Text(label) }) } }

@Suppress("FunctionNaming")
@Composable
private fun NumberField(value: String, label: String, ok: Boolean, modifier: Modifier, unit: String? = null, decimal: Boolean = false, onChange: (String) -> Unit) = OutlinedTextField(
    value, { t -> onChange(t.filter { it.isDigit() || decimal && (it == ',' || it == '.') }.take(MAX_CHARS)) }, modifier,
    label = { Text(label) }, suffix = unit?.let { { Text(it, color = SheetMuted) } }, isError = !ok, singleLine = true,
    keyboardOptions = KeyboardOptions(keyboardType = if (decimal) KeyboardType.Decimal else KeyboardType.Number),
)

/** Minuty a sekundy ve dvou polích, takže stačí číselná klávesnice a nic se nepřepočítává z hlavy. */
@Suppress("FunctionNaming")
@Composable
private fun ClockFields(label: String, minutes: String, seconds: String, ok: Boolean, unit: String, onChange: (String, String) -> Unit) = Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    NumberField(minutes, label, ok, Modifier.weight(1f), "min") { onChange(it, seconds) }
    NumberField(seconds, tr("Sekundy", "Seconds"), ok, Modifier.weight(1f), unit) { onChange(minutes, it.take(2)) }
}

/** Jeden krok; [initial] je krok, který se upravuje, `null` přidává nový ([first] v prázdném tréninku začne rozcvičením). */
@Suppress("FunctionNaming")
@Composable
internal fun StepSheet(initial: WorkoutNode.Step?, kind: WorkoutKind?, first: Boolean, onDismiss: () -> Unit, onOk: (WorkoutNode.Step) -> Unit) {
    var form by remember { mutableStateOf(initial?.let { StepForm.of(kind, it) } ?: StepForm.new(kind, first)) }
    EditorSheet(
        if (initial == null) tr("Nový krok", "New step") else tr("Upravit krok", "Edit step"), onDismiss,
        actions = { Button({ onOk(form.build()) }, Modifier.fillMaxWidth(), enabled = form.ready) { Text(if (initial == null) tr("Přidat krok", "Add step") else tr("Hotovo", "Done"), fontWeight = FontWeight.Bold) } },
    ) {
        Column(Modifier.verticalScroll(rememberScrollState())) {
            Choices(StepType.entries.map { it to WorkoutText.stepType(it).replaceFirstChar(Char::uppercase) }, form.type) { form = form.copy(type = it) }
            Section(tr("Krok skončí", "The step ends"))
            Choices(StepForm.ends(kind).map { it to it.title() }, form.end) { form = form.end(it) }
            if (form.end == End.LAP) ButtonNote(tr("Krok trvá, dokud na hodinkách sami nestisknete tlačítko Lap. Hodí se, když předem nevíte, jak dlouho to bude.", "The step lasts until you press the Lap button on the watch. Useful when you do not know the length in advance."))
            if (form.linked) ButtonNote(tr("Zadejte dvě hodnoty a třetí se dopočítá. Samotná vzdálenost nebo čas stačí také.", "Enter two values and the third is calculated. A distance or a time alone is enough too."))
            if (form.end == End.DISTANCE || form.linked) DistanceEntry(form) { form = it }
            if (form.end == End.TIME || form.linked) TimeEntry(form) { form = it }
            GoalEntry(form) { form = it }
        }
    }
}

private fun End.title() = when (this) {
    End.DISTANCE -> tr("Po vzdálenosti", "After a distance")
    End.TIME -> tr("Po čase", "After a time")
    End.LAP -> tr("Tlačítkem Lap", "With the Lap button")
}

private fun StepForm.label(f: Field, name: String) = if (computed == f) tr("$name (dopočítáno)", "$name (calculated)") else name

@Suppress("FunctionNaming")
@Composable
private fun DistanceEntry(form: StepForm, onChange: (StepForm) -> Unit) {
    Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        NumberField(form.distance, form.label(Field.DISTANCE, tr("Vzdálenost", "Distance")), form.distanceOk, Modifier.weight(1f), decimal = true) { onChange(form.distance(it)) }
        Choices(listOf(true to "km", false to "m"), form.inKm) { onChange(form.unit(it)) }
    }
    if (form.end == End.DISTANCE) QuickPicks(
        when (form.kind) {
            WorkoutKind.SWIM -> listOf(50, 100, 200, 400)
            WorkoutKind.RIDE -> listOf(1000, 5000, 10_000, 20_000)
            else -> listOf(200, 400, 1000, 5000)
        },
        { if (it < M_PER_KM) "$it m" else "${it / M_PER_KM} km" },
    ) { onChange(if (it < M_PER_KM) form.distance("$it", false) else form.distance("${it / M_PER_KM}", true)) }
    if (form.kind == WorkoutKind.SWIM) ButtonNote(tr("Počítá se s bazénem 25 m, vzdálenost musí být jeho násobek.", "A 25 m pool is assumed, the distance must be a multiple of it."))
}

@Suppress("FunctionNaming")
@Composable
private fun TimeEntry(form: StepForm, onChange: (StepForm) -> Unit) {
    Column(Modifier.padding(top = 8.dp)) {
        ClockFields(form.label(Field.TIME, tr("Čas", "Time")), form.minutes, form.seconds, form.timeOk, "s") { m, s -> onChange(form.time(m, s)) }
        if (form.end == End.TIME) QuickPicks(listOf(30, 60, 180, 300, 600, 1200), ::clock) { onChange(form.time(it)) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun QuickPicks(values: List<Int>, label: (Int) -> String, onPick: (Int) -> Unit) =
    FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) { values.forEach { v -> TextButton({ onPick(v) }) { Text(label(v), color = SheetGood) } } }

private fun clock(s: Int) = if (s < S_PER_MIN) "$s s" else if (s % S_PER_MIN == 0) "${s / S_PER_MIN} min" else PaceInput.format(s)

/** Co mají hodinky během kroku hlídat; všechno je nepovinné. */
@Suppress("FunctionNaming")
@Composable
private fun GoalEntry(form: StepForm, onChange: (StepForm) -> Unit) {
    val goals = StepForm.goals(form.kind)
    val goal = form.goal ?: return
    val linked = goal == Goal.PACE && form.linked
    // Tempo patří ke vzdálenosti a času nad ním, jiný cíl má vlastní oddíl; volby stojí v obou případech u hodnot.
    if (!linked) Section(tr("Hodinky hlídají (nepovinné)", "The watch checks (optional)"))
    if (goal == Goal.PACE) {
        Column(Modifier.padding(top = 8.dp)) {
            val (min, sec) = form.pace.split(':').let { it[0] to it.getOrElse(1) { "" } }
            ClockFields(form.label(Field.PACE, tr("Tempo", "Pace")), min, sec, form.paceOk, "s /km") { m, s -> onChange(form.pace(if (m.isBlank() && s.isBlank()) "" else "$m:$s")) }
        }
        form.paceRange?.let { r ->
            Choices((listOf(3, 5, 10, 15) + form.tolerance).distinct().sorted().map { it to "± $it s" }, form.tolerance) { onChange(form.copy(tolerance = it)) }
            ButtonNote(tr("Hodinky se ozvou, když poběžíte mimo ${PaceInput.format(r.minSecPerKm)} až ${PaceInput.format(r.maxSecPerKm)} na kilometr.", "The watch alerts you outside ${PaceInput.format(r.minSecPerKm)} to ${PaceInput.format(r.maxSecPerKm)} per kilometre."))
        }
    } else {
        val (name, unit) = when (goal) {
            Goal.HEART -> tr("Tep", "Heart rate") to tr("tepů/min", "bpm")
            Goal.POWER -> tr("Výkon", "Power") to "W"
            else -> tr("Kadence", "Cadence") to if (form.kind == WorkoutKind.RIDE) tr("ot./min", "rpm") else tr("kroků/min", "spm")
        }
        FitColumns(minColumnWidth = 130.dp) {
            NumberField(form.from, tr("$name od", "$name from"), form.goalOk, Modifier.fillMaxWidth(), unit) { onChange(form.copy(from = it)) }
            NumberField(form.to, tr("$name do", "$name to"), form.goalOk, Modifier.fillMaxWidth(), unit) { onChange(form.copy(to = it)) }
        }
    }
    if (goals.size > 1) {
        if (linked) Section(tr("Hodinky hlídají", "The watch checks"))
        Choices(goals.map { it to it.title() }, goal) { onChange(form.goal(it)) }
    }
}

private fun Goal.title() = when (this) {
    Goal.PACE -> tr("Tempo", "Pace")
    Goal.HEART -> tr("Tep", "Heart rate")
    Goal.POWER -> tr("Výkon", "Power")
    Goal.CADENCE -> tr("Kadence", "Cadence")
}

/**
 * Cvik: nejdřív se najde v katalogu, potom opakování, váha, série a pauza. U úpravy ([initial]) se začíná hodnotami.
 * [onOk] dostane i to, jestli má panel nabídnout rovnou další cvik.
 */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseSheet(initial: ExerciseForm?, kind: WorkoutKind?, inBlock: Boolean, recent: List<WorkoutNode.Step>, own: Equipment, onDismiss: () -> Unit, onOk: (WorkoutNode, more: Boolean) -> Unit) {
    var form by remember { mutableStateOf(initial) }
    var picking by remember { mutableStateOf(initial == null) }
    val current = form
    if (picking || current == null) {
        ExercisePicker(ExerciseSearch.groupFor(kind), recent, own, onDismiss) { picked ->
            // Při výměně cviku zůstanou série a pauza, které už člověk nastavil.
            form = current?.let { picked.copy(sets = it.sets, rest = it.rest, inBlock = it.inBlock) } ?: picked.copy(inBlock = inBlock)
            picking = false
        }
        return
    }
    val new = initial == null
    val entry = remember(current.category, current.name) { ExerciseCatalog.find(Exercise(current.category, current.name)) }
    var showing by remember { mutableStateOf(false) }
    if (showing) entry?.let { ExerciseDetailSheet(it, { showing = false }) }
    EditorSheet(current.title, onDismiss, actions = {
        FitColumns(minColumnWidth = 140.dp) {
            if (new) TextButton({ onOk(current.build(), true); form = null; picking = true }, Modifier.fillMaxWidth(), enabled = current.ready) { Text(tr("Přidat a vybrat další", "Add and pick another"), color = SheetGood) }
            Button({ onOk(current.build(), false) }, Modifier.fillMaxWidth(), enabled = current.ready) { Text(if (new) tr("Přidat cvik", "Add exercise") else tr("Hotovo", "Done"), fontWeight = FontWeight.Bold) }
        }
    }) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Choices(listOf(false to tr("Na opakování", "By reps"), true to tr("Na čas", "By time")), current.timed) { form = current.timed(it) }
                TextButton({ picking = true }) { Text(tr("Změnit cvik", "Change exercise"), color = SheetGood) }
                entry?.let { TextButton({ showing = true }) { Text(tr("Svaly a provedení", "Muscles and technique"), color = SheetGood) } }
            }
            if (!inBlock) Stepper(tr("Série", "Sets"), current.sets, current.setsOk, 1.0) { form = current.copy(sets = it) }
            if (current.timed) Stepper(tr("Délka (s)", "Length (s)"), current.amount, current.amountOk, 5.0) { form = current.copy(amount = it) }
            else Stepper(tr("Opakování", "Reps"), current.amount, current.amountOk, 1.0) { form = current.copy(amount = it) }
            Stepper(tr("Váha (kg), nepovinná", "Weight (kg), optional"), current.weight, current.weightOk, 2.5) { form = current.copy(weight = it) }
            val weights = remember(entry, own) { entry?.let { own.copy(limited = true).weights(ExerciseNeed.of(it)) }.orEmpty() }
            if (weights.isNotEmpty()) QuickPicks(weights, { tr("mám ${ExerciseForm.kilograms(it)} kg", "own ${ExerciseForm.kilograms(it)} kg") }) { form = current.copy(weight = ExerciseForm.kilograms(it)) }
            if (!current.single) {
                Stepper(tr("Pauza po sérii (s)", "Rest after a set (s)"), current.rest, current.restOk, 15.0) { form = current.copy(rest = it) }
                QuickPicks(listOf(30, 60, 90, 120, 180), ::clock) { form = current.copy(rest = "$it") }
            }
        }
    }
}

/** Číslo s tlačítky minus a plus; jde do něj i napsat. */
@Suppress("FunctionNaming")
@Composable
private fun Stepper(label: String, value: String, ok: Boolean, step: Double, onChange: (String) -> Unit) {
    fun by(delta: Double) = onChange(ExerciseForm.stepped(value, delta))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedIconButton({ by(-step) }) { Icon(Icons.Outlined.Remove, tr("Ubrat: $label", "Less: $label"), tint = SheetText) }
        NumberField(value, label, ok, Modifier.weight(1f), decimal = step % 1.0 != 0.0, onChange = onChange)
        OutlinedIconButton({ by(step) }) { Icon(Icons.Outlined.Add, tr("Přidat: $label", "More: $label"), tint = SheetText) }
    }
}

/** Hledání cviku. Bez dotazu nabídne naposledy použité i s jejich hodnotami a běžné cviky. */
@Suppress("FunctionNaming")
@Composable
private fun ExercisePicker(start: ExerciseGroup?, recent: List<WorkoutNode.Step>, equipment: Equipment, onDismiss: () -> Unit, onPick: (ExerciseForm) -> Unit) {
    var text by remember { mutableStateOf("") }
    var group by remember { mutableStateOf(start) }
    var shown by remember { mutableStateOf<ExerciseCatalog.Entry?>(null) }
    var onlyOwn by remember { mutableStateOf(equipment.limited) }
    val own = equipment.copy(limited = onlyOwn)
    LaunchedEffect(Unit) { withContext(Dispatchers.Default) { ExerciseSearch.warmUp() } }
    val found by produceState<List<ExerciseCatalog.Entry>?>(null, text, group, own) { value = withContext(Dispatchers.Default) { ExerciseSearch.find(text, group, own = own) } }
    val list = rememberLazyListState()
    // Nový výběr se čte od začátku, ne z místa, kde skončil ten předchozí.
    LaunchedEffect(found) { list.scrollToItem(0) }
    EditorSheet(tr("Vyberte cvik", "Pick an exercise"), onDismiss, tall = true) {
        OutlinedTextField(
            text, { text = it }, Modifier.fillMaxWidth(), label = { Text(tr("Hledat cvik nebo partii", "Search an exercise or a muscle")) }, singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = SheetMuted) },
        )
        Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            (listOf(null) + ExerciseGroup.entries).forEach { g -> FilterChip(group == g, { group = g }, { Text(g?.title ?: tr("Vše", "All")) }) }
        }
        OwnEquipmentChip(equipment, onlyOwn) { onlyOwn = it }
        LazyColumn(Modifier.weight(1f), list) {
            if (!found.isNullOrEmpty()) item(key = "legend") { EffectKey() }
            if (text.isBlank() && group == start && recent.isNotEmpty() && found != null) {
                item { Section(tr("Naposledy použité", "Recently used")) }
                items(recent, key = { "last" + it.exercise }) { s -> ExerciseRow(WorkoutText.title(s), WorkoutText.detail(s), effects = rememberEffects(s.exercise?.let { ExerciseCatalog.find(it) })) { ExerciseForm.reused(s)?.let(onPick) } }
            }
            if (found?.isEmpty() == true) item { Text(tr("Žádný cvik neodpovídá. Zkuste jiné slovo nebo jinou partii.", "No exercise matches. Try another word or another muscle group."), Modifier.padding(vertical = 12.dp)) }
            exercises(found.orEmpty(), titled = text.isBlank()) { e -> ExerciseRow(e.title, e.note, e.dynamic, effects = rememberEffects(e), onInfo = { shown = e }) { onPick(ExerciseForm.new(e, own)) } }
        }
    }
    shown?.let { e -> ExerciseDetailSheet(e, { shown = null }) { onPick(ExerciseForm.new(e, own)) } }
}

/** Cviky v pořadí, jak je vrátilo hledání; [titled] nadepíše běžné a ostatní. */
internal fun LazyListScope.exercises(found: List<ExerciseCatalog.Entry>, titled: Boolean, row: @Composable (ExerciseCatalog.Entry) -> Unit) {
    val parts = if (titled) found.groupBy { it.common } else mapOf(null to found)
    parts.forEach { (common, entries) ->
        if (common != null) item(key = "title$common") { Section((if (common) tr("Běžné cviky", "Common exercises") else tr("Další cviky", "More exercises")) + " · " + exerciseCount(entries.size)) }
        items(entries, key = { it.key }) { row(it) }
    }
}

internal fun exerciseCount(n: Int): String = "$n " + when (n) {
    1 -> tr("cvik", "exercise")
    2, 3, 4 -> tr("cviky", "exercises")
    else -> tr("cviků", "exercises")
}

/** Ikona, která ukáže, jak se cvik dělá. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseInfoIcon(title: String, onClick: () -> Unit) =
    IconButton(onClick) { Icon(Icons.Outlined.Info, tr("Svaly a provedení: $title", "Muscles and technique: $title"), tint = SheetGood) }

/** Cvik v seznamu. Má buď proužek [mark] v barvě role vybraného svalu, nebo ikonu těla a jména hlavních svalů podle [effects]. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseRow(title: String, note: String, dynamic: Boolean = false, mark: Color? = null, effects: List<Pair<Effect, List<Muscle>>> = emptyList(), onInfo: (() -> Unit)? = null, onClick: () -> Unit) {
    val bar = if (mark == null) Modifier else Modifier.drawBehind {
        drawRoundRect(mark, Offset(0f, MARK_INSET.toPx()), Size(MARK_WIDTH.toPx(), size.height - 2 * MARK_INSET.toPx()), CornerRadius(MARK_WIDTH.toPx() / 2))
    }.padding(start = 14.dp)
    Row(bar, verticalAlignment = Alignment.CenterVertically) {
        if (effects.isNotEmpty()) MuscleIcon(effects, Modifier.clickable(onClick = onClick).padding(end = 12.dp).height(ICON_HEIGHT))
        Column(Modifier.weight(1f).clickable(onClick = onClick).padding(vertical = 9.dp)) {
            Text(title, style = MaterialTheme.typography.bodyLarge, color = Color.White, textAlign = TextAlign.Start)
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (dynamic) {
                    Icon(Icons.Outlined.Bolt, contentDescription = null, Modifier.size(14.dp), tint = Dynamic)
                    Text(tr("Dynamika", "Explosive"), Modifier.padding(end = 6.dp), style = MaterialTheme.typography.labelSmall, color = Dynamic)
                }
                Text(note, style = MaterialTheme.typography.labelSmall, color = SheetMuted)
            }
            val named = effects.take(NAMED_EFFECTS).map { (effect, muscles) -> effect to muscles.joinToString(", ") { it.title } }
            if (named.isNotEmpty()) MaterialText(
                buildAnnotatedString { named.forEachIndexed { i, (effect, names) -> if (i > 0) append("  "); withStyle(SpanStyle(effect.color)) { append(names) } } },
                Modifier.padding(top = 2.dp).semantics { contentDescription = named.joinToString(". ") { (effect, names) -> "${effect.title}: $names" } }, style = MaterialTheme.typography.labelMedium,
            )
        }
        onInfo?.let { ExerciseInfoIcon(title, it) }
    }
    HorizontalDivider(color = Color.White.copy(alpha = 0.06f))
}

private val MARK_WIDTH = 4.dp
private val MARK_INSET = 9.dp
private val ICON_HEIGHT = 50.dp
private const val NAMED_EFFECTS = 2
private const val TALL = 0.94f
private const val MAX_CHARS = 7
private const val M_PER_KM = 1000
private const val S_PER_MIN = 60
