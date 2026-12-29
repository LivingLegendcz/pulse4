package app.pulse4.android.di

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import androidx.core.content.FileProvider
import app.pulse4.android.BuildConfig
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.diagnostics.DiagnosticsLog
import app.pulse4.android.diagnostics.DiagnosticsRetention
import app.pulse4.android.work.PhoneNotificationService
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.tools.DiagnosticBundle
import java.io.File
import java.time.Instant
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/**
 * Co přiložit do balíčku. Surové FIT soubory (tep, spánek, HRV, aktivity s GPS trasami) nejsou ve výchozím
 * výběru: přikládají se, jen když je uživatel sám zaškrtne, typicky na žádost vývojáře.
 */
data class DiagnosticsSelection(
    val bleTraffic: Boolean = true,
    val rawFit: Boolean = false,
    val appLog: Boolean = true,
    val deviceInfo: Boolean = true,
) {
    fun encode(): String = listOf(bleTraffic, rawFit, appLog, deviceInfo).joinToString("") { if (it) "1" else "0" }

    companion object {
        /** Nečitelná nebo chybějící volba = výchozí výběr (bez surových FIT souborů). */
        fun decode(raw: String?): DiagnosticsSelection =
            raw?.takeIf { it.length == 4 }?.map { it == '1' }?.let { (ble, fit, log, device) -> DiagnosticsSelection(ble, fit, log, device) } ?: DiagnosticsSelection()
    }
}

data class DiagnosticsInventory(val trafficLogs: Int, val rawFits: Int, val rawFitBytes: Long, val appLogBytes: Long, val appLogEnabled: Boolean)

/**
 * Sestaví ZIP s diagnostikou pro ladění na skutečných hodinkách. Balíček vzniká v cache aplikace a opouští telefon
 * jen tehdy, když ho uživatel sám uloží nebo pošle přes systémové sdílení. Nic se neodesílá automaticky.
 */
class DiagnosticsService(private val context: Context, private val sl: ServiceLocator) {
    /** Co si uživatel naposledy zaškrtl; volba vydrží odchod z obrazovky i restart, souhlas se potvrzuje pokaždé. */
    var selection: DiagnosticsSelection
        get() = DiagnosticsSelection.decode(sl.settings.getRaw(K_SELECTION))
        set(v) = sl.settings.put(K_SELECTION, v.encode())

    private val outDir: File get() = File(context.cacheDir, "diagnostics").apply { mkdirs() }

    fun inventory(): DiagnosticsInventory {
        val fits = sl.garminDirect.sealedFits()
        return DiagnosticsInventory(
            trafficLogs = sl.garminDirect.trafficLogs().size,
            rawFits = fits.size,
            rawFitBytes = fits.sumOf { it.length() },
            appLogBytes = DiagnosticsLog.files(context).sumOf { it.length() },
            appLogEnabled = DiagnosticsLog.isEnabled(context),
        )
    }

