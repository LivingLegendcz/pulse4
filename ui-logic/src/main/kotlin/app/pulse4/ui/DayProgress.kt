package app.pulse4.ui

import app.pulse4.analytics.Baseline
import app.pulse4.analytics.NightDeviation
import app.pulse4.analytics.PersonalBand
import app.pulse4.analytics.RatedSession
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.WatchWindows
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId

/** O čem karta „Váš den“ mluví: ráno o noci, potom o tom, co se dnes už stalo. */
enum class DayStage { MORNING, DAY, EVENING }

enum class DayVerdict { MORE_ACTIVE, CALMER, USUAL, TRAINED, UNDERWAY }

/** Hodnota teď; [usualNow] je obvyklá hodnota ve stejnou dobu, `null` bez dostatku dní měřených po hodinách. */
data class ValueNow(val value: Double, val atMs: Long?, val usualNow: Double?)

/**
 * Dosavadní průběh dne. Kroky během dne jen rostou, proto se s celým dnem srovnají až večer. Výjimka je překročení
 * obvyklého rozmezí: to platí v kteroukoli hodinu. Body Battery a stres se srovnávají jen se stejnou dobou jiných dní.
 */
data class DayProgress(
    val stage: DayStage,
    val verdict: DayVerdict,
    val steps: Double? = null,
    val usualSteps: Double? = null,
    val battery: ValueNow? = null,
    val batteryPeak: Double? = null,
    val stress: ValueNow? = null,
    val activities: List<RatedSession> = emptyList(),
) {
    companion object {
        private val NOON = LocalTime.NOON
        private val EVENING = LocalTime.of(21, 0)
        /** Starší vzorek Body Battery už není „teď“ a v jiném dni už není „ve stejnou dobu“. */
        private const val FRESH_MS = 2 * 3_600_000L

        fun of(rows: List<MetricObservation>, activities: List<RatedSession>, nowMs: Long, zone: ZoneId): DayProgress {
            val now = Instant.ofEpochMilli(nowMs).atZone(zone)
            val today = now.toLocalDate()
            val byType = rows.filter { !it.deleted && it.localDate != null }.groupBy { it.type }
            fun days(type: MetricType) = byType[type].orEmpty().groupBy { LocalDate.parse(it.localDate) }
            val stepDays = days(MetricType.STEPS)
            val steps = stepDays[today]?.let { Aggregation.value(MetricType.STEPS, it) }
            val history = previous(today).mapNotNull { d -> stepDays[d]?.let { Aggregation.value(MetricType.STEPS, it) } }
            val band = history.takeIf { it.size >= NightDeviation.MIN_HISTORY }?.let { PersonalBand.of(it) }
            val battery = battery(days(MetricType.BODY_BATTERY), today, nowMs)
            val stress = stress(days(MetricType.STRESS), today)
            val nothingYet = steps == null && battery == null && stress == null
            val stage = when {
                activities.isEmpty() && (now.toLocalTime() < NOON || nothingYet) -> DayStage.MORNING
                now.toLocalTime() < EVENING -> DayStage.DAY
                else -> DayStage.EVENING
            }
            return DayProgress(
                stage = stage,
                verdict = verdict(stage, steps, band, activities.isNotEmpty()),
                steps = steps,
                usualSteps = band?.median,
                battery = battery,
                batteryPeak = days(MetricType.BODY_BATTERY)[today]?.let { Aggregation.value(MetricType.BODY_BATTERY, it) },
                stress = stress,
                activities = activities,
            )
        }

        private fun verdict(stage: DayStage, steps: Double?, band: PersonalBand.Band?, trained: Boolean): DayVerdict = when {
            steps != null && band != null && steps > band.high -> DayVerdict.MORE_ACTIVE
            trained -> DayVerdict.TRAINED
            stage != DayStage.EVENING || steps == null || band == null -> DayVerdict.UNDERWAY
            steps < band.low -> DayVerdict.CALMER
            else -> DayVerdict.USUAL
        }

        private fun previous(today: LocalDate) = (1L..NightDeviation.WINDOW_DAYS).map { today.minusDays(it) }

        private fun battery(days: Map<LocalDate, List<MetricObservation>>, today: LocalDate, nowMs: Long): ValueNow? {
            val last = windows(days[today]).maxByOrNull { it.startUtcMs }?.takeIf { nowMs - it.startUtcMs in 0..FRESH_MS } ?: return null
            val time = time(last)
            val same = previous(today).mapNotNull { d ->
                windows(days[d]).filter { time(it) <= time }.maxByOrNull { it.startUtcMs }
                    ?.takeIf { time.toSecondOfDay() - time(it).toSecondOfDay() <= FRESH_MS / MS }?.value
            }
            return ValueNow(last.value, last.startUtcMs, usual(same))
        }

        /** Průměr stresu od půlnoci; se stejnou částí jiných dní ho jde srovnat jen z oken přímo z hodinek. */
        private fun stress(days: Map<LocalDate, List<MetricObservation>>, today: LocalDate): ValueNow? {
            val value = days[today]?.let { Aggregation.value(MetricType.STRESS, it) } ?: return null
            val own = days[today].orEmpty()
            val until = own.takeIf { it.all(WatchWindows::isWindow) }?.maxOf(::time)
            val same = if (until == null) emptyList() else previous(today).mapNotNull { d ->
                days[d].orEmpty().filter { WatchWindows.isWindow(it) && time(it) <= until }.map { it.value }.takeIf { it.isNotEmpty() }?.average()
            }
            return ValueNow(value, null, usual(same))
        }

        private const val MS = 1000L
        private const val MEDIAN = 0.5

        private fun windows(day: List<MetricObservation>?) = day.orEmpty().filter(WatchWindows::isWindow).map(WatchWindows::lastSample)

        private fun time(row: MetricObservation): LocalTime = Instant.ofEpochMilli(row.startUtcMs).atZone(ZoneId.of(row.zoneId)).toLocalTime()

        private fun usual(values: List<Double>): Double? = values.takeIf { it.size >= NightDeviation.MIN_HISTORY }?.let { Baseline.percentile(it.sorted(), MEDIAN) }
    }
}
