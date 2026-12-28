package app.pulse4.fit

import app.pulse4.domain.MetricType
import com.garmin.fit.MonitoringMesg
import kotlin.math.floor

/**
 * Součty dne ze shrnujících záznamů monitoringu. Hodinky je píšou na začátek a na konec souboru, tedy i přesně
 * o půlnoci: jeden záznam na druh pohybu se stavem od půlnoci a počtem uplynulých minut dne ([MonitoringMesg.getDurationMin]).
 * Klidové kalorie hodinky neposílají, jen klidový výdej za celý den; Garmin Connect z něj počítá poměrnou část.
 */
internal class MonitoringTotals {
    private class State(val minutes: Int) {
        val distanceM = HashMap<Int, Double>()
        val activeKcal = HashMap<Int, Int>()
    }

    private val states = LinkedHashMap<Long, State>()
    private val ascentM = HashMap<Long, Double>()

    /** Klidový výdej za den v kcal (`monitoring_info`). */
    var restingKcalPerDay: Int? = null

    fun add(m: MonitoringMesg) {
        val time = m.timestamp?.timestamp ?: return
        m.getFieldLongValue(TOTAL_ASCENT_MM)?.let { ascentM[time] = it / MM_PER_M }
        val minutes = m.durationMin?.takeIf { it in 1..MAX_DAY_MINUTES }
        val activity = m.activityType?.value?.toInt()
        if (minutes == null || activity == null) return
        val state = states.getOrPut(time) { State(minutes) }
        m.distance?.toDouble()?.takeIf { it in 0.0..WatchDayLimits.DISTANCE_M }?.let { state.distanceM[activity] = it }
        m.activeCalories?.takeIf { it in 0..WatchDayLimits.CALORIES }?.let { state.activeKcal[activity] = it }
    }

    fun totals(toMs: (Long) -> Long): List<DayTotal> = states.flatMap { (time, state) ->
        val active = state.activeKcal.values.takeIf { it.isNotEmpty() }?.sum()
        val resting = restingKcalPerDay?.takeIf { it in RESTING_RANGE }?.let { it * state.minutes / MINUTES_PER_DAY }
        val ascent = ascentM[time]?.takeIf { it <= WatchDayLimits.ASCENT_M }
        listOfNotNull(
            if (active != null && resting != null) MetricType.CALORIES to (active + resting).toDouble() else null,
            active?.let { MetricType.ACTIVE_CALORIES to it.toDouble() },
            state.distanceM.values.takeIf { it.isNotEmpty() }?.let { MetricType.DISTANCE to it.sum() },
            ascent?.let { MetricType.FLOORS to floors(it) },
            ascent?.let { MetricType.ASCENT to it },
        ).map { (type, value) -> DayTotal(type, toMs(time), value) }
    }

    companion object {
        /** Jedno patro Garminu jsou 3 metry (10 stop). */
        fun floors(ascentM: Double): Double = floor(ascentM / FLOOR_M)

        private const val FLOOR_M = 3.048

        /** Nastoupáno od půlnoci v milimetrech; pole veřejný profil nepopisuje, viz docs/garmin-ble-provenance.md. */
        private const val TOTAL_ASCENT_MM = 35
        private const val MM_PER_M = 1_000.0
        private const val MINUTES_PER_DAY = 1_440

        /** Den se změnou času má až 25 hodin. */
        private const val MAX_DAY_MINUTES = 1_500
        private val RESTING_RANGE = 500..6_000
    }
}
