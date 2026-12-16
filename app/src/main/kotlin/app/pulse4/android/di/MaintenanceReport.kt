package app.pulse4.android.di

import app.pulse4.ui.MaintenanceStatus

/**
 * Stav jednorázové údržby dat pro zprávu o stavu (G-07). Úklid vymyšlených hodnot aktivit, který byl po opakovaných
 * chybách vzdán, se dřív zapsal stejně jako hotový a nikde nebyl vidět; teď ho zpráva o stavu uvede zvlášť.
 */
internal object MaintenanceReport {
    /** Název úklidu ve zprávě o stavu; shodný s názvem úlohy ve WorkManageru, aby šel dohledat v kódu. */
    const val FABRICATED_CLEANUP = "fabricated-activity-cleanup"

    /** Čte jen příznaky v nastavení (může sáhnout do databáze, proto mimo hlavní vlákno). */
    fun statuses(getRaw: (String) -> String?): List<MaintenanceStatus> = listOf(fabricatedCleanup(getRaw))

    private fun fabricatedCleanup(getRaw: (String) -> String?): MaintenanceStatus {
        val failures = getRaw(ServiceMigrations.KEY_FABRICATED_CLEANUP_FAILURES)?.toIntOrNull() ?: 0
        val state = when {
            getRaw(ServiceMigrations.KEY_FABRICATED_CLEANUP_V2) != null -> MaintenanceStatus.State.DONE
            getRaw(ServiceMigrations.KEY_FABRICATED_CLEANUP_ABANDONED) != null -> MaintenanceStatus.State.ABANDONED
            else -> MaintenanceStatus.State.PENDING
        }
        return MaintenanceStatus(FABRICATED_CLEANUP, state, failures)
    }
}
