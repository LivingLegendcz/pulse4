package app.pulse4.android.ui

import android.app.TimePickerDialog
import android.content.Context
import android.text.format.DateFormat
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.ble.CompanionPairing
import app.pulse4.garmin.ble.PhoneModeProblem
import app.pulse4.garmin.ble.PhoneModeState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.WatchSettingsSession
import app.pulse4.android.di.WatchSettingsState
import app.pulse4.android.work.BleSessions
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.WatchChange
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchEntry
import app.pulse4.garmin.ble.WatchEntry.Kind
import java.time.LocalDate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Nastavení hodinek v telefonu. Nabídku i popisky posílají hodinky, proto se u každého modelu liší. */
@Composable
internal fun WatchSettingsDialog(sl: ServiceLocator, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    val session = remember { WatchSettingsSession(scope, sl.garminDirect::control) }
    val state by session.state.collectAsStateWithLifecycle()
    var depth by remember { mutableStateOf(0) }
    LaunchedEffect(session) { session.reload() }
    val title = state.screen?.title?.takeIf { depth > 0 && it.isNotBlank() } ?: tr("Nastavení hodinek", "Watch settings")
    FullScreenDialog(title, nested = depth > 0, onBack = { if (session.back()) depth-- else onDismiss() }) {
        if (depth == 0) PhoneModeRow(sl, session::alongside)
        WatchSettingsContent(state, onOpen = { depth++; session.open(it) }, onRetry = session::reload, onChange = session::change)
    }
}

/** Volba telefonu, ne hodinek: je vidět i bez spojení. [verify] hned po zapnutí zjistí, jestli ji hodinky umožňují. */
@Composable
private fun PhoneModeRow(sl: ServiceLocator, verify: (suspend (WatchControl) -> Unit) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val mode = sl.garminDirect.phoneMode
    val state by mode.state.collectAsStateWithLifecycle()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    val reading by io(refresh) { sl.garminDirect.listening to sl.garminDirect.coexistenceMode }
    fun enable(on: Boolean) {
        scope.launch {
            withContext(Dispatchers.IO) { mode.enable(on) }
            if (on || mode.state.value?.byPhone == true) verify(mode::apply)
        }
    }
    fun readingOn() {
        refresh++
        scope.launch { if (withContext(Dispatchers.IO) { sl.garminDirect.listening }) enable(true) }
    }
    val turnOnQuietly = rememberQuietSetup(sl, onMessage = { notice = it }, onChange = ::readingOn)
    val s = state ?: return
    val (listening, alongside) = reading ?: return
    PhoneModeContent(s, listening, notice) { on ->
        notice = null
        when {
            !on || listening -> enable(on)
            alongside && CompanionPairing.canObservePresence(ctx) -> turnOnQuietly()
            else -> scope.launch {
                withContext(Dispatchers.IO) { sl.garminDirect.listening = true }
                BleSessions.startListening(ctx)
                readingOn()
            }
        }
    }
}

@Composable
internal fun PhoneModeContent(s: PhoneModeState, listening: Boolean, notice: String?, onChange: (Boolean) -> Unit) {
    Column(Modifier.padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        SettingsSwitch(
            tr("Nerušit podle telefonu", "Do Not Disturb follows the phone"),
            tr(
                "Když v telefonu začne Spánek, Nerušit nebo jiný režim, který tlumí upozornění, zapne se Nerušit i na hodinkách. S koncem režimu se zase vypne.",
                "When Sleep, Do Not Disturb or another mode that mutes notifications starts on the phone, Do Not Disturb turns on on the watch too. It turns off again when the mode ends.",
            ),
            s.enabled, onChange = onChange,
        )
        phoneModeLine(s, listening)?.let { (text, color) -> Text(text, style = MaterialTheme.typography.bodySmall, color = color) }
        if (s.enabled && !listening) OutlinedButton(onClick = { onChange(true) }, modifier = Modifier.fillMaxWidth()) { Text(tr("Zapnout čtení hodinek", "Turn on watch reading")) }
        notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
    }
    HorizontalDivider(color = Color(0xFF1E293B))
}

