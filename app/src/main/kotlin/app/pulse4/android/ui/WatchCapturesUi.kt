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
import androidx.compose.material3.Text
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
import app.pulse4.garmin.ble.tools.CaptureReadout
import java.io.File
import java.time.ZoneId

internal object WatchCapturesTexts {
    const val OPEN = "Prohlédnout surová data"
    const val INTRO = "Co hodinky poslaly a co z toho Pulse4 přečetl. Data zůstávají v telefonu."
    const val EMPTY = "Zatím tu nic není. Otevřete Garmin Connect a stáhněte obrazovku prstem dolů; záznam Bluetooth provozu se zapíná v Diagnostice."
    val VIEWS = listOf("Přečtené hodnoty", "Surové zprávy", "Bajty")
}

private class WatchCapture(val file: File, val title: String, val traffic: Boolean)

/** Prohlížeč surových dat z hodinek: seznam zachycených souborů a záznamů provozu, po klepnutí jejich obsah. */
@Composable
internal fun WatchCapturesDialog(sl: ServiceLocator, onDismiss: () -> Unit) {
    var open by remember { mutableStateOf<WatchCapture?>(null) }
    val heard by sl.garminDirect.listener.changes.collectAsState()
    val captures by io(heard) {
        val fits = sl.garminDirect.sealedFits().map { f ->
            WatchCapture(f, runCatchingCancellable { CaptureReadout.fitTitle(sl.garminDirect.openFit(f)) }.getOrDefault("Nečitelný soubor"), traffic = false)
        }
        (fits + sl.garminDirect.trafficLogs().map { WatchCapture(it, "Bluetooth provoz", traffic = true) }).sortedByDescending { it.file.lastModified() }
    }
    val back = { if (open == null) onDismiss() else open = null }
    Dialog(onDismissRequest = back, properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF0A101B)) {
            Column(Modifier.fillMaxSize().safeDrawingPadding().padding(horizontal = 16.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                    Text(open?.title ?: "Surová data z hodinek", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold, color = Color.White, modifier = Modifier.weight(1f))
                    TextButton(onClick = back) { Text(if (open == null) "Zavřít" else "Zpět") }
                }
                open?.let { CaptureContent(sl, it) } ?: CaptureList(captures) { open = it }
            }
        }
    }
}

@Composable
private fun CaptureList(captures: List<WatchCapture>?, onOpen: (WatchCapture) -> Unit) {
    val note = when {
        captures == null -> "Načítám…"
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
        }.getOrElse { CaptureReadout(capture.title, listOf("Data nejde otevřít (${it.javaClass.simpleName})."), emptyList(), emptyList()) }
    }
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        WatchCapturesTexts.VIEWS.forEachIndexed { i, label -> FilterChip(selected = view == i, onClick = { view = i }, label = { Text(label, maxLines = 1) }) }
    }
    val lines = readout?.let { listOf(it.read, it.raw, it.bytes)[view] } ?: listOf("Načítám…")
    SelectionContainer {
        LazyColumn(Modifier.fillMaxSize()) {
            items(lines) { line ->
                Text(line, style = MaterialTheme.typography.bodySmall, fontFamily = JetBrainsMonoFamily, color = if (line.startsWith("  ")) Color(0xFFCBD5E1) else Color.White, modifier = Modifier.padding(vertical = 2.dp))
            }
        }
    }
}
