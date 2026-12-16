package app.pulse4.ui

import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Stav jedné oblasti synchronizace, jak je uložen v databázi (bez naměřených hodnot). */
data class AreaSyncStatus(val area: String, val lastSuccessMs: Long?, val lastAttemptMs: Long?, val lastError: String?)

/** Jedno ukončení procesu aplikace, jak ho eviduje Android (důvod a čas, bez výpisu zásobníku). */
data class ProcessExit(val reason: String, val atMs: Long, val description: String?)

/**
 * Stav jednorázové údržby dat na pozadí (G-07), například úklidu vymyšlených hodnot starších aktivit. Jen jestli
 * doběhla a kolikrát selhala, žádná data uživatele.
 */
data class MaintenanceStatus(val task: String, val state: State, val failures: Int = 0) {
    enum class State { DONE, PENDING, ABANDONED }
}

/**
 * Zpráva o stavu pro vývojáře (I-09): verze, poslední úspěch a chyba každé oblasti synchronizace a poslední
 * ukončení procesu. Neobsahuje zdravotní údaje, přihlašovací údaje ani adresy; uživatel ji sám zkopíruje a pošle.
 * Aplikace nic neodesílá.
 */
object SupportReport {
    private const val MAX_TEXT = 120
    private const val MAX_EXITS = 5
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
        return text.replace(email, "<e-mail>").replace(url, "<url>").replace(token, "<skryto>")
            .replace(Regex("""\s+"""), " ").take(MAX_TEXT)
    }

    /** Oblasti, které mají zapsanou chybu; pro krátké upozornění v Nastavení. */
    fun failing(areas: List<AreaSyncStatus>): List<AreaSyncStatus> = areas.filter { !it.lastError.isNullOrBlank() }

    /** Údržba, která byla po opakovaných chybách vzdána; pro krátké upozornění v Nastavení. */
    fun abandoned(maintenance: List<MaintenanceStatus>): List<MaintenanceStatus> =
        maintenance.filter { it.state == MaintenanceStatus.State.ABANDONED }

    fun build(
        versionName: String,
        versionCode: Int,
        sdk: Int,
        nowMs: Long,
        areas: List<AreaSyncStatus>,
        exits: List<ProcessExit>,
        maintenance: List<MaintenanceStatus> = emptyList(),
    ): String = buildString {
        appendLine("Pulse4 $versionName (build $versionCode), Android SDK $sdk")
        appendLine("Vytvořeno: ${stamp.format(Instant.ofEpochMilli(nowMs))}")
        appendLine("Synchronizace:")
        if (areas.isEmpty()) appendLine("- zatím žádný záznam")
        areas.sortedBy { it.area }.forEach { a ->
            val success = a.lastSuccessMs?.let { "úspěch před ${age(nowMs, it)}" } ?: "bez úspěchu"
            val attempt = a.lastAttemptMs?.let { ", pokus před ${age(nowMs, it)}" }.orEmpty()
            val error = redact(a.lastError)?.let { ", chyba: $it" }.orEmpty()
            appendLine("- ${a.area}: $success$attempt$error")
        }
        appendLine("Ukončení procesu:")
        if (exits.isEmpty()) appendLine("- žádné v evidenci systému")
        exits.sortedByDescending { it.atMs }.take(MAX_EXITS).forEach { e ->
            val note = redact(e.description)?.let { " ($it)" }.orEmpty()
            appendLine("- ${stamp.format(Instant.ofEpochMilli(e.atMs))}: ${e.reason}$note")
        }
        if (maintenance.isNotEmpty()) appendLine("Údržba dat:")
        maintenance.forEach { m -> appendLine("- ${m.task}: ${maintenanceState(m)}") }
    }.trimEnd()

    private fun maintenanceState(m: MaintenanceStatus): String = when (m.state) {
        MaintenanceStatus.State.DONE -> "hotovo"
        MaintenanceStatus.State.PENDING -> if (m.failures > 0) "probíhá, chyby: ${m.failures}" else "probíhá"
        MaintenanceStatus.State.ABANDONED -> "vzdáno, chyby: ${m.failures}"
    }

    private fun age(nowMs: Long, thenMs: Long): String {
        val hours = ((nowMs - thenMs).coerceAtLeast(0L)) / HOUR_MS
        return if (hours < 1) "méně než hodinou" else "$hours h"
    }
}
