package app.pulse4.android.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import android.content.Intent
import app.pulse4.android.R
import app.pulse4.android.di.DiagnosticsSelection
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.diagnostics.DiagnosticsLog
import app.pulse4.domain.runCatchingCancellable
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty sekce Diagnostika (konstanty kvůli testům). */
internal object DiagnosticsTexts {
    const val TITLE = "Diagnostika pro vývojáře"
    const val PRIVACY = "Záznamy a balíček obsahují zdravotní údaje (tep, spánek, HRV, aktivity včetně GPS) a údaje o telefonu " +
        "a hodinkách. Vše zůstává jen v tomto telefonu. Nic se neodesílá samo: balíček opustí telefon, jen když ho sami " +
        "uložíte nebo pošlete. Kopie balíčku v telefonu se maže hned po uložení, po sdílení do 15 minut. " +
        "Před vytvořením uvidíte, co přesně v balíčku bude, a potvrdíte souhlas. Vývojář údaje použije jen k vyřešení " +
        "vašeho hlášení a smaže je do 30 dnů od přijetí. Posílejte ho jen vývojáři, kterému důvěřujete."
    const val RAW_FIT = "Surové FIT soubory z hodinek: zdravotní údaje a GPS trasy; přiložte, jen když o ně vývojář požádá"
    const val RECORD_BLE = "Zaznamenávat Bluetooth provoz s hodinkami"
    const val RECORD_APP = "Zaznamenávat log aplikace: průběh importů a doručování (e-maily, tokeny a hesla se maskují)"

    /** Malý soubor není prázdný: pod 1 kB se ukazují bajty. */
    fun kb(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} kB"
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}

/** Co uživatel s hotovým balíčkem udělá. */
internal enum class DiagnosticsAction { SHARE, SAVE }

