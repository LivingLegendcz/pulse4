package app.pulse4.android.ui

import app.pulse4.android.BuildConfig
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import android.content.Intent
import app.pulse4.android.R
import app.pulse4.android.di.DiagnosticsSelection
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.diagnostics.DiagnosticsLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Texty sekce Diagnostika (konstanty kvůli testům). */
internal object DiagnosticsTexts {
    val PRIVACY get() = tr(
        "Záznamy a balíček obsahují zdravotní údaje (tep, spánek, HRV, aktivity včetně GPS) a údaje o telefonu ",
        "Logs and the package contain health data (heart rate, sleep, HRV, activities including GPS) and details of the phone ",
    ) +
        tr(
            "a hodinkách. Vše zůstává jen v tomto telefonu. Nic se neodesílá samo: balíček opustí telefon, jen když ho sami ",
            "and watch. Everything stays on this phone only. Nothing is sent by itself: the package leaves the phone only when you ",
        ) +
        tr(
            "uložíte nebo pošlete. Kopie balíčku v telefonu se maže hned po uložení, po sdílení do 15 minut. ",
            "save or send it. The copy on the phone is deleted right after saving, or within 15 minutes after sharing. ",
        ) +
        tr(
            "Před vytvořením uvidíte, co přesně v balíčku bude, a potvrdíte souhlas. Vývojář údaje použije jen k vyřešení ",
            "Before it is created you will see exactly what it will contain and confirm your consent. The developer will use the data only to solve ",
        ) +
        tr(
            "vašeho hlášení a smaže je do 30 dnů od přijetí. Posílejte ho jen vývojáři, kterému důvěřujete.",
            "your report and will delete it within 30 days of receiving it. Send it only to a developer you trust.",
        )
    val RAW_FIT get() = tr(
        "Surové soubory z hodinek i s GPS trasami, jen když o ně vývojář požádá",
        "Raw files from the watch including GPS routes, only if the developer asks for them",
    )
    val RECORD_BLE get() = tr("Zaznamenávat Bluetooth provoz s hodinkami", "Record Bluetooth traffic with the watch")
    val RECORD_BLE_NOTE get() = tr("Pomůže najít, proč se data z hodinek nenačetla.", "Helps find out why data from the watch did not load.")
    val RECORD_APP get() = tr("Zaznamenávat log aplikace", "Record the app log")
    val RECORD_APP_NOTE get() = tr(
        "Průběh importů a doručování. E-maily, tokeny a hesla se maskují.",
        "Progress of imports and deliveries. Emails, tokens and passwords are masked.",
    )

    /** Malý soubor není prázdný: pod 1 kB se ukazují bajty. */
    fun kb(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "${bytes / 1024} kB"
        else -> "%.1f MB".format(bytes / 1024.0 / 1024.0)
    }
}

/** Co uživatel s hotovým balíčkem udělá. */
internal enum class DiagnosticsAction { SHARE, SAVE }

/**
 * Nastavení → Diagnostika: jediné místo pro hledání chyb v celé aplikaci. Zpráva o stavu, zapnutí záznamů, balíček
 * pro vývojáře, surová data z hodinek a záznam přihlašování k Withings; jinam nic z toho nepatří.
 */
