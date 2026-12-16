package app.pulse4.android.ui

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.BuildConfig
import app.pulse4.android.R
import app.pulse4.android.di.MaintenanceReport
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.diagnostics.CrashRecorder
import app.pulse4.android.reticulum.PeerCapabilityExchange
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.AreaSyncStatus
import app.pulse4.ui.CrashRecord
import app.pulse4.ui.MaintenanceStatus
import app.pulse4.ui.ProcessExit
import app.pulse4.ui.SupportReport
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Odkaz na zveřejněné zásady ochrany soukromí. Google Play je chce i přímo v aplikaci (User Data policy),
 * proto je odkaz v Nastavení → O aplikaci, na obrazovce se zdůvodněním Health Connect a u diagnostiky.
 */
@Composable
internal fun PrivacyPolicyLink(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val url = stringResource(R.string.play_privacy_policy_url)
    TextButton(onClick = { ctx.openExternalLink(url) }, contentPadding = PaddingValues(0.dp), modifier = modifier) {
        Text(stringResource(R.string.play_privacy_policy), fontWeight = FontWeight.SemiBold)
    }
}

/**
 * Právní poznámky v kartě O aplikaci: aplikace je pro kondici a pohodu, není to zdravotnický prostředek
 * (znění, které Google Play vyžaduje u zdravotních aplikací), a odkaz na zásady ochrany soukromí.
 */
@Composable
internal fun AboutLegalNotes() {
    Column(Modifier.fillMaxWidth()) {
        Spacer(Modifier.height(10.dp))
        Text(
            stringResource(R.string.play_not_medical_device_title),
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            color = LegalStrong,
        )
        Text(
            stringResource(R.string.play_not_medical_device_body),
            style = MaterialTheme.typography.labelSmall,
            color = LegalMuted,
        )
        PrivacyPolicyLink()
    }
}

/**
 * Zpráva o stavu pro vývojáře (I-09): poslední chyba každé oblasti synchronizace a poslední ukončení procesu.
 * Nic se neodesílá; uživatel si text zkopíruje a pošle sám. Řádek navíc upozorní, když některá oblast hlásí chybu,
 * aby selhání synchronizace nebylo vidět jen na kartě daného zdroje.
 */
@Composable
internal fun SupportReportRow(sl: ServiceLocator, onFeedback: (String) -> Unit) {
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val scope = rememberCoroutineScope()
    val rows by remember(sl) { sl.db.areaStates().all() }.collectAsStateWithLifecycle(emptyList())
    val areas = rows.map { AreaSyncStatus(it.area, it.lastSuccessMs, it.lastAttemptMs, it.lastError) }
    val failing = SupportReport.failing(areas)
    // G-07: vzdaná údržba dat se nezapisuje jako hotová, ale musí být vidět i tady.
    val maintenance by produceState(emptyList<MaintenanceStatus>(), sl) {
        value = withContext(Dispatchers.IO) { runCatchingCancellable { MaintenanceReport.statuses(sl.settings::getRaw) }.getOrDefault(emptyList()) }
    }
    // I-09: pády zaznamenané v telefonu; upozorní se na ty z aktuálního sestavení.
    val crashes by produceState(emptyList<CrashRecord>(), sl) {
        value = withContext(Dispatchers.IO) {
            runCatchingCancellable { CrashRecorder.records(java.io.File(ctx.noBackupFilesDir, "diagnostics")) }.getOrDefault(emptyList())
        }
    }
    val crashesNow = SupportReport.crashesIn(BuildConfig.VERSION_CODE, crashes)
    val copied = stringResource(R.string.play_support_report_copied)
    Column(Modifier.fillMaxWidth()) {
        if (failing.isNotEmpty()) {
            Text(
                stringResource(R.string.play_support_report_failing, failing.joinToString(", ") { it.area }),
                style = MaterialTheme.typography.labelSmall,
                color = LegalWarn,
            )
        }
        if (SupportReport.abandoned(maintenance).isNotEmpty()) {
            Text(stringResource(R.string.misc_support_report_maintenance_abandoned), style = MaterialTheme.typography.labelSmall, color = LegalWarn)
        }
        if (crashesNow > 0) {
            Text(pluralStringResource(R.plurals.misc_support_report_crashes, crashesNow, crashesNow), style = MaterialTheme.typography.labelSmall, color = LegalWarn)
        }
        TextButton(
            onClick = {
                scope.launch {
                    val exits = withContext(Dispatchers.IO) { ctx.recentProcessExits() }
                    val protocol = withContext(Dispatchers.IO) { runCatchingCancellable { PeerCapabilityExchange.status(sl.db, sl.settings) }.getOrNull() }
                    val report = SupportReport.build(
                        BuildConfig.VERSION_NAME, BuildConfig.VERSION_CODE, android.os.Build.VERSION.SDK_INT,
                        System.currentTimeMillis(), areas, exits, maintenance, protocol, crashes,
                    )
                    clipboard.setText(AnnotatedString(report))
                    onFeedback(copied)
                }
            },
            contentPadding = PaddingValues(0.dp),
        ) { Text(stringResource(R.string.play_support_report_copy), fontWeight = FontWeight.SemiBold) }
        Text(stringResource(R.string.play_support_report_note), style = MaterialTheme.typography.labelSmall, color = LegalMuted)
    }
}

/** Poslední ukončení procesu z evidence Androidu (API 30+): jen důvod, čas a krátký popis. */
private fun android.content.Context.recentProcessExits(): List<ProcessExit> {
    val manager = getSystemService(android.app.ActivityManager::class.java)
    if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.R || manager == null) return emptyList()
    return runCatchingCancellable { manager.getHistoricalProcessExitReasons(packageName, 0, MAX_EXITS) }.getOrDefault(emptyList())
        .map { ProcessExit(exitReasonName(it.reason), it.timestamp, it.description) }
}

private fun exitReasonName(reason: Int): String = when (reason) {
    android.app.ApplicationExitInfo.REASON_ANR -> "ANR"
    android.app.ApplicationExitInfo.REASON_CRASH -> "CRASH"
    android.app.ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
    android.app.ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
    android.app.ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
    android.app.ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
    android.app.ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
    else -> "OTHER_$reason"
}

private const val MAX_EXITS = 5
private val LegalWarn = Color(0xFFFBBF24)
private val LegalStrong = Color(0xFFCBD5E1)
private val LegalMuted = Color(0xFF94A3B8)
