@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.R
import app.pulse4.android.di.DeletedActivity
import app.pulse4.android.di.GarminDeletion
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.Activity
import app.pulse4.domain.czechName
import app.pulse4.ui.dates
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.Instant
import java.time.ZoneId

internal val DeleteRed = Color(0xFFF87171)

/** Smaže aktivitu tady a hned se pokusí i o účet Garmin; bez signálu ho dožene příští stažení. */
internal suspend fun deleteActivity(sl: ServiceLocator, id: String, inGarmin: Boolean): Boolean {
    val now = System.currentTimeMillis()
    val done = withContext(Dispatchers.IO) { sl.importService.deleteActivity(id, inGarmin, now) }
    // Návrat na seznam nesmí čekat na síť ani odeslání přerušit.
    if (done && inGarmin) sl.importService.sendActivityEditsSoon(now)
    return done
}

/** Potvrzení smazání. Smazat i v Garminu jde jen výslovnou volbou, výchozí je jen Pulse4. */
@Composable
internal fun ActivityDeleteDialog(a: Activity, canDeleteInGarmin: Boolean, onDismiss: () -> Unit, onDelete: suspend (Boolean) -> Boolean) {
    var inGarmin by rememberSaveable { mutableStateOf(false) }
    var working by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val confirm = stringResource(if (inGarmin) R.string.delete_do_garmin else R.string.delete_do)
    EditDialog(stringResource(R.string.delete_title), confirm, !working, onDismiss, onConfirm = {
        working = true
        scope.launch {
            failed = !onDelete(inGarmin)
            working = false
        }
    }) {
        Text(nameAndDay(a), fontWeight = FontWeight.Bold)
        if (canDeleteInGarmin) {
            Column(Modifier.selectableGroup()) {
                Choice(stringResource(R.string.delete_here), !inGarmin) { inGarmin = false }
                Choice(stringResource(R.string.delete_garmin), inGarmin) { inGarmin = true }
            }
        }
        val note = when {
            inGarmin -> R.string.delete_garmin_note
            canDeleteInGarmin -> R.string.delete_here_note
            else -> R.string.delete_source_note
        }
        Text(stringResource(note), style = MaterialTheme.typography.bodySmall, color = if (inGarmin) DeleteRed else EditDialogMuted)
        Text(stringResource(R.string.delete_shared_note), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
        if (failed) Text(stringResource(R.string.edit_failed), style = MaterialTheme.typography.bodySmall, color = DeleteRed)
    }
}

@Composable
private fun Choice(label: String, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).selectable(selected, role = Role.RadioButton, onClick = onSelect), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected, onClick = null)
        Text(label, Modifier.weight(1f))
    }
}

/** Vstup k nedávno smazaným aktivitám nad seznamem; bez nich se neukazuje. [stored] = počet aktivit, mění se smazáním i návratem. */
@Composable
internal fun DeletedActivitiesButton(sl: ServiceLocator, stored: Int) {
    var version by remember { mutableIntStateOf(0) }
    var open by rememberSaveable { mutableStateOf(false) }
    val deleted by io(stored to version) { sl.importService.deletedActivities(System.currentTimeMillis()) }
    val items = deleted.orEmpty()
    if (items.isEmpty()) return
    TextButton(onClick = { open = true }) { Text(stringResource(R.string.deleted_open, items.size)) }
    if (open) DeletedActivitiesDialog(sl, items, onChanged = { version++ }) { open = false }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DeletedActivitiesDialog(sl: ServiceLocator, items: List<DeletedActivity>, onChanged: () -> Unit, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var purging by remember { mutableStateOf<String?>(null) }
    fun run(work: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) { work() }
            onChanged()
        }
    }
    EditDialog(stringResource(R.string.deleted_title), stringResource(R.string.deleted_close), true, onDismiss, onDismiss, canCancel = false) {
        Text(stringResource(R.string.deleted_note), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted)
        for (d in items) {
            val id = d.activity.id
            Column {
                Text(nameAndDay(d.activity), fontWeight = FontWeight.Bold)
                when (d.deletion.garmin) {
                    GarminDeletion.WAITING -> R.string.deleted_waiting
                    GarminDeletion.REFUSED -> R.string.deleted_refused
                    else -> null
                }?.let { Text(stringResource(it), style = MaterialTheme.typography.bodySmall, color = EditDialogMuted) }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    TextButton(onClick = { run { sl.importService.restoreActivity(id) } }) { Text(stringResource(R.string.deleted_restore)) }
                    if (purging == id) {
                        TextButton(onClick = { run { sl.importService.purgeActivity(d) } }) { Text(stringResource(R.string.deleted_purge_confirm), color = DeleteRed) }
                    } else {
                        TextButton(onClick = { purging = id }) { Text(stringResource(R.string.deleted_purge), color = DeleteRed) }
                    }
                }
            }
        }
    }
}

@Composable
private fun nameAndDay(a: Activity): String {
    val day = Instant.ofEpochMilli(a.startUtcMs).atZone(ZoneId.of(a.zoneId)).format(dates("d. M. yyyy", "d MMM yyyy"))
    return "${a.title?.takeIf { it.isNotBlank() } ?: a.sport.czechName()}, $day"
}