@Composable
internal fun DiagnosticsSection(sl: ServiceLocator) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var refresh by remember { mutableIntStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var feedback by remember { mutableStateOf<String?>(null) }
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
                        tr("Uložení zrušeno, balíček smazán.", "Saving cancelled, the package was deleted.")
                    } else {
                        runCatchingCancellable {
                            ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
                            tr("Balíček uložen. Kopie v telefonu byla smazána.", "Package saved. The copy on the phone was deleted.")
                        }.getOrElse { tr("Uložení selhalo: ${it.javaClass.simpleName}", "Saving failed: ${it.javaClass.simpleName}") }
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
                notice = tr(
                    "Balíček připraven: ${app.pulse4.ui.CzechPlural.files(summary.files)}, ${DiagnosticsTexts.kb(file.length())}",
                    "Package ready: ${app.pulse4.ui.CzechPlural.files(summary.files)}, ${DiagnosticsTexts.kb(file.length())}",
                ) +
                    if (summary.skipped.isNotEmpty()) tr(
                        " (vynecháno ${summary.skipped.size}, viz README v balíčku)",
                        " (${summary.skipped.size} left out, see README in the package)",
                    ) else ""
                then(file)
            }.onFailure { notice = tr(
                "Vytvoření balíčku selhalo: ${it.message ?: it.javaClass.simpleName}",
                "Creating the package failed: ${it.message ?: it.javaClass.simpleName}",
            ) }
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
                        runCatchingCancellable { ctx.startActivity(Intent.createChooser(sl.diagnostics.shareIntent(f), tr("Sdílet diagnostiku", "Share diagnostics"))) }
                            .onFailure { notice = tr("Sdílení není dostupné, použijte Uložit.", "Sharing is not available, use Save.") }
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
    SettingsPageColumn {
        SettingsCard(stringResource(R.string.settings_about_problem)) {
            LabeledRow(tr("Číslo sestavení", "Build number"), "${BuildConfig.VERSION_CODE}")
            LabeledRow(tr("Verze Androidu", "Android version"), "${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})")
            LabeledRow(tr("Typ verze", "Build type"), if (BuildConfig.DEBUG) tr("Vývojová", "Development") else "Google Play")
            OutlinedButton(onClick = {
                val info = "Pulse4 v${BuildConfig.VERSION_NAME} (build ${BuildConfig.VERSION_CODE}) · SDK ${android.os.Build.VERSION.SDK_INT}"
                copyPlainText(ctx, info)
            }, modifier = Modifier.fillMaxWidth()) { Text(stringResource(R.string.settings_copy_version)) }
            SupportReportRow(sl) { feedback = it }
        }
        SettingsCard(tr("Co zaznamenávat", "What to record")) {
            SettingsSwitch(DiagnosticsTexts.RECORD_BLE, DiagnosticsTexts.RECORD_BLE_NOTE, recordBle) { on ->
                scope.launch {
                    withContext(Dispatchers.IO) { sl.garminDirect.recordTraffic = on }
                    refresh++
                }
            }
            SettingsSwitch(DiagnosticsTexts.RECORD_APP, DiagnosticsTexts.RECORD_APP_NOTE, inv.appLogEnabled) { on ->
                scope.launch {
                    withContext(Dispatchers.IO) { DiagnosticsLog.setEnabled(ctx, on) }
                    refresh++
                }
            }
        }
        SettingsCard(tr("Balíček pro vývojáře", "Package for the developer"), artwork = CardArt.Storage) {
            CardLead(tr(
                "Balíček obsahuje i zdravotní údaje. Zůstává v telefonu, dokud ho sami nepošlete nebo neuložíte.",
                "The package also contains health data. It stays on the phone until you send or save it yourself.",
            ), SettingsWarn)
            MoreInfo(DiagnosticsTexts.PRIVACY)
            CheckRow(tr(
                "Záznamy Bluetooth provozu (${inv.trafficLogs})",
                "Bluetooth traffic logs (${inv.trafficLogs})",
            ), selection.bleTraffic) { select(selection.copy(bleTraffic = it)) }
            CheckRow("${DiagnosticsTexts.RAW_FIT} (${inv.rawFits}, ${DiagnosticsTexts.kb(inv.rawFitBytes)})", selection.rawFit) { select(selection.copy(rawFit = it)) }
            CheckRow(tr(
                "Log aplikace (${DiagnosticsTexts.kb(inv.appLogBytes)})",
                "App log (${DiagnosticsTexts.kb(inv.appLogBytes)})",
            ), selection.appLog) { select(selection.copy(appLog = it)) }
            CheckRow(tr("Údaje o aplikaci, telefonu a hodinkách", "Details of the app, phone and watch"), selection.deviceInfo) { select(selection.copy(deviceInfo = it)) }
            Button(onClick = { pendingAction = DiagnosticsAction.SHARE }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(if (busy) tr("Připravuji…", "Preparing…") else tr("Sdílet ZIP", "Share ZIP")) }
            OutlinedButton(onClick = { pendingAction = DiagnosticsAction.SAVE }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(tr("Uložit ZIP", "Save ZIP")) }
            ButtonNote(stringResource(R.string.note_diag_zip))
            notice?.let { Text(it, style = MaterialTheme.typography.bodySmall, color = Color.White) }
            PrivacyPolicyLink()
        }
        SettingsExpandableCard(
            tr("Uložené záznamy", "Stored logs"),
            tr("Soubory z hodinek: ${inv.rawFits}, záznamy provozu: ${inv.trafficLogs}", "Files from the watch: ${inv.rawFits}, traffic logs: ${inv.trafficLogs}"),
        ) {
            WithNote(WatchCapturesTexts.INTRO) {
                OutlinedButton(onClick = { showCaptures = true }, enabled = inv.rawFits + inv.trafficLogs > 0, modifier = Modifier.fillMaxWidth()) { Text(WatchCapturesTexts.OPEN) }
            }
            WithNote(stringResource(R.string.note_diag_clear)) {
                OutlinedButton(onClick = {
                    scope.launch {
                        withContext(Dispatchers.IO) { sl.diagnostics.clearAll() }
                        bundle = null
                        notice = tr("Diagnostické záznamy smazány. Naměřená data zůstávají.", "Diagnostic logs deleted. Your measurements stay.")
                        refresh++
                    }
                }, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text(tr("Smazat diagnostické záznamy", "Delete diagnostic logs")) }
            }
        }
        WithingsDiagnosticsCard(sl, refreshKey = refresh)
        // Výsledek akce dole ve Snackbaru, ne v kartě mimo dohled (bod 38).
        SettingsNotice(feedback) { feedback = null }
    }
}

@Composable
private fun CheckRow(label: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked = checked, onCheckedChange = onChange)
        Text(label, style = MaterialTheme.typography.bodySmall, color = Color(0xFFCBD5E1))
    }
}