/** Nastavení → Diagnostika: zapnutí záznamů, výběr obsahu, vytvoření balíčku, uložení / sdílení a smazání. */
@Composable
internal fun DiagnosticsSection(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var bundle by remember { mutableStateOf<File?>(null) }
    var pendingAction by remember { mutableStateOf<DiagnosticsAction?>(null) }
    val consentNote = stringResource(R.string.play_diag_consent_note, java.time.LocalDate.now().toString())
    // Po doběhnutí synchronizace (i na pozadí) přepočítat počty záznamů.
    val syncRunning by sl.garminDirect.running.collectAsState()
    val heard by sl.garminDirect.listener.changes.collectAsState()
    val snapshot by io(Triple(refresh, syncRunning, heard)) { Triple(sl.diagnostics.inventory(), sl.garminDirect.recordTraffic, sl.diagnostics.selection) }
    var picked by remember { mutableStateOf<DiagnosticsSelection?>(null) }
    val selection = picked ?: snapshot?.third ?: DiagnosticsSelection()
    fun select(value: DiagnosticsSelection) {
        picked = value
        sl.diagnostics.selection = value
    }

    val save = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val f = bundle
        bundle = null
        if (f != null) scope.launch {
            notice = withContext(Dispatchers.IO) {
                try {
                    if (uri == null) {
                        "Uložení zrušeno, balíček smazán."
                    } else {
                        runCatchingCancellable {
                            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
                            "Balíček uložen. Kopie v telefonu byla smazána."
                        }.getOrElse { "Uložení selhalo: ${it.javaClass.simpleName}" }
                    }
                } finally {
                    // Rozšifrovaná data nesmí zůstat v cache: po uložení (i neúspěšném) hned smazat.
                    sl.diagnostics.discard(f)
                }
            }
        }
    }

    fun build(then: (File) -> Unit) {
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatchingCancellable { sl.diagnostics.build(selection, consentNote = consentNote) } }
            busy = false
            r.onSuccess { (file, summary) ->
                bundle = file
                notice = "Balíček připraven: ${app.pulse4.ui.CzechPlural.files(summary.files)}, ${DiagnosticsTexts.kb(file.length())}" +
                    if (summary.skipped.isNotEmpty()) " (vynecháno ${summary.skipped.size}, viz README v balíčku)" else ""
                then(file)
            }.onFailure { notice = "Vytvoření balíčku selhalo: ${it.message ?: it.javaClass.simpleName}" }
        }
    }

    // Balíček vznikne až po výslovném souhlasu s jeho obsahem a s tím, co s ním udělá příjemce.
    pendingAction?.let { action ->
        DiagnosticsConsentDialog(
            selection = selection,
            onConfirm = {
                pendingAction = null
                when (action) {
                    DiagnosticsAction.SHARE -> build { f ->
                        runCatchingCancellable { ctx.startActivity(Intent.createChooser(sl.diagnostics.shareIntent(f), "Sdílet diagnostiku")) }
                            .onFailure { notice = "Sdílení není dostupné, použijte Uložit." }
                    }
                    DiagnosticsAction.SAVE -> build { f -> save.launch(f.name) }
                }
            },
            onDismiss = { pendingAction = null },
        )
    }

    var showCaptures by remember { mutableStateOf(false) }
    if (showCaptures) WatchCapturesDialog(sl) { showCaptures = false }

    val (inv, recordBle, _) = snapshot ?: return
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.38f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
        // Nastavení kolem sekcí neroluje, každá sekce roluje sama; bez toho byla tlačítka balíčku pod okrajem obrazovky.
        modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(DiagnosticsTexts.TITLE, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
            Text(DiagnosticsTexts.PRIVACY, style = MaterialTheme.typography.bodySmall, color = Color(0xFFFBBF24))

            ToggleRow(DiagnosticsTexts.RECORD_BLE, recordBle) { on ->
                scope.launch {
                    withContext(Dispatchers.IO) { sl.garminDirect.recordTraffic = on }
                    refresh++
                }
            }
            ToggleRow(DiagnosticsTexts.RECORD_APP, inv.appLogEnabled) { on ->
                scope.launch {
                    withContext(Dispatchers.IO) { DiagnosticsLog.setEnabled(ctx, on) }
                    refresh++
                }
            }

            OutlinedButton(onClick = { showCaptures = true }, enabled = inv.rawFits + inv.trafficLogs > 0) { Text(WatchCapturesTexts.OPEN) }
            ButtonNote(WatchCapturesTexts.INTRO)

            Text("Co přiložit do balíčku:", style = MaterialTheme.typography.bodySmall, color = Color.White)
            CheckRow("Záznamy Bluetooth provozu (${inv.trafficLogs})", selection.bleTraffic) { select(selection.copy(bleTraffic = it)) }
            CheckRow("${DiagnosticsTexts.RAW_FIT} (${inv.rawFits}, ${DiagnosticsTexts.kb(inv.rawFitBytes)})", selection.rawFit) { select(selection.copy(rawFit = it)) }
            CheckRow("Log aplikace (${DiagnosticsTexts.kb(inv.appLogBytes)})", selection.appLog) { select(selection.copy(appLog = it)) }
            CheckRow("Údaje o aplikaci, telefonu a hodinkách", selection.deviceInfo) { select(selection.copy(deviceInfo = it)) }

            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { pendingAction = DiagnosticsAction.SHARE }, enabled = !busy) { Text(if (busy) "Připravuji…" else "Sdílet ZIP") }
                OutlinedButton(onClick = { pendingAction = DiagnosticsAction.SAVE }, enabled = !busy) { Text("Uložit ZIP") }
            }
            ButtonNote(stringResource(R.string.note_diag_zip))
            PrivacyPolicyLink()
            OutlinedButton(onClick = {
                scope.launch {
                    withContext(Dispatchers.IO) { sl.diagnostics.clearAll() }
                    bundle = null
                    notice = "Diagnostické záznamy smazány. Naměřená data zůstávají."
                    refresh++
                }
            }, enabled = !busy) { Text("Smazat diagnostické záznamy") }
            ButtonNote(stringResource(R.string.note_diag_clear))
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
        }
    }
}

@Composable
private fun ToggleRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1), modifier = Modifier.weight(1f))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
    }
}
