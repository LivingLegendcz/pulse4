package app.pulse4.ui

import app.pulse4.analytics.Readiness
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import java.time.LocalDate

/**
 * Vstupy skóre „Připravenost“ z uložených měření za pevné okno: dnešek a [Readiness.BASELINE_DAYS] dní před ním.
 * Okno nesouvisí s přepínačem délky grafů; stejná data dají stejné skóre, ať grafy ukazují 7 nebo 90 dní.
 */
object ReadinessWindow {
    private val typeOf: Map<Readiness.Signal, MetricType> = mapOf(
        Readiness.Signal.HRV to MetricType.HRV,
        Readiness.Signal.RESTING_HR to MetricType.RESTING_HEART_RATE,
        Readiness.Signal.SLEEP_SCORE to MetricType.SLEEP_SCORE,
        Readiness.Signal.BODY_BATTERY_PEAK to MetricType.BODY_BATTERY,
    )

    /** Typy měření, které je potřeba načíst za dny [firstDay]..dnes. */
    val TYPES: List<MetricType> = typeOf.values.toList()

    /** První den okna (včetně). */
    fun firstDay(today: LocalDate): LocalDate = today.minusDays(Readiness.BASELINE_DAYS.toLong())

    /** Denní hodnoty se skládají stejně jako v grafech ([Aggregation]); den bez měření do základny nevstupuje. */
    fun inputs(rows: List<MetricObservation>, today: LocalDate): Readiness.Inputs {
        val live = rows.filter { !it.deleted }
        val signals = typeOf.mapValues { (_, type) ->
            val byDate = live.filter { it.type == type }.groupBy { it.localDate }
            val history = (Readiness.BASELINE_DAYS downTo 1).mapNotNull { back ->
                Aggregation.value(type, byDate[today.minusDays(back.toLong()).toString()].orEmpty())
            }
            Readiness.Daily(Aggregation.value(type, byDate[today.toString()].orEmpty()), history)
        }
        return Readiness.Inputs(signals)
    }
}
