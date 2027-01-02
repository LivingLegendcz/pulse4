@file:OptIn(ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ChevronRight
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.FitnessCenter
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.InputChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.data.Settings
import app.pulse4.domain.tr
import app.pulse4.training.ExerciseCatalog
import app.pulse4.ui.Equipment
import app.pulse4.ui.ExerciseForm
import app.pulse4.ui.Gear
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val EquipmentAccent = Color(0xFFF97316)

/** Co se na cviky použije, jedním řádkem. */
private fun Equipment.state() = if (limited) summary() else tr("Nezadané, navrhuje se jako v posilovně", "Not set, suggestions as in a gym")

/** Řádek na Trénincích, který otevře zadání vybavení. */
@Suppress("FunctionNaming")
@Composable
internal fun EquipmentRow(settings: Settings) {
    var editing by rememberSaveable { mutableStateOf(false) }
    val own by settings.equipmentFlow.collectAsStateWithLifecycle()
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Color(0xFF090F1A)).clickable(role = Role.Button) { editing = true }.cardArtwork(CardArt.Strength).padding(14.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(Icons.Outlined.FitnessCenter, contentDescription = null, tint = EquipmentAccent)
        Column(Modifier.weight(1f)) {
            Text(tr("Moje vybavení", "My equipment"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White)
            Text(if (own.limited) own.summary() else tr("Zadejte, co máte doma, a cviky i váhy se tomu přizpůsobí", "Enter what you have and the exercises and weights will adapt"), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
        }
        Icon(Icons.Outlined.ChevronRight, contentDescription = null, tint = SettingsMuted)
    }
    if (editing) EditorSheet(tr("Moje vybavení", "My equipment"), { editing = false }, actions = { Button({ editing = false }, Modifier.fillMaxWidth()) { Text(tr("Hotovo", "Done"), fontWeight = FontWeight.Bold) } }) {
        Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) { EquipmentEditor(own) { settings.equipment = it } }
    }
}

/** Totéž zadání v Nastavení. */
@Suppress("FunctionNaming")
@Composable
internal fun EquipmentCard(settings: Settings) {
    io(Unit) { settings.equipment } // naplní tok uloženou hodnotou
    val own by settings.equipmentFlow.collectAsStateWithLifecycle()
    SettingsExpandableCard(tr("Moje vybavení", "My equipment"), own.state(), artwork = CardArt.Strength) { EquipmentEditor(own) { settings.equipment = it } }
}

/** Každá změna platí hned; první zadaný kus sám zapne návrhy podle vybavení. */
@Suppress("FunctionNaming")
@Composable
private fun EquipmentEditor(own: Equipment, onChange: (Equipment) -> Unit) {
    val fits by produceState<Int?>(null, own) { value = withContext(Dispatchers.Default) { ExerciseCatalog.entries.count(own::allows) } }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(!own.limited, { onChange(own.copy(limited = false)) }, { Text(tr("Jako v posilovně", "As in a gym")) })
        FilterChip(own.limited, { onChange(own.copy(limited = true)) }, { Text(tr("Jen s mým vybavením", "Only with my equipment")) })
    }
    ButtonNote(
        if (!own.limited) tr("Navrhují se všechny cviky. Zadané kusy zůstanou uložené.", "All exercises are suggested. The pieces you entered stay saved.")
        else tr("Hotové tréninky a Dnešní trénink navrhnou cviky a váhy z toho, co máte.", "Ready-made workouts and Today's training suggest exercises and weights from what you have.") +
            fits?.let { tr(" Vyjde vám $it z ${ExerciseCatalog.entries.size} cviků.", " $it of ${ExerciseCatalog.entries.size} exercises are possible.") }.orEmpty(),
    )
    Gear.entries.filter { it.weighed }.forEach { gear -> Pieces(gear, own.pieces[gear].orEmpty(), { onChange(own.add(gear, it)) }) { onChange(own.remove(gear, it)) } }
    ButtonNote(tr("Každý kus přidejte zvlášť, dva stejné dvakrát. Cviky s činkou v každé ruce se navrhnou, jen když máte dva stejně těžké.", "Add each piece separately, two equal ones twice. Exercises with a weight in each hand are suggested only if you have two equal ones."))
    Heading(tr("Další vybavení", "Other equipment"))
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Gear.entries.filterNot { it.weighed }.forEach { g -> FilterChip(g in own.other, { onChange(own.toggle(g)) }, { Text(g.title) }) }
    }
}

@Suppress("FunctionNaming")
@Composable
private fun Heading(text: String) = Text(text, Modifier.padding(top = 8.dp), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)

/** Závaží jednoho druhu po kusech: klepnutím se kus odebere, běžné váhy jdou přidat bez psaní. */
@Suppress("FunctionNaming")
@Composable
private fun Pieces(gear: Gear, pieces: List<Int>, onAdd: (Int) -> Unit, onRemove: (Int) -> Unit) {
    var typed by rememberSaveable(gear) { mutableStateOf("") }
    val grams = ExerciseForm.grams(typed)?.takeIf { it in Equipment.PIECE_G }
    UnsavedDraft(typed.isNotBlank())
    Heading(gear.title)
    if (pieces.isNotEmpty()) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        pieces.forEach { g ->
            val kg = "${ExerciseForm.kilograms(g)} kg"
            InputChip(true, { onRemove(g) }, { Text(kg) }, trailingIcon = { Icon(Icons.Outlined.Close, tr("Odebrat $kg", "Remove $kg"), Modifier.size(16.dp)) })
        }
    }
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        OutlinedTextField(
            typed, { t -> typed = t.filter { it.isDigit() || it == ',' || it == '.' }.take(MAX_WEIGHT_CHARS) }, Modifier.weight(1f), label = { Text(tr("Váha kusu", "Weight of the piece")) },
            suffix = { Text("kg", color = SettingsMuted) }, isError = typed.isNotBlank() && grams == null, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        )
        Button({ grams?.let(onAdd); typed = "" }, enabled = grams != null) { Text(tr("Přidat", "Add"), fontWeight = FontWeight.Bold) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
        (if (gear == Gear.KETTLEBELL) listOf(8, 12, 16, 20) else listOf(2, 5, 8, 10)).forEach { kg -> TextButton({ onAdd(kg * G_PER_KG) }) { Text("+ $kg kg", color = SettingsAccent) } }
    }
}

/** Zúžení seznamu cviků na vlastní vybavení; bez zadaného vybavení se neukáže. */
@Suppress("FunctionNaming")
@Composable
internal fun OwnEquipmentChip(own: Equipment, only: Boolean, onChange: (Boolean) -> Unit) {
    if (own.limited || !own.empty) FilterChip(only, { onChange(!only) }, { Text(tr("Jen s mým vybavením", "Only with my equipment")) }, leadingIcon = { Icon(Icons.Outlined.FitnessCenter, contentDescription = null, modifier = Modifier.size(16.dp)) })
}

private const val MAX_WEIGHT_CHARS = 6
private const val G_PER_KG = 1000
