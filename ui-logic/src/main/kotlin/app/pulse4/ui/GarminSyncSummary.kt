package app.pulse4.ui

import app.pulse4.provider.AreaResult
import app.pulse4.provider.SyncArea

/**
 * Hláška po ručně spuštěné synchronizaci Garminu v Nastavení. Počítá se všemi výsledky oblasti: odložená oblast
 * (limit služby) a oblast přeskočená kvůli dřívějšímu odkladu dřív nepatřily nikam, takže odklad všech oblastí
 * vypadal jako „Synchronizace Garmin selhala ()“. Počty mají správné tvary po číslovce (H2-09).
 */
object GarminSyncSummary {
    fun areaName(a: SyncArea): String = when (a) {
        SyncArea.SLEEP -> "spánek"
        SyncArea.HRV -> "HRV"
        SyncArea.BODY_BATTERY -> "Body Battery"
        SyncArea.HEART_RATE -> "tep"
        SyncArea.STEPS_STRESS -> "kroky a stres"
        SyncArea.ACTIVITIES -> "aktivity"
        SyncArea.WEIGHT -> "váha"
    }

    /** `null` = synchronizace už běží (single-flight vrátil prázdný výsledek). */
    fun summarize(res: Map<SyncArea, AreaResult>?, fmt: Fmt): String = when {
        res == null -> "Synchronizace již probíhá."
        res.isEmpty() -> "Garmin nemá žádnou oblast k synchronizaci."
        else -> describe(res, fmt)
    }

    private fun describe(res: Map<SyncArea, AreaResult>, fmt: Fmt): String {
        val ok = res.values.filterIsInstance<AreaResult.Success>()
        val saved = ok.sumOf { it.saved }
        val deferred = res.entries.mapNotNull { (a, r) -> (r as? AreaResult.Deferred)?.let { "${areaName(a)} (další pokus ${fmt.time(it.untilMs)})" } }
        val skipped = res.entries.filter { it.value == AreaResult.Skipped }.map { areaName(it.key) }
        val problems = res.entries.mapNotNull { (a, r) -> problem(a, r) }
        val parts = mutableListOf(
            when {
                ok.size == res.size -> "Garmin synchronizován (${CzechPlural.areas(ok.size)}, ${savedText(saved)})."
                ok.isNotEmpty() -> "Garmin částečně synchronizován (${ok.size}/${CzechPlural.areas(res.size)}, ${savedText(saved)})."
                problems.isEmpty() -> "Garmin teď nic nestáhl."
                else -> "Synchronizace Garmin selhala."
            },
        )
        if (deferred.isNotEmpty()) parts += "Odloženo kvůli limitu služby: ${deferred.joinToString(", ")}."
        if (skipped.isNotEmpty()) parts += "Čeká na dřívější odklad: ${skipped.joinToString(", ")}."
        if (problems.isNotEmpty()) parts += "Chyby: ${problems.joinToString(", ")}."
        if (ok.isEmpty() && problems.isNotEmpty()) parts += "Zkontrolujte klíč nebo přihlášení."
        return parts.joinToString(" ")
    }

    private fun problem(a: SyncArea, r: AreaResult): String? = when (r) {
        is AreaResult.Failed -> "${areaName(a)}: ${Labels.error(r.error)}"
        is AreaResult.NeedsUser -> "${areaName(a)}: ${Labels.action(r.action)}"
        else -> null
    }

    private fun savedText(n: Int) = "${CzechPlural.word(n, "uložen", "uloženy", "uloženo")} ${CzechPlural.records(n)}"
}
