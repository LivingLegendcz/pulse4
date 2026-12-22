package app.pulse4.android.ui

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.runCatchingCancellable
import java.time.LocalDate

/**
 * Karta EKG a stav pilíře „Tělo“ na obrazovce Dnes pracují jen s nedávným záznamem. Měsíce starý záznam (dříve se
 * bral poslední vůbec) by na přehledu dne vypadal jako aktuální nález; v historii metriky zůstává dostupný.
 */
internal object DashboardEcg {
    const val MAX_AGE_DAYS = 30L

    fun recent(obs: MetricObservation?, today: LocalDate): MetricObservation? {
        val day = obs?.localDate?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() } ?: return null
        return obs.takeIf { !day.isBefore(today.minusDays(MAX_AGE_DAYS)) }
    }
}
