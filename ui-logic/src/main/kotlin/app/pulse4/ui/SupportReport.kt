package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.provider.SyncArea
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Stav jedné oblasti synchronizace, jak je uložen v databázi (bez naměřených hodnot). */
data class AreaSyncStatus(val area: String, val lastSuccessMs: Long?, val lastAttemptMs: Long?, val lastError: String?)

/** Jedno ukončení procesu aplikace, jak ho eviduje Android (důvod a čas, bez výpisu zásobníku). */
data class ProcessExit(val reason: String, val atMs: Long, val description: String?) {
    companion object { const val USER_REQUESTED = "USER_REQUESTED" }
}

/**
 * Stav jednorázové údržby dat na pozadí (G-07), například úklidu vymyšlených hodnot starších aktivit. Jen jestli
 * doběhla a kolikrát selhala, žádná data uživatele.
 */
data class MaintenanceStatus(val task: String, val state: State, val failures: Int = 0) {
    enum class State { DONE, PENDING, ABANDONED }
}

/**
 * Výměna schopností s kontakty (I-09), bez identit: kolik kontaktů oznámilo, čemu jejich aplikace rozumí, kolik má
 * verzi, která to ještě oznamovat neumí, a kolik zpráv kterého druhu čeká, až si příjemce aplikaci aktualizuje.
 * Čekat může i zpráva pro kontakt, který schopnosti oznámil: jeho verze je novější než [legacy], ale ten druh nezná.
 */
data class ProtocolStatus(val contacts: Int, val announced: Int, val legacy: Int, val waitingForUpgrade: Map<String, Int>)

/**
 * Pád aplikace zaznamenaný v telefonu (I-09): čas, číslo sestavení a třídy výjimek s místy v kódu. Text výjimek se
 * nezapisuje, mohou v něm být údaje uživatele.
 */
data class CrashRecord(val atMs: Long, val versionCode: Int, val summary: String)

/**
 * Zpráva o stavu pro vývojáře (I-09): verze, poslední úspěch a chyba každé oblasti synchronizace a poslední
 * ukončení procesu. Neobsahuje zdravotní údaje, přihlašovací údaje ani adresy; uživatel ji sám zkopíruje a pošle.
 * Aplikace nic neodesílá.
 */
object SupportReport {
    private const val MAX_TEXT = 120
    private const val MAX_EXITS = 5
    private const val MAX_CRASH_TEXT = 400
    private const val HOUR_MS = 3_600_000L
    private const val LONG_TOKEN = 20
    private val email = Regex("""[\w.+-]+@[\w-]+(\.[\w-]+)+""")
    private val url = Regex("""https?://\S+""")
    // Dlouhý řetězec s číslicí: názvy tříd výjimek zůstanou čitelné, tokeny a identifikátory ne.
    private val token = Regex("""(?=[A-Za-z_\-+/=]*\d)[A-Za-z0-9_\-+/=]{$LONG_TOKEN,}""")
    private val stamp = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm 'UTC'").withZone(ZoneOffset.UTC)

    /** Zkrátí text chyby a odstraní z něj e-maily, adresy a dlouhé řetězce, které by mohly být tokenem. */
    fun redact(raw: String?): String? {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return null
        return text.replace(email, "<e-mail>").replace(url, "<url>").replace(token, tr("<skryto>", "<hidden>"))
            .replace(Regex("""\s+"""), " ").take(MAX_TEXT)
    }

    /** Oblasti, které mají zapsanou chybu; pro krátké upozornění v Nastavení. */
    fun failing(areas: List<AreaSyncStatus>): List<AreaSyncStatus> = areas.filter { !it.lastError.isNullOrBlank() }

    /** Oblast synchronizace slovy a se zdrojem, např. `withings.sub.SLEEP` = „spánek (Withings)“; neznámá zůstane, jak je. */
    fun areaLabel(area: String): String {
        val name = when (val key = area.substringAfterLast('.')) {
            "ECG" -> tr("EKG", "ECG")
            "DAILY_ACTIVITY" -> tr("denní aktivita", "daily activity")
            "WORKOUTS" -> tr("tréninky", "workouts")
            else -> SyncArea.entries.firstOrNull { it.name == key }?.let(GarminSyncSummary::areaName)
        }
        val source = when (area.substringBeforeLast('.', "")) {
            "" -> "Garmin"
            "withings", "withings.sub" -> "Withings"
            "hc" -> "Health Connect"
            else -> null
        }
        return if (name == null || source == null) area else "$name ($source)"
    }

    /** Údržba, která byla po opakovaných chybách vzdána; pro krátké upozornění v Nastavení. */
    fun abandoned(maintenance: List<MaintenanceStatus>): List<MaintenanceStatus> =
        maintenance.filter { it.state == MaintenanceStatus.State.ABANDONED }