/** Co se s volbou právě děje, a barva; `null` = je vypnutá. */
internal fun phoneModeLine(s: PhoneModeState, listening: Boolean): Pair<String, Color>? = when {
    !s.enabled -> null
    !listening -> tr("Čtení hodinek je vypnuté, režim se teď nepřenáší.", "Watch reading is off, the mode is not passed on now.") to SettingsWarn
    s.problem == PhoneModeProblem.NOT_OFFERED -> tr("Tyhle hodinky přepnout Nerušit z telefonu neumožňují.", "This watch does not allow switching Do Not Disturb from the phone.") to SettingsWarn
    s.problem == PhoneModeProblem.REFUSED -> tr("Hodinky poslední přepnutí nepřijaly. Zkusí se to znovu.", "The watch did not accept the last switch. It will be tried again.") to SettingsWarn
    s.byPhone -> tr("Nerušit na hodinkách teď zapnul telefon.", "The phone has turned on Do Not Disturb on the watch.") to SettingsGood
    s.ready -> tr("Připraveno.", "Ready.") to SettingsGood
    else -> tr("Ověří se, jakmile budou hodinky připojené.", "Will be checked once the watch is connected.") to SettingsMuted
}

@Composable
internal fun WatchSettingsContent(state: WatchSettingsState, onOpen: (Int) -> Unit, onRetry: () -> Unit, onChange: (Int, WatchChange) -> Unit) {
    val confirm = rememberConfirmAction()
    var editing by remember { mutableStateOf<WatchEntry?>(null) }
    ConfirmActionHost(confirm)
    editing?.let { e -> EntryEditor(e, onDismiss = { editing = null }) { editing = null; onChange(e.id, it) } }
    val screen = state.screen
    if (state.loading) {
        LinearProgressIndicator(Modifier.fillMaxWidth())
        if (screen == null) CardLead(tr("Načítám nastavení z hodinek…", "Loading settings from the watch…"))
    }
    state.notice?.let { CardLead(it, SettingsWarn) }
    state.error?.let {
        CardLead(it, SettingsWarn)
        Button(onClick = onRetry, modifier = Modifier.fillMaxWidth()) { Text(tr("Zkusit znovu", "Try again")) }
    }
    if (screen == null) return
    if (screen.entries.isEmpty()) CardLead(tr("Tady hodinky žádné nastavení nenabízejí.", "The watch offers no settings here."))
    val ctx = LocalContext.current
    // Nová obrazovka začíná nahoře, po změně hodnoty zůstává posun.
    key(screen.id) {
        LazyColumn(Modifier.fillMaxSize()) {
            items(screen.entries) { e ->
                val ready = e.enabled && !state.loading && state.error == null
                when (val kind = e.kind) {
                    Kind.Section -> SettingsSection(e.title)
                    Kind.Notice -> Text(listOfNotNull(e.title, e.summary).joinToString("\n"), Modifier.padding(vertical = 10.dp), style = MaterialTheme.typography.bodySmall, color = SettingsMuted)
                    is Kind.Order -> OrderList(e, kind, ready, onMove = { id, to -> onChange(id, WatchChange.Move(to)) }) { id, name ->
                        confirm.ask(tr("Smazat z hodinek?", "Delete from the watch?"), name, tr("Smazat", "Delete")) { onChange(id, WatchChange.Delete) }
                    }
                    is Kind.Switch -> EntryRow(e, Modifier.toggleable(kind.on, enabled = ready, role = Role.Switch) { onChange(e.id, WatchChange.Switch(it)) }) {
                        Switch(checked = kind.on, enabled = e.enabled, onCheckedChange = null)
                    }
                    Kind.Plain, Kind.Elsewhere -> EntryRow(e)
                    else -> EntryRow(e, Modifier.clickable(enabled = ready, role = Role.Button) {
                        when (kind) {
                            is Kind.Open -> onOpen(kind.screen)
                            // Co akce udělá, ví jen hodinky: může to být i smazání.
                            Kind.Action -> confirm.ask(e.title, tr("Provede se hned na hodinkách.", "It is done on the watch right away."), tr("Provést", "Do it")) { onChange(e.id, WatchChange.Tap) }
                            is Kind.Time -> pickTime(ctx, kind.minutes) { onChange(e.id, WatchChange.Time(it)) }
                            is Kind.Date -> pickPlanDate(ctx, kind.value ?: LocalDate.now()) { onChange(e.id, WatchChange.Date(it.coerceIn(kind.min ?: it, kind.max ?: it))) }
                            else -> editing = e
                        }
                    }) { if (kind is Kind.Open) Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = SettingsMuted) }
                }
                if (e.kind != Kind.Section) HorizontalDivider(color = Color(0xFF1E293B))
            }
        }
    }
}

private fun pickTime(ctx: Context, minutes: Int, onPick: (Int) -> Unit) =
    TimePickerDialog(ctx, { _, h, m -> onPick(h * 60 + m) }, minutes / 60, minutes % 60, DateFormat.is24HourFormat(ctx)).show()

