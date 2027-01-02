@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import app.pulse4.domain.czechName
import app.pulse4.domain.tr
import app.pulse4.ui.SettingsPage
import app.pulse4.domain.shownTitle
import app.pulse4.domain.hasLegs
import app.pulse4.domain.kindOf
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.analytics.ActivityTrim
import app.pulse4.analytics.DistanceEstimate
import app.pulse4.android.R
import app.pulse4.android.di.ActivityChange
import app.pulse4.android.di.ActivityEdit
import app.pulse4.android.di.ActivityEditing
import app.pulse4.android.di.DistanceChange
import app.pulse4.android.di.EditField
import app.pulse4.android.di.ImportService
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.Activity
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Amber = Color(0xFFF59E0B)
internal val EditDialogBackground = Color(0xFF0A101B)
internal val EditDialogText = Color(0xFFE2E8F0)
internal val EditDialogMuted = Color(0xFF94A3B8)
private const val MAX_TITLE = 100
private const val MAX_NOTES = 2_000
private const val MAX_EFFORT = 10

private val FEELS = listOf(
    0 to R.string.edit_feel_0, 25 to R.string.edit_feel_25, 50 to R.string.edit_feel_50, 75 to R.string.edit_feel_75, 100 to R.string.edit_feel_100,
)

/** Kam úprava aktivity doputuje. */
private enum class EditTarget { GARMIN, GARMIN_LATER, HERE }

private fun targetOf(id: String, canWrite: Boolean) = when {
    id.startsWith("garmin-") -> if (canWrite) EditTarget.GARMIN else EditTarget.GARMIN_LATER
    id.startsWith("fit-") -> EditTarget.GARMIN_LATER
    else -> EditTarget.HERE
}

/** Tlačítka úprav pod souhrnem aktivity, stav odeslání do Garminu a vlastní poznámka s hodnocením. */
@Composable
internal fun ActivityEditSection(sl: ServiceLocator, activity: Activity, track: List<TrackPoint>, onDeleted: () -> Unit, onChanged: () -> Unit) {
    if (ImportService.isMultisportLegId(activity.id)) return // úsek patří k celku a v Garminu se samostatně upravit nedá
    val scope = rememberCoroutineScope()
    var version by remember { mutableIntStateOf(0) }
    val edit by io(Triple(activity.id, activity, version)) { sl.importService.activityEdit(activity.id) }
    val canWrite by io(activity.id) { sl.importService.canWriteToGarmin }
    var editing by rememberSaveable { mutableStateOf(false) }
    var trimming by rememberSaveable { mutableStateOf(false) }
    var deleting by rememberSaveable { mutableStateOf(false) }
    val target = targetOf(activity.id, canWrite == true)
    val canDeleteInGarmin = target != EditTarget.HERE && canWrite == true
    val saved = {
        onChanged()
        version++
        // Odeslání nesmí držet okno; když se nepovede, úprava čeká na příští stažení.
        scope.launch {
            withContext(Dispatchers.IO) { sl.importService.sendActivityEdits(System.currentTimeMillis()) }
            version++
        }
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        OwnRating(activity)
        FitColumns(Modifier.fillMaxWidth(), minColumnWidth = 150.dp, alignTop = true) {
            WithNote(stringResource(R.string.edit_open_note)) {
                OutlinedButton(onClick = { editing = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.edit_open)) }
            }
            if (edit?.trim == null && !activity.hasLegs && ActivityTrim.isPossible(track)) {
                WithNote(stringResource(R.string.edit_trim_note)) {
                    OutlinedButton(onClick = { trimming = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.edit_trim_open)) }
                }
            }
            WithNote(stringResource(if (canDeleteInGarmin) R.string.delete_open_note else R.string.delete_open_here_note)) {
                OutlinedButton(onClick = { deleting = true }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.delete_open), color = DeleteRed) }
            }
        }
        edit?.let { EditState(it, activity.id, canWrite == true) }
        if (edit?.trim != null) {
            ButtonNote(stringResource(R.string.edit_state_trimmed))
            TextButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { sl.importService.untrimActivity(activity.id) }
                    saved()
                }
            }) { Text(stringResource(R.string.edit_untrim)) }
        }
    }

    if (deleting) {
        ActivityDeleteDialog(activity, canDeleteInGarmin, onDismiss = { deleting = false }) { inGarmin ->
            deleteActivity(sl, activity.id, inGarmin).also { if (it) onDeleted() }
        }
    }
    if (editing) {
        ActivityEditDialog(sl, activity, track, target, onDismiss = { editing = false }) { change ->
            val ok = withContext(Dispatchers.IO) { sl.importService.saveActivityChange(activity.id, change) }
            if (ok) {
                editing = false
                saved()
            }
            ok
        }
    }
    if (trimming) {
        ActivityTrimDialog(activity, track, inGarmin = target != EditTarget.HERE, onDismiss = { trimming = false }) { window ->
            val ok = withContext(Dispatchers.IO) { sl.importService.trimActivity(activity.id, window) }
            if (ok) {
                trimming = false
                saved()
            }
            ok
        }
    }
}