    /**
     * Vytvoří balíček a vrátí soubor; starší balíčky v cache smaže a naplánuje smazání i tohoto.
     * [consentNote] je znění souhlasu, který uživatel před vytvořením potvrdil; jde do balíčku jako doklad.
     */
    fun build(
        selection: DiagnosticsSelection,
        nowMs: Long = System.currentTimeMillis(),
        consentNote: String? = null,
    ): Pair<File, DiagnosticBundle.Summary> {
        DiagnosticsRetention.purge(outDir, nowMs, ttlMs = 0)
        val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
        val file = File(outDir, "${DiagnosticsRetention.PREFIX}$stamp.zip")
        app.pulse4.android.work.DiagnosticsCleanupWorker.schedule(context)
        val entries = ArrayList<DiagnosticBundle.Entry>()
        if (!consentNote.isNullOrBlank()) entries += DiagnosticBundle.Entry("info/souhlas.txt") { consentNote.toByteArray() }
        if (selection.deviceInfo) entries += DiagnosticBundle.Entry("info/zarizeni.txt") { deviceInfo(nowMs).toByteArray() }
        if (selection.bleTraffic) {
            // Záznamy jsou v telefonu zapečetěné; do balíčku jdou rozšifrované (DiagnosticBundle k nim přidá dekódovaný výpis).
            sl.garminDirect.trafficLogs().forEach { f -> entries += DiagnosticBundle.Entry("ble/${f.name.removeSuffix(".enc")}") { sl.garminDirect.openLog(f) } }
            sl.garminDirect.ledgerFile().takeIf { it.exists() }?.let { f -> entries += DiagnosticBundle.Entry("ble/stazene-soubory.txt") { f.readBytes() } }
        }
        if (selection.rawFit) {
            // FIT jsou v telefonu zapečetěné klíčem z Keystore; do balíčku jdou rozšifrované, aby šly otevřít.
            sl.garminDirect.sealedFits().take(MAX_FITS).forEach { f ->
                entries += DiagnosticBundle.Entry("fit/${f.name.removeSuffix(".enc")}") { sl.garminDirect.openFit(f) }
            }
        }
        if (selection.appLog) DiagnosticsLog.files(context).forEach { f -> entries += DiagnosticBundle.Entry("app/${f.name}") { f.readBytes() } }
        val summary = file.outputStream().buffered().use { DiagnosticBundle.write(it, README, entries) }
        return file to summary
    }

    fun shareIntent(file: File): Intent {
        val uri: Uri = FileProvider.getUriForFile(context, "${context.packageName}.diagnostics", file)
        return Intent(Intent.ACTION_SEND)
            .setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .putExtra(Intent.EXTRA_SUBJECT, "pulse4 diagnostika")
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }

    /** Okamžitě smaže balíček (po uložení nebo zrušeném uložení). */
    fun discard(file: File) {
        file.delete()
    }

    /** Smaže prošlé balíčky (start aplikace, plánovaný úklid). */
    fun purgeExpired(nowMs: Long = System.currentTimeMillis()) = DiagnosticsRetention.purge(outDir, nowMs)

    /** Smaže vše diagnostické: záznamy provozu, log aplikace a vytvořené balíčky. Naměřená data zůstávají. */
    fun clearAll() {
        sl.garminDirect.clearTrafficLogs()
        DiagnosticsLog.clear(context)
        outDir.listFiles().orEmpty().forEach { it.delete() }
    }