@Composable
private fun EntryRow(e: WatchEntry, modifier: Modifier = Modifier, trailing: @Composable () -> Unit = {}) {
    val below = if (e.kind == Kind.Elsewhere) tr("Jen v hodinkách nebo v Garmin Connect", "Only on the watch or in Garmin Connect") else e.summary
    Row(modifier.fillMaxWidth().alpha(if (e.enabled) 1f else 0.5f).heightIn(min = 52.dp).padding(vertical = 8.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(e.title, style = MaterialTheme.typography.bodyLarge, color = Color.White)
            below?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = SettingsMuted) }
        }
        trailing()
    }
}

@Composable
private fun OrderList(e: WatchEntry, order: Kind.Order, ready: Boolean, onMove: (Int, Int) -> Unit, onDelete: (Int, String) -> Unit) {
    Column(Modifier.padding(vertical = 6.dp)) {
        if (e.title.isNotBlank()) SettingsSection(e.title)
        order.items.forEachIndexed { i, (id, name) ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = Color.White)
                OrderButton(Icons.Outlined.ArrowUpward, tr("Posunout $name výš", "Move $name up"), ready && i > 0) { onMove(id, i - 1) }
                OrderButton(Icons.Outlined.ArrowDownward, tr("Posunout $name níž", "Move $name down"), ready && i < order.items.lastIndex) { onMove(id, i + 1) }
                OrderButton(Icons.Outlined.DeleteOutline, tr("Smazat $name", "Delete $name"), ready) { onDelete(id, name) }
            }
        }
    }
}

@Composable
private fun OrderButton(icon: ImageVector, label: String, enabled: Boolean, onClick: () -> Unit) =
    IconButton(onClick = onClick, enabled = enabled) { Icon(icon, label, tint = SettingsSoft.copy(alpha = if (enabled) 1f else 0.3f)) }

/** Výběr z možností, nebo číslo, výška a text. */
@Composable
private fun EntryEditor(e: WatchEntry, onDismiss: () -> Unit, onSave: (WatchChange) -> Unit) {
    val kind = e.kind
    if (kind is Kind.Choice) {
        AlertDialog(
            onDismissRequest = onDismiss,
            title = { Text(e.title) },
            text = {
                LazyColumn(Modifier.heightIn(max = 420.dp)) {
                    itemsIndexed(kind.options) { i, option ->
                        Row(Modifier.fillMaxWidth().selectable(i == kind.selected, role = Role.RadioButton) { onSave(WatchChange.Option(i)) }.padding(vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = i == kind.selected, onClick = null)
                            Text(option, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
            },
            confirmButton = { TextButton(onClick = onDismiss) { Text(tr("Zrušit", "Cancel")) } },
        )
        return
    }
    var typed by remember(e) {
        mutableStateOf(when (kind) {
            is Kind.Number -> kind.value.toString()
            is Kind.Height -> kind.value.toString()
            else -> e.summary.orEmpty()
        })
    }
    val change = typedChange(kind, typed)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(e.title) },
        text = {
            OutlinedTextField(
                typed, { typed = it }, Modifier.fillMaxWidth(), singleLine = true, isError = change == null,
                suffix = (kind as? Kind.Number)?.unit?.let { unit -> { Text(unit) } },
                supportingText = (kind as? Kind.Number)?.takeIf { it.max != Int.MAX_VALUE }?.let { n -> { Text(tr("Od ${n.min} do ${n.max}", "From ${n.min} to ${n.max}")) } },
                keyboardOptions = KeyboardOptions(keyboardType = if (kind is Kind.Text) KeyboardType.Text else KeyboardType.Number),
            )
        },
        confirmButton = { Button(onClick = { change?.let(onSave) }, enabled = change != null) { Text(tr("Uložit", "Save"), fontWeight = FontWeight.Bold) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(tr("Zrušit", "Cancel")) } },
    )
}

/** `null` = zadané hodinkám poslat nejde. */
internal fun typedChange(kind: Kind, typed: String): WatchChange? = when (kind) {
    is Kind.Number -> typed.trim().toIntOrNull()?.takeIf { it in kind.min..kind.max }?.let(WatchChange::Number)
    is Kind.Height -> typed.trim().toIntOrNull()?.takeIf { it > 0 }?.let { WatchChange.Height(it, kind.unit) }
    is Kind.Text -> typed.takeIf { it.isNotBlank() && it.length <= (kind.maxLength ?: Int.MAX_VALUE) }?.let(WatchChange::Text)
    else -> null
}
