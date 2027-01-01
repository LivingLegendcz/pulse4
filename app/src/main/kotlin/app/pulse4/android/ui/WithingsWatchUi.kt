package app.pulse4.android.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WithingsWatchProblem
import app.pulse4.android.di.WithingsWatchState
import app.pulse4.withings.watch.WithingsWatchKey
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Přímé čtení hodinek Withings. Hledat je smí aplikace sama až od Androidu 12, na starších se karta neukáže. */
@Composable
internal fun WithingsWatchCard(sl: ServiceLocator, connected: Boolean) {
    if (!HeartRateScanner.isAvailable()) return
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val running by sl.withingsWatch.running.collectAsStateWithLifecycle()
    val loaded by io(Triple(tick, running, connected)) { sl.withingsWatch.state() }
    val state = loaded ?: return
    if (!connected && state.key == null) return
    val gate = rememberBluetoothGate { notice = it }
    fun start(action: () -> Unit) {
        notice = null
        gate.ready(HeartRateScanner.permissions, action)
    }
    WithingsWatchContent(
        state, running, notice,
        onFind = { typed -> start { sl.withingsWatch.add(typed) } },
        onRead = { start { sl.withingsWatch.readNow() } },
        onForget = { scope.launch { withContext(Dispatchers.IO) { sl.withingsWatch.forget() }; tick++ } },
    )
}

@Composable
internal fun WithingsWatchContent(
    state: WithingsWatchState, running: Boolean, notice: String?, onFind: (WithingsWatchKey?) -> Unit, onRead: () -> Unit, onForget: () -> Unit,
) = SettingsCard(stringResource(R.string.withings_watch_title)) {
    val added = state.key != null
    val problem = state.problem.takeUnless { running }
    if (added) {
        StateHeading(state.name.ifBlank { stringResource(R.string.withings_watch_default_name) }, if (problem == null) SettingsGood else SettingsWarn)
        state.lastReadMs?.let { CardLead(stringResource(R.string.withings_watch_last, activeFmt.time(it))) }
    } else {
        CardLead(stringResource(R.string.withings_watch_lead))
    }
    (notice ?: problem?.let { stringResource(it.text) })?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsWarn) }
    val find = !added || state.problem == WithingsWatchProblem.WRONG_KEY
    WithNote(stringResource(if (find) R.string.withings_watch_find_note else R.string.withings_watch_read_note)) {
        Button(onClick = { if (find) onFind(null) else onRead() }, enabled = !running, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(if (running) R.string.withings_watch_running else if (find) R.string.withings_watch_find else R.string.withings_watch_read))
        }
    }
    if (find && problem in KEY_PROBLEMS) TypedKey(onFind)
    if (added) WithNote(stringResource(R.string.withings_watch_forget_note)) {
        OutlinedButton(onClick = onForget, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.withings_watch_forget)) }
    }
    MoreInfo(stringResource(R.string.withings_watch_details))
}

/** Náhradní cesta, když účet klíč nevydal. */
@Composable
private fun TypedKey(onKey: (WithingsWatchKey) -> Unit) {
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    var bad by remember { mutableStateOf(false) }
    if (!open) {
        TextButton(onClick = { open = true }) { Text(stringResource(R.string.withings_watch_key_open)) }
        return
    }
    OutlinedTextField(text, { text = it; bad = false }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.withings_watch_key_field)) }, singleLine = true, isError = bad)
    if (bad) Text(stringResource(R.string.withings_watch_key_bad), style = MaterialTheme.typography.bodySmall, color = SettingsWarn)
    WithNote(stringResource(R.string.withings_watch_key_note)) {
        OutlinedButton(onClick = { WithingsWatchKey.typed(text)?.let(onKey) ?: run { bad = true } }, modifier = Modifier.fillMaxWidth()) {
            Text(stringResource(R.string.withings_watch_key_use))
        }
    }
}

private val KEY_PROBLEMS = setOf(WithingsWatchProblem.NO_KEY, WithingsWatchProblem.OTHER_WATCH, WithingsWatchProblem.WRONG_KEY)