    private fun deviceInfo(nowMs: Long): String {
        val gd = sl.garminDirect.status()
        val adapterOn = runCatchingCancellableOrNull { context.getSystemService(android.bluetooth.BluetoothManager::class.java)?.adapter?.isEnabled }
        return buildString {
            appendLine(tr("Vytvořeno: ${Instant.ofEpochMilli(nowMs)}", "Created: ${Instant.ofEpochMilli(nowMs)}"))
            appendLine("Aplikace: ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})${if (BuildConfig.DEBUG) " debug" else ""}")
            appendLine("Telefon: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            appendLine("Bluetooth zapnutý: ${adapterOn ?: "neznámo"}, oprávnění Zařízení v okolí: ${BlePermissions.granted(context)}")
            appendLine("Časové pásmo: ${sl.settings.zoneId}")
            appendLine()
            appendLine("Garmin přímo z hodinek (BLE):")
            appendLine("  spárováno: ${gd.address != null}, název: ${gd.name ?: "-"}, koexistence: ${gd.coexistenceMode}")
            with(gd.listen) {
                appendLine("  čtení vedle Garmin Connect: ${if (enabled) "zapnuté" else "vypnuté"} (${sl.garminDirect.listener.phase.value})")
                appendLine("  zachycený přenos: ${lastHeardMs?.let { Instant.ofEpochMilli(it) } ?: "nikdy"}, soubory: $files, neúplné: $incomplete")
            }
            with(sl.garminDirect.companion) {
                appendLine("  spojení bez Garmin Connect: ${phase.value}, hodinky chtějí upozornění: ${services.wanted.value}")
                appendLine("  přístup k upozorněním: ${PhoneNotificationService.granted(context)}, vybraných aplikací: ${notifiedApps.size}")
            }
            appendLine("  hodinky: ${sl.garminDirect.lastDeviceInfo() ?: tr("zatím nepřipojeno", "not connected yet")}")
            appendLine("  poslední synchronizace: ${gd.lastSyncMs?.let { Instant.ofEpochMilli(it) } ?: "-"}")
            appendLine("  poslední výsledek: ${gd.lastResult?.takeIf { it.isNotBlank() } ?: "-"}")
            appendLine("  záznam provozu: ${if (gd.recordTraffic) "zapnutý" else "vypnutý"}")
            val usb = sl.garminUsb.status()
            appendLine()
            appendLine("Garmin přes USB-C (MTP):")
            appendLine("  připojeno: ${usb.connectedName ?: "-"}, povoleno: ${usb.hasPermission}")
            appendLine("  poslední načtení: ${usb.lastSyncMs?.let { Instant.ofEpochMilli(it) } ?: "-"}")
            appendLine("  poslední výsledek: ${usb.lastResult?.takeIf { it.isNotBlank() } ?: "-"}")
        }
    }

    private inline fun <T> runCatchingCancellableOrNull(block: () -> T?): T? = app.pulse4.domain.runCatchingCancellable(block).getOrNull()

    companion object {
        private const val MAX_FITS = 60
        private const val K_SELECTION = "diagnostics.selection"
        val README = tr("""
            Diagnostika pulse4 pro ladění přímého spojení s Garmin hodinkami.
            OBSAHUJE ZDRAVOTNÍ ÚDAJE (tep, spánek, HRV, aktivity včetně GPS) a údaje o telefonu a hodinkách.
            Posílejte jen vývojáři, kterému důvěřujete, a nikam to veřejně nenahrávejte.

            Vývojář, kterému balíček pošlete, se stává správcem těchto údajů. Použije je jen k vyřešení vašeho
            hlášení, nikomu je nepředá a smaže je nejpozději do 30 dnů od přijetí. O dřívější smazání můžete
            požádat kdykoli na kontaktu v zásadách ochrany soukromí (Nastavení → O aplikaci).

            Sériové číslo hodinek je odstraněné. Záznamy Bluetooth provozu jsou bez obsahu zpráv, tedy i bez polohy;
            trasy GPS jsou jen v surových FIT souborech aktivit.

            info/   souhlas uživatele a údaje o aplikaci, telefonu a hodinkách (bez Bluetooth adresy)
            ble/    záznamy Bluetooth provozu (.gfdilog) a jejich dekódovaný výpis (.decoded.txt)
            fit/    surové FIT soubory stažené z hodinek
            app/    log aplikace (jen pokud byl v Nastavení → Diagnostika zapnutý)
        """, """
            Pulse4 diagnostics for debugging the direct connection to a Garmin watch.
            CONTAINS HEALTH DATA (heart rate, sleep, HRV, activities including GPS) and details of the phone and watch.
            Send it only to a developer you trust and never upload it publicly.
            The developer you send the package to becomes the controller of this data. They will use it only to solve
            your report, will not pass it on and will delete it within 30 days of receiving it. You can ask for earlier
            deletion at any time using the contact in the privacy policy (Settings → About the app).
            The watch serial number is removed. Bluetooth traffic logs do not hold message contents, so no location either;
            GPS routes are only in the raw FIT files of activities.
            info/   your consent and details of the app, phone and watch (without the Bluetooth address)
            ble/    Bluetooth traffic logs (.gfdilog) and their decoded listing (.decoded.txt)
            fit/    raw FIT files downloaded from the watch
            app/    app log (only if it was turned on in Settings → Diagnostics)""").trimIndent()
    }
}
