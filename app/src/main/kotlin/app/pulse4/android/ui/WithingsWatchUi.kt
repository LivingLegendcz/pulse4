package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.ble.HeartRateScanner
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WithingsLinkPhase
import app.pulse4.android.di.WithingsWatchProblem
import app.pulse4.android.di.WithingsWatchState
import app.pulse4.garmin.ble.PhoneModeProblem
import app.pulse4.garmin.ble.PhoneModeState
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
    val mode by sl.withingsWatch.phoneMode.state.collectAsStateWithLifecycle()
    var finding by remember { mutableStateOf(false) }
    if (finding) WatchFinderDialog(sl.withingsWatch.finder, state.lastReadMs) { finding = false }
    WithingsWatchContent(
        state, running, notice, mode,
        onSeek = { start { finding = true } },
        onMode = { on -> start { sl.withingsWatch.followPhoneMode(on) } },
        onFind = { typed -> start { sl.withingsWatch.add(typed) } },
        onRead = { start { sl.withingsWatch.readNow() } },
        onForget = { scope.launch { withContext(Dispatchers.IO) { sl.withingsWatch.remove() }; tick++ } },
    ) {
        val companion = sl.withingsWatch.companion
        val phase by companion.phase.collectAsStateWithLifecycle()
        val wanted by companion.notices.wanted.collectAsStateWithLifecycle()
        val on by io(tick to phase) { companion.enabled }
        WithingsNoticesContent(
            on == true, phase, wanted,
            onSwitch = { v -> start { scope.launch { withContext(Dispatchers.IO) { companion.enable(v) }; tick++ } } },
            onPair = { start { companion.pair() } },
        ) { NotifiedApps({ companion.notifiedApps }, { companion.notifiedApps = it }, if (wanted) companion::sample else null) }
    }
}

@Composable
internal fun WithingsWatchContent(
    state: WithingsWatchState, running: Boolean, notice: String?, mode: PhoneModeState?, onSeek: () -> Unit, onMode: (Boolean) -> Unit,
    onFind: (WithingsWatchKey?) -> Unit, onRead: () -> Unit, onForget: () -> Unit, notices: @Composable () -> Unit = {},
) = SettingsCard(stringResource(R.string.withings_watch_title), artwork = CardArt.Watch) {
    val added = state.key != null
    val problem = state.problem.takeUnless { running }
    if (added) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                StateHeading(state.name.ifBlank { stringResource(R.string.withings_watch_default_name) }, if (problem == null) SettingsGood else SettingsWarn)
                state.lastReadMs?.let { CardLead(stringResource(R.string.withings_watch_last, activeFmt.time(it))) }
            }
            FindButton(onSeek)
        }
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
    if (problem == WithingsWatchProblem.HELD) WithNote(stringResource(R.string.withings_watch_held_note)) {
        val ctx = LocalContext.current
        OutlinedButton(onClick = { ctx.startActivity(appSettingsIntent(ctx, WITHINGS_APP)) }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.withings_watch_held_open)) }
    }
    if (added) notices()
    if (added && mode != null) {
        SettingsSwitch(stringResource(R.string.withings_watch_mode), stringResource(R.string.withings_watch_mode_note), mode.enabled, onChange = onMode)
        modeLine(mode)?.let { (text, color) -> Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = color) }
    }
    if (added) WithNote(stringResource(R.string.withings_watch_forget_note)) {
        OutlinedButton(onClick = onForget, enabled = !running, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.withings_watch_forget)) }
    }
    MoreInfo(stringResource(R.string.withings_watch_details))
}

/** Upozornění z telefonu: volba, stav spojení a pod ní výběr aplikací. */
@Composable
internal fun WithingsNoticesContent(on: Boolean, phase: WithingsLinkPhase, wanted: Boolean, onSwitch: (Boolean) -> Unit, onPair: () -> Unit, apps: @Composable () -> Unit) {
    SettingsSwitch(stringResource(R.string.withings_watch_notices), stringResource(R.string.withings_watch_notices_note), on, onChange = onSwitch)
    if (!on) return
    noticesLine(phase, wanted)?.let { (text, color) -> Text(stringResource(text), style = MaterialTheme.typography.bodySmall, color = color) }
    if (phase == WithingsLinkPhase.UNPAIRED) WithNote(stringResource(R.string.withings_watch_pair_note)) {
        Button(onClick = onPair, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.withings_watch_pair)) }
    }
    apps()
}

private fun noticesLine(phase: WithingsLinkPhase, wanted: Boolean): Pair<Int, Color>? = when (phase) {
    WithingsLinkPhase.OFF -> null
    WithingsLinkPhase.RADIO_OFF -> R.string.withings_watch_notices_radio to SettingsWarn
    WithingsLinkPhase.UNPAIRED -> R.string.withings_watch_notices_unpaired to SettingsWarn
    WithingsLinkPhase.WAITING -> R.string.withings_watch_notices_waiting to SettingsMuted
    WithingsLinkPhase.WRONG_KEY -> R.string.withings_watch_wrong_key to SettingsWarn
    WithingsLinkPhase.REFUSED -> R.string.withings_watch_notices_refused to SettingsWarn
    WithingsLinkPhase.CONNECTED -> if (wanted) R.string.withings_watch_notices_on to SettingsGood else R.string.withings_watch_notices_quiet to SettingsWarn
}

/** Co se s volbou právě děje, a barva; `null` = je vypnutá. */
internal fun modeLine(s: PhoneModeState): Pair<Int, Color>? = when {
    s.byPhone && !s.enabled -> R.string.withings_watch_mode_restoring to SettingsWarn
    !s.enabled -> null
    s.problem == PhoneModeProblem.NOT_OFFERED -> R.string.withings_watch_mode_unable to SettingsWarn
    s.problem == PhoneModeProblem.REFUSED -> R.string.withings_watch_mode_refused to SettingsWarn
    s.byPhone -> R.string.withings_watch_mode_quiet to SettingsGood
    s.ready -> R.string.withings_watch_mode_ready to SettingsGood
    else -> R.string.withings_watch_mode_waiting to SettingsMuted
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

private const val WITHINGS_APP = "com.withings.wiscale2"
private val KEY_PROBLEMS = setOf(WithingsWatchProblem.NO_KEY, WithingsWatchProblem.OTHER_WATCH, WithingsWatchProblem.WRONG_KEY)