@Composable
private fun EditState(edit: ActivityEdit, id: String, canWrite: Boolean) {
    if (edit.rejected.isNotEmpty()) {
        val names = edit.rejected.map { stringResource(it.label) }.joinToString(", ")
        Text(stringResource(R.string.edit_state_refused, names), style = MaterialTheme.typography.labelSmall, color = Amber)
    }
    if (edit.waiting.isEmpty()) return
    val text = when (targetOf(id, canWrite)) {
        EditTarget.GARMIN -> R.string.edit_state_waiting
        EditTarget.GARMIN_LATER -> if (id.startsWith("fit-")) R.string.edit_state_watch else R.string.edit_state_sign_in
        EditTarget.HERE -> return
    }
    ButtonNote(stringResource(text))
    if (text == R.string.edit_state_sign_in) PlaceButton(tr("Přihlásit ke Garmin Connect", "Sign in to Garmin Connect")) { openSettings(SettingsPage.GARMIN) }
}

private val EditField.label: Int get() = when (this) {
    EditField.TITLE -> R.string.edit_name
    EditField.TYPE -> R.string.edit_type
    EditField.NOTES -> R.string.edit_notes
    EditField.EFFORT -> R.string.edit_effort
    EditField.FEEL -> R.string.edit_feel
    EditField.TRIM -> R.string.edit_length
    EditField.DISTANCE -> R.string.edit_distance
}

@Composable
private fun OwnRating(a: Activity) {
    val feel = FEELS.firstOrNull { it.first == a.feel }?.let { stringResource(it.second) }
    val rating = listOfNotNull(a.perceivedEffort?.let { stringResource(R.string.own_effort, it) }, feel).joinToString(" · ")
    if (rating.isEmpty() && a.notes.isNullOrBlank()) return
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        ButtonNote(stringResource(R.string.own_rating))
        if (rating.isNotEmpty()) Text(rating, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Bold)
        a.notes?.takeIf { it.isNotBlank() }?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
    }
}