    /** Pády zaznamenané v sestavení [versionCode]; pro krátké upozornění v Nastavení. */
    fun crashesIn(versionCode: Int, crashes: List<CrashRecord>): Int = crashes.count { it.versionCode == versionCode }

    fun build(
        versionName: String,
        versionCode: Int,
        sdk: Int,
        nowMs: Long,
        areas: List<AreaSyncStatus>,
        exits: List<ProcessExit>,
        maintenance: List<MaintenanceStatus> = emptyList(),
        protocol: ProtocolStatus? = null,
        crashes: List<CrashRecord>? = null,
    ): String = buildString {
        appendLine("Pulse4 $versionName (build $versionCode), Android SDK $sdk")
        appendLine(tr("Vytvořeno: ${stamp.format(Instant.ofEpochMilli(nowMs))}", "Created: ${stamp.format(Instant.ofEpochMilli(nowMs))}"))
        appendLine("Synchronizace:")
        if (areas.isEmpty()) appendLine(tr("- zatím žádný záznam", "- no record yet"))
        areas.sortedBy { it.area }.forEach { a ->
            val success = a.lastSuccessMs?.let { tr("úspěch před ${age(nowMs, it)}", "success ${age(nowMs, it)} ago") } ?: tr("bez úspěchu", "no success")
            val attempt = a.lastAttemptMs?.let { tr(", pokus před ${age(nowMs, it)}", ", attempt ${age(nowMs, it)} ago") }.orEmpty()
            val error = redact(a.lastError)?.let { tr(", chyba: $it", ", error: $it") }.orEmpty()
            appendLine("- ${a.area}: $success$attempt$error")
        }
        appendLine(tr("Ukončení procesu:", "Process exits:"))
        if (exits.isEmpty()) appendLine(tr("- žádné v evidenci systému", "- none in the system's records"))
        exits.sortedByDescending { it.atMs }.take(MAX_EXITS).forEach { e ->
            val note = redact(e.description)?.let { " ($it)" }.orEmpty()
            appendLine("- ${stamp.format(Instant.ofEpochMilli(e.atMs))}: ${e.reason}$note")
        }
        if (maintenance.isNotEmpty()) appendLine(tr("Údržba dat:", "Data maintenance:"))
        maintenance.forEach { m -> appendLine("- ${m.task}: ${maintenanceState(m)}") }
        protocol?.let { appendProtocol(it) }
        crashes?.let { appendCrashes(it) }
    }.trimEnd()

    private fun StringBuilder.appendProtocol(p: ProtocolStatus) {
        val silent = (p.contacts - p.announced - p.legacy).coerceAtLeast(0)
        appendLine("Kontakty a verze aplikace:")
        appendLine(tr(
            "- kontaktů ${p.contacts}: co jejich aplikace umí, oznámilo ${p.announced}, na to má příliš starou verzi ${p.legacy}, bez odpovědi $silent",
            "- contacts ${p.contacts}: reported what their app can do ${p.announced}, version too old to report it ${p.legacy}, no answer $silent",
        ))
        val waiting = p.waitingForUpgrade.values.sum()
        val kinds = p.waitingForUpgrade.toSortedMap().entries.joinToString { "${it.key} ${it.value}×" }.let { if (it.isEmpty()) "" else " ($it)" }
        appendLine(tr(
            "- zpráv, které příjemcova verze aplikace ještě nezná a odejdou po její aktualizaci: $waiting$kinds",
            "- messages the recipient's app version does not know yet, sent once it is updated: $waiting$kinds",
        ))
    }

    private fun StringBuilder.appendCrashes(crashes: List<CrashRecord>) {
        appendLine(tr("Pády aplikace (záznam v telefonu):", "App crashes (recorded on the phone):"))
        if (crashes.isEmpty()) appendLine(tr("- žádné", "- none"))
        crashes.sortedByDescending { it.atMs }.forEach { c ->
            val summary = c.summary.replace(Regex("""\s+"""), " ").take(MAX_CRASH_TEXT)
            appendLine("- ${stamp.format(Instant.ofEpochMilli(c.atMs))}, build ${c.versionCode}: $summary")
        }
    }

    private fun maintenanceState(m: MaintenanceStatus): String = when (m.state) {
        MaintenanceStatus.State.DONE -> "hotovo"
        MaintenanceStatus.State.PENDING -> if (m.failures > 0) tr("probíhá, chyby: ${m.failures}", "running, errors: ${m.failures}") else tr("probíhá", "running")
        MaintenanceStatus.State.ABANDONED -> tr("vzdáno, chyby: ${m.failures}", "given up, errors: ${m.failures}")
    }

    private fun age(nowMs: Long, thenMs: Long): String {
        val hours = ((nowMs - thenMs).coerceAtLeast(0L)) / HOUR_MS
        return if (hours < 1) tr("méně než hodinou", "less than an hour") else "$hours h"
    }
}
