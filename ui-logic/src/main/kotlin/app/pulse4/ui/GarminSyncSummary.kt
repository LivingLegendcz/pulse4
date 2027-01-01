package app.pulse4.ui

import app.pulse4.domain.tr
import app.pulse4.provider.AreaResult
import app.pulse4.provider.SyncArea

/**
 * Hláška po ručně spuštěné synchronizaci Garminu v Nastavení. Počítá se všemi výsledky oblasti: odložená oblast
 * (limit služby) a oblast přeskočená kvůli dřívějšímu odkladu dřív nepatřily nikam, takže odklad všech oblastí
 * vypadal jako „Synchronizace Garmin selhala ()“. Počty mají správné tvary po číslovce (H2-09).
 */
object GarminSyncSummary {
    fun areaName(a: SyncArea): String = when (a) {
        SyncArea.SLEEP -> tr("spánek", "sleep")
        SyncArea.HRV -> "HRV"
        SyncArea.BODY_BATTERY -> "Body Battery"
        SyncArea.HEART_RATE -> tr("tep", "heart rate")
        SyncArea.STEPS_STRESS -> tr("kroky a stres", "steps and stress")
        SyncArea.ACTIVITIES -> tr("aktivity", "activities")
        SyncArea.HEALTH_SNAPSHOT -> tr("zdravotní snímky", "Health Snapshots")
        SyncArea.WEIGHT -> tr("váha", "weight")
    }

    /** `null` = synchronizace už běží (single-flight vrátil prázdný výsledek). */
    fun summarize(res: Map<SyncArea, AreaResult>?, fmt: Fmt): String = when {
        res == null -> tr("Synchronizace již probíhá.", "A sync is already running.")
        res.isEmpty() -> tr("Garmin nemá žádnou oblast k synchronizaci.", "Garmin has no area to sync.")
        else -> describe(res, fmt)
    }

    private fun describe(res: Map<SyncArea, AreaResult>, fmt: Fmt): String {
        val ok = res.values.filterIsInstance<AreaResult.Success>()
        val saved = ok.sumOf { it.saved }
        val deferred = res.entries.mapNotNull { (a, r) -> (r as? AreaResult.Deferred)?.let { tr(
            "${areaName(a)} (další pokus ${fmt.time(it.untilMs)})",
            "${areaName(a)} (next attempt ${fmt.time(it.untilMs)})",
        ) } }
        val skipped = res.entries.filter { it.value == AreaResult.Skipped }.map { areaName(it.key) }
        val problems = res.entries.mapNotNull { (a, r) -> problem(a, r) }
        val parts = mutableListOf(
            when {
                ok.size == res.size -> tr(
                    "Garmin synchronizován (${CzechPlural.areas(ok.size)}, ${savedText(saved)}).",
                    "Garmin synced (${CzechPlural.areas(ok.size)}, ${savedText(saved)}).",
                )
                ok.isNotEmpty() -> tr(
                    "Garmin částečně synchronizován (${ok.size}/${CzechPlural.areas(res.size)}, ${savedText(saved)}).",
                    "Garmin partly synced (${ok.size}/${CzechPlural.areas(res.size)}, ${savedText(saved)}).",
                )
                problems.isEmpty() -> tr("Garmin teď nic nestáhl.", "Garmin downloaded nothing now.")
                else -> tr("Synchronizace Garmin selhala.", "Garmin sync failed.")
            },
        )
        if (deferred.isNotEmpty()) parts += tr(
            "Odloženo kvůli limitu služby: ${deferred.joinToString(", ")}.",
            "Postponed because of the service limit: ${deferred.joinToString(", ")}.",
        )
        if (skipped.isNotEmpty()) parts += tr("Čeká na dřívější odklad: ${skipped.joinToString(", ")}.", "Waiting for an earlier delay: ${skipped.joinToString(", ")}.")
        if (problems.isNotEmpty()) parts += tr("Chyby: ${problems.joinToString(", ")}.", "Errors: ${problems.joinToString(", ")}.")
        if (ok.isEmpty() && problems.isNotEmpty()) parts += tr("Zkontrolujte klíč nebo přihlášení.", "Check the key or the sign-in.")
        return parts.joinToString(" ")
    }

    private fun problem(a: SyncArea, r: AreaResult): String? = when (r) {
        is AreaResult.Failed -> "${areaName(a)}: ${Labels.error(r.error)}"
        is AreaResult.NeedsUser -> "${areaName(a)}: ${Labels.action(r.action)}"
        else -> null
    }

    private fun savedText(n: Int) = "${CzechPlural.word(n, "uložen", "uloženy", "uloženo", "saved", "saved")} ${CzechPlural.records(n)}"
}