@Composable
private fun ActivityEditDialog(
    sl: ServiceLocator, a: Activity, track: List<TrackPoint>, target: EditTarget, onDismiss: () -> Unit, onSave: suspend (ActivityChange) -> Boolean,
) {
    val oldTitle = a.shownTitle
    var title by rememberSaveable { mutableStateOf(oldTitle) }
    var sport by rememberSaveable { mutableStateOf(a.sport) }
    var type by rememberSaveable { mutableStateOf(a.garminType) }
    var notes by rememberSaveable { mutableStateOf(a.notes.orEmpty()) }
    var effort by rememberSaveable { mutableIntStateOf(a.perceivedEffort ?: ActivityEditing.CLEARED) }
    var feel by rememberSaveable { mutableIntStateOf(a.feel ?: ActivityEditing.CLEARED) }
    var saving by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    var distance by remember { mutableStateOf<DistanceChange?>(null) }
    var counting by rememberSaveable { mutableStateOf(false) }
    val kind = sport.kindOf(type, title)
    // Vícesportovní aktivitu drží pohromadě její typ; změna by v Garminu rozpojila úseky.
    val canChangeType = !a.hasLegs
    val save: () -> Unit = {
        val change = ActivityChange(
            title = title.trim().takeIf { it != oldTitle },
            garminType = type.takeIf { it != a.garminType },
            notes = notes.trim().takeIf { it != a.notes.orEmpty().trim() },
            effort = effort.takeIf { it != (a.perceivedEffort ?: ActivityEditing.CLEARED) },
            feel = feel.takeIf { it != (a.feel ?: ActivityEditing.CLEARED) },
            distance = distance,
        )
        saving = true
        scope.launch {
            failed = !onSave(change)
            saving = false
        }
    }
    EditDialog(stringResource(R.string.edit_title), stringResource(R.string.edit_save), title.isNotBlank() && !saving, onDismiss, save) {
        OutlinedTextField(
            title, { title = it.take(MAX_TITLE) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.edit_name)) },
            isError = title.isBlank(), singleLine = true,
        )
        if (canChangeType) {
            Chips(stringResource(R.string.edit_sport), Sport.entries.map { it to activityTypesOf(it).first().second }, sport) {
                if (it != sport) type = if (it == a.sport) a.garminType else activityTypesOf(it).first().first
                sport = it
            }
            val exact = activityTypesOf(sport)
            if (exact.size > 1) Chips(stringResource(R.string.edit_type), exact, type) { type = it }
        }
        if (DistanceEstimate.possible(a, sport, kind)) {
            DistanceField(a, distance, onCount = { counting = true }) { distance = if (a.distanceFrom == null) null else DistanceChange(0.0, null) }
        }
        OutlinedTextField(
            notes, { notes = it.take(MAX_NOTES) }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.edit_notes)) }, minLines = 2,
        )
        val none = ActivityEditing.CLEARED to stringResource(R.string.edit_none)
        Chips(stringResource(R.string.edit_effort), listOf(none) + (1..MAX_EFFORT).map { it to it.toString() }, effort) { effort = it }
        Chips(stringResource(R.string.edit_feel), listOf(none) + FEELS.map { it.first to stringResource(it.second) }, feel) { feel = it }
        val note = when (target) {
            EditTarget.GARMIN -> R.string.edit_goes_to_garmin
            EditTarget.GARMIN_LATER -> R.string.edit_goes_later
            EditTarget.HERE -> R.string.edit_stays_here
        }
        Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
        if (failed) Text(stringResource(R.string.edit_failed), style = MaterialTheme.typography.bodySmall, color = Amber)
    }
    if (counting) {
        DistanceDialog(sl, a, sport, kind, track, onDismiss = { counting = false }) {
            distance = it
            counting = false
        }
    }
}

/** Společný rám dialogů v detailu aktivity: obsah se posouvá, takže se nic neuřízne ani při velkém písmu. */
@Composable
internal fun EditDialog(
    title: String,
    confirm: String,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
    canCancel: Boolean = true,
    content: @Composable () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = EditDialogBackground,
        titleContentColor = Color.White,
        textContentColor = EditDialogText,
        title = { Text(title, fontWeight = FontWeight.ExtraBold) },
        text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } },
        confirmButton = { TextButton(onClick = onConfirm, enabled = enabled) { Text(confirm, fontWeight = FontWeight.Bold) } },
        dismissButton = { if (canCancel) TextButton(onClick = onDismiss) { Text(stringResource(R.string.edit_cancel), color = EditDialogMuted) } },
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun <T> Chips(title: String, options: List<Pair<T, String>>, selected: T, onSelect: (T) -> Unit) {
    Column {
        Text(title, style = MaterialTheme.typography.labelMedium, color = EditDialogMuted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            options.forEach { (value, label) -> FilterChip(value == selected, { onSelect(value) }, { Text(label) }) }
        }
    }
}
