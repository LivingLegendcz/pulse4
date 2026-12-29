package app.pulse4.android.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.tools.CaptureReadout
import java.io.File
import java.time.ZoneId

internal object WatchCapturesTexts {
    val OPEN get() = tr("Prohlédnout surová data", "View raw data")
    val INTRO get() = tr(
        "Co hodinky poslaly a co z toho Pulse4 přečetl. Data zůstávají v telefonu.",
        "What the watch sent and what Pulse4 read from it. The data stays on the phone.",
    )
    val EMPTY get() = tr(
        "Zatím tu nic není. Otevřete Garmin Connect a stáhněte obrazovku prstem dolů; záznam Bluetooth provozu se zapíná v Diagnostice.",
        "Nothing here yet. Open Garmin Connect and pull the screen down; Bluetooth traffic recording is turned on in Diagnostics.",
    )
    val VIEWS get() = listOf(tr("Přečtené hodnoty", "Values read"), tr("Surové zprávy", "Raw messages"), tr("Bajty", "Bytes"))
}

private class WatchCapture(val file: File, val title: String, val traffic: Boolean)

/** Prohlížeč surových dat z hodinek: seznam zachycených souborů a záznamů provozu, po klepnutí jejich obsah. */
@Composable
internal fun WatchCapturesDialog(sl: ServiceLocator, onDismiss: () -> Unit) {
    var open by remember { mutableStateOf<WatchCapture?>(null) }
    val heard by sl.garminDirect.listener.changes.collectAsState()
    val captures by io(heard) {
        val fits = sl.garminDirect.sealedFits().map { f ->
            WatchCapture(f, runCatchingCancellable { CaptureReadout.fitTitle(sl.garminDirect.openFit(f)) }.getOrDefault(tr("Nečitelný soubor", "Unreadable file")), traffic = false)
        }
        (fits + sl.garminDirect.trafficLogs().map { WatchCapture(it, tr("Bluetooth provoz", "Bluetooth traffic"), traffic = true) }).sortedByDescending { it.file.lastModified() }
    }
    val back = { if (open == null) onDismiss() else open = null }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF0A101B)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(open?.title ?: tr("Surová data z hodinek", "Raw data from the watch"), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
                    TextButton(onClick = back) { Text(if (open == null) tr("Zavřít", "Close") else tr("Zpět", "Back")) }
                }
                open?.let { CaptureContent(sl, it) } ?: CaptureList(captures) { open = it }
            }
        }
    }
}

@Composable
private fun CaptureList(captures: List<WatchCapture>?, onOpen: (WatchCapture) -> Unit) {
    val note = when {
        captures == null -> tr("Načítám…", "Loading…")
        captures.isEmpty() -> WatchCapturesTexts.EMPTY
        else -> WatchCapturesTexts.INTRO
    }
    Text(note, style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
    LazyColumn(Modifier.fillMaxSize()) {
        items(captures.orEmpty(), key = { it.file.name }) { c ->
            Column(Modifier.fillMaxWidth().clickable { onOpen(c) }.padding(vertical = 12.dp)) {
                Text(c.title, fontWeight = FontWeight.SemiBold, color = Color.White)
                Text("${activeFmt.time(c.file.lastModified())} · ${DiagnosticsTexts.kb(c.file.length())}", style = MaterialTheme.typography.bodySmall, color = Color(0xFF94A3B8))
            }
            HorizontalDivider()
        }
    }
}

@Composable
private fun CaptureContent(sl: ServiceLocator, capture: WatchCapture) {
    var view by remember { mutableIntStateOf(0) }
    val readout by io(capture) {
        val zone = ZoneId.of(sl.settings.zoneId)
        runCatchingCancellable {
            if (capture.traffic) CaptureReadout.ofTraffic(sl.garminDirect.openLog(capture.file), zone) else CaptureReadout.ofFit(sl.garminDirect.openFit(capture.file), zone)
        }.getOrElse { CaptureReadout(capture.title, listOf(tr(
            "Data nejde otevřít (${it.javaClass.simpleName}).",
            "The data cannot be opened (${it.javaClass.simpleName}).",
        )), emptyList(), emptyList()) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        WatchCapturesTexts.VIEWS.forEachIndexed { i, label -> FilterChip(selected = view == i, onClick = { view = i }, label = { Text(label, maxLines = 1) }) }
    }
    val lines = readout?.let { listOf(it.read, it.raw, it.bytes)[view] } ?: listOf(tr("Načítám…", "Loading…"))
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize()) {
            items(lines) { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = JetBrainsMonoFamily, color = if (line.startsWith("  ")) Color(0xFFCBD5E1) else Color.White, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}
