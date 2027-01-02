@file:OptIn(ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Accessibility
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.domain.tr
import app.pulse4.figure.BodyMap
import app.pulse4.figure.Demo
import app.pulse4.figure.Effect
import app.pulse4.figure.Movements
import app.pulse4.figure.Muscle
import app.pulse4.training.Exercise
import app.pulse4.training.ExerciseCatalog
import app.pulse4.ui.Equipment
import app.pulse4.ui.ExerciseNeed
import app.pulse4.ui.ExerciseSearch
import app.pulse4.ui.MuscleSearch
import app.pulse4.ui.dynamic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val Quiet = Color(0xFF94A3B8)
private val Accent = Color(0xFF2DD4BF)

/** Stejné barvy, jakými svaly svítí na figuríně. */
internal val Effect.color: Color
    get() = when (this) {
        Effect.STRENGTHENS -> Color(0xFFFF5468)
        Effect.HELPS -> Color(0xFFFFA04D)
        Effect.STEADIES -> Color(0xFFD3BC7C)
        Effect.STRETCHES -> Color(0xFF5AB2FF)
    }

/** Partie a druhý název, pod kterým cvik lidé znají. */
internal val ExerciseCatalog.Entry.note: String get() = listOfNotNull(group.title, english.takeIf { it != title }).joinToString(" · ")

/** Řádek na Trénincích, který otevře seznam cviků. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseListRow(onOpen: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(FIGURE_BACKGROUND).clickable(role = Role.Button, onClick = onOpen).cardArtwork(CardArt.Exercises).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.Accessibility, contentDescription = null, tint = Accent)
        Column(Modifier.weight(1f)) {
            Text(tr("Seznam cviků", "Exercise list"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Text(tr("Které svaly cvik zapojí a jak se provádí", "Which muscles an exercise works and how to do it"), style = MaterialTheme.typography.bodySmall, color = Quiet)
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = Quiet)
    }
}

/** Seznam cviků: hledá se názvem, nebo klepnutím na sval na figuríně. Cvik otevře ukázku provedení. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseListScreen(equipment: Equipment, onBack: () -> Unit) {
    var text by rememberSaveable { mutableStateOf("") }
    var muscle by rememberSaveable { mutableStateOf<Muscle?>(null) }
    var shown by remember { mutableStateOf<ExerciseCatalog.Entry?>(null) }
    var onlyOwn by rememberSaveable { mutableStateOf(false) }
    val own = equipment.copy(limited = onlyOwn)
    LaunchedEffect(Unit) { withContext(Dispatchers.Default) { ExerciseSearch.warmUp() } }
    val found by produceState<List<Pair<Effect?, List<ExerciseCatalog.Entry>>>?>(null, text, muscle, own) {
        value = withContext(Dispatchers.Default) { muscle?.let { MuscleSearch.find(text, it, own) } ?: ExerciseSearch.find(text, null, own = own).takeIf { it.isNotEmpty() }?.let { listOf(null to it) }.orEmpty() }
    }
    BackHandler(onBack = onBack)
    shown?.let { ExerciseDetailSheet(it, { shown = null }) }
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).imePadding()) {
        Row(Modifier.padding(start = 6.dp, end = 14.dp, top = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, tr("Zpět na Tréninky", "Back to Workouts"), tint = Color.White) }
            Text(tr("Seznam cviků", "Exercise list"), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
        OutlinedTextField(
            text, { text = it }, Modifier.fillMaxWidth().padding(horizontal = 14.dp), label = { Text(tr("Hledat cvik", "Search an exercise")) }, singleLine = true,
            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null, tint = Quiet) },
            trailingIcon = if (text.isEmpty()) null else ({ IconButton({ text = "" }) { Icon(Icons.Outlined.Close, tr("Smazat hledání", "Clear the search"), tint = Quiet) } }),
        )
        LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 24.dp)) {
            // Při psaní patří místo nad klávesnicí výsledkům.
            if (text.isBlank()) item(key = "figure") { MusclePicker(muscle) { muscle = it } }
            item(key = "muscles") {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(vertical = 4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (listOf(null) + Muscle.entries.sortedBy { it != muscle }).forEach { m -> FilterChip(muscle == m, { muscle = m }, { Text(m?.title ?: tr("Celé tělo", "Whole body")) }) }
                }
            }
            item(key = "own") { OwnEquipmentChip(equipment, onlyOwn) { onlyOwn = it } }
            if (found?.isEmpty() == true) item { Text(tr("Žádný cvik neodpovídá. Zkuste jiné slovo nebo jiný sval.", "No exercise matches. Try another word or another muscle."), Modifier.padding(vertical = 12.dp), color = Quiet) }
            if (!found.isNullOrEmpty()) item(key = "legend") { if (muscle == null && text.isNotBlank()) EffectKey() else EffectLegend(found.orEmpty().mapNotNull { it.first }) }
            found.orEmpty().forEach { (effect, entries) ->
                // Nadpis drží nahoře, takže role svalu je vidět i uprostřed dlouhého seznamu.
                if (effect != null) stickyHeader(key = effect) { EffectTitle(effect, effect.role, exerciseCount(entries.size), Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)) }
                exercises(entries, titled = effect == null && text.isBlank()) { e -> ExerciseRow(e.title, e.note, e.dynamic, effect?.color, if (effect == null) rememberEffects(e) else emptyList()) { shown = e } }
            }
        }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun MusclePicker(muscle: Muscle?, onPick: (Muscle?) -> Unit) {
    val demo = remember { Demo(Movements.standing, "", Demo.Seat.NONE) }
    val lit = remember(muscle) { listOfNotNull(muscle).associateWith { Effect.STRENGTHENS } }
    Column {
        ExerciseFigure(demo, lit, tr("Figurína na výběr svalu. Svaly jdou vybrat i v řadě pod ní.", "A figure for picking a muscle. You can also pick from the row below it."), Modifier.fillMaxWidth().height(PICKER_HEIGHT), onMuscle = { onPick(it.takeIf { it != muscle }) })
        DayNote(tr("Klepněte na sval. Tahem do stran figurínu otočíte i zezadu.", "Tap a muscle. Drag sideways to turn the figure around."))
    }
}

/** Co cvik dělá s kterými svaly, od nejsilnějšího účinku. */
@Composable
internal fun rememberEffects(entry: ExerciseCatalog.Entry?): List<Pair<Effect, List<Muscle>>> = remember(entry?.key) { entry?.let { Movements.of(it) }?.byEffect.orEmpty() }

/** Obrys těla zepředu a zezadu, na něm svaly v barvách rolí. Jména svalů stojí vedle, proto nemá vlastní popis. */
@Suppress("FunctionNaming")
@Composable
internal fun MuscleIcon(effects: List<Pair<Effect, List<Muscle>>>, modifier: Modifier) {
    val picture = remember(effects) {
        val roles = effects.flatMap { (effect, muscles) -> muscles.map { it to effect.color.toArgb() } }.toMap()
        BodyMap.standing.run { Bitmap.createBitmap(paint(ICON_BODY, roles::get), width, height, Bitmap.Config.ARGB_8888).asImageBitmap() }
    }
    Image(picture, contentDescription = null, modifier, contentScale = ContentScale.FillHeight, filterQuality = FilterQuality.Medium)
}

/** Stručný klíč k barvám tam, kde má přednost seznam. */
@Suppress("FunctionNaming")
@Composable
internal fun EffectKey() = FlowRow(Modifier.padding(vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Effect.entries.forEach { e ->
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            Box(Modifier.size(8.dp).background(e.color, CircleShape))
            Text(e.title, style = MaterialTheme.typography.labelMedium, color = e.color)
        }
    }
}

/** Co znamenají barvy u cviků: role vybraného svalu, nebo bez výběru ([effects] prázdné) role svalů, které cvik zapojí. */
@Suppress("FunctionNaming")
@Composable
private fun EffectLegend(effects: List<Effect>) = Column(Modifier.padding(vertical = 8.dp).fillMaxWidth().background(FIGURE_BACKGROUND, RoundedCornerShape(16.dp)).padding(12.dp)) {
    Text(tr("Co znamenají barvy u cviků", "What the colours mean"), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = Color.White)
    effects.ifEmpty { Effect.entries }.forEach { EffectTitle(it, it.title, it.meaning) }
    if (effects.isEmpty()) Box(Modifier.padding(top = 8.dp)) { DayNote(tr("Postavička u cviku ukazuje všechny svaly zepředu a zezadu, pod názvem jsou jen ty nejdůležitější.", "The small figure shows every muscle from the front and back; only the most important ones are named.")) }
}

/** Účinek s barvou z figuríny; [detail] je počet cviků, výčet svalů nebo vysvětlení. */
@Suppress("FunctionNaming")
@Composable
private fun EffectTitle(effect: Effect, title: String, detail: String, modifier: Modifier = Modifier) = Row(modifier.padding(top = 10.dp, bottom = 2.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Box(Modifier.padding(top = 4.dp).size(12.dp).background(effect.color, CircleShape))
    Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = effect.color)
    Text(detail, Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium, color = Color(0xFFCBD5E1))
}

/** Jeden cvik: figurína ho předvádí, pod ní svaly a rady. S [onPick] jde cvik rovnou vybrat do tréninku. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseDetailSheet(entry: ExerciseCatalog.Entry, onDismiss: () -> Unit, onPick: (() -> Unit)? = null) {
    val demo by produceState<Demo?>(null, entry) { value = withContext(Dispatchers.Default) { Movements.of(entry) } }
    val pick: @Composable () -> Unit = { Button({ onPick?.invoke() }, Modifier.fillMaxWidth()) { Text(tr("Vybrat tenhle cvik", "Pick this exercise"), fontWeight = FontWeight.Bold) } }
    EditorSheet(entry.title, onDismiss, tall = true, actions = pick.takeIf { onPick != null }) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 16.dp)) {
            DayNote(entry.note)
            DayNote(tr("Potřebujete: ", "You need: ") + ExerciseNeed.of(entry).text())
            demo?.let { ExerciseDetail(entry, it) }
        }
    }
}

/** Obsah, ze kterého jde otevřít ukázka cviku [exercise]; u cviku mimo katalog se neukáže nic. */
@Suppress("FunctionNaming")
@Composable
internal fun ExerciseInfo(exercise: Exercise, content: @Composable (open: () -> Unit) -> Unit) {
    val entry = remember(exercise.category, exercise.name) { ExerciseCatalog.find(exercise) } ?: return
    var shown by remember(entry) { mutableStateOf(false) }
    content { shown = true }
    if (shown) ExerciseDetailSheet(entry, { shown = false })
}

@Suppress("FunctionNaming")
@Composable
private fun ExerciseDetail(entry: ExerciseCatalog.Entry, demo: Demo) {
    val movement = demo.movement
    ExerciseFigure(demo, demo.muscles, tr("Figurína předvádí cvik ${entry.title}", "The figure demonstrates ${entry.title}"), Modifier.fillMaxWidth().padding(top = 6.dp).height(DETAIL_HEIGHT))
    if (movement.title != entry.title) DayNote(tr("Figurína ukazuje základní pohyb: ${movement.title}.", "The figure shows the basic movement: ${movement.title}."))
    demo.byEffect.forEach { (effect, muscles) -> EffectTitle(effect, effect.title, muscles.joinToString(", ") { it.title }) }
    DaySection(tr("Jak na to", "How to do it"))
    DayDetail(movement.howTo)
    DaySection(tr("Na co pozor", "Watch out for"))
    DayDetail(movement.watchOut)
}

private const val ICON_BODY = 0xFF475569.toInt()
private val PICKER_HEIGHT = 300.dp
private val DETAIL_HEIGHT = 340.dp
