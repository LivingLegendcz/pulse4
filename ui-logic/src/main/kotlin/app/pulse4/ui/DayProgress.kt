package app.pulse4.ui

import app.pulse4.analytics.Baseline
import app.pulse4.analytics.NightDeviation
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

enum class DayVerdict { MORE_STEPS, FEWER_STEPS, USUAL_STEPS, TRAINED, UNDERWAY }

/**
 * Kroky proti obvyklému dni, který karta ukazuje jako číslo. Rozhoduje rozdíl od něj, ne osobní pásmo: kroky mezi dny
 * hodně kolísají, takže do pásma ± 2 SD se vejde i den s třetinou kroků a nadpis pak odporoval číslům pod sebou.
 */
object StepsVsUsual {
    /** Do tohoto rozdílu je to „jako obvykle“; uvádí ho i vysvětlení na kartě. */
    const val TOLERANCE_PERCENT = 15
    private const val PERCENT = 100.0

    fun of(steps: Double, usual: Double): DayVerdict = when {
        steps > usual * (1 + TOLERANCE_PERCENT / PERCENT) -> DayVerdict.MORE_STEPS
        steps < usual * (1 - TOLERANCE_PERCENT / PERCENT) -> DayVerdict.FEWER_STEPS
        else -> DayVerdict.USUAL_STEPS
    }
}

/** Hodnota teď; [usualNow] je obvyklá hodnota ve stejnou dobu, `null` bez dostatku dní měřených po hodinách. */
data class ValueNow(val value: Double, val atMs: Long?, val usualNow: Double?)

/**
 * Dosavadní průběh dne. Kroky během dne jen rostou, proto se s celým dnem srovnají až večer a jen z čerstvých dat.
 * Výjimka je víc kroků než za obvyklý den: to platí v kteroukoli hodinu. Body Battery a stres se srovnávají jen se stejnou dobou jiných dní.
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

        /** Kdy začne karta mluvit o něčem jiném, i když nová data nepřijdou: v poledne, večer a o půlnoci. */
        fun nextStageMs(nowMs: Long, zone: ZoneId): Long {
            val now = Instant.ofEpochMilli(nowMs).atZone(zone)
            val today = now.toLocalDate()
            return listOf(today.atTime(NOON), today.atTime(EVENING), today.plusDays(1).atStartOfDay())
                .map { it.atZone(zone) }.first { it > now }.toInstant().toEpochMilli()
        }

        /** [stepsSyncedMs] je poslední úspěšné stažení kroků; bez čerstvých dat by večer „méně kroků“ nemusela být pravda. */
        fun of(rows: List<MetricObservation>, activities: List<RatedSession>, nowMs: Long, zone: ZoneId, stepsSyncedMs: Long? = null): DayProgress {
            val now = Instant.ofEpochMilli(nowMs).atZone(zone)
            val today = now.toLocalDate()
            val byType = rows.filter { !it.deleted && it.localDate != null }.groupBy { it.type }
            fun days(type: MetricType) = byType[type].orEmpty().groupBy { LocalDate.parse(it.localDate) }
            val stepDays = days(MetricType.STEPS)
            val steps = stepDays[today]?.let { Aggregation.value(MetricType.STEPS, it) }
            val history = previous(today).mapNotNull { d -> stepDays[d]?.let { Aggregation.value(MetricType.STEPS, it) } }
            val usualSteps = usual(history)
            val battery = battery(days(MetricType.BODY_BATTERY), today, nowMs)
            val stress = stress(days(MetricType.STRESS), today)
            val knownAt = listOfNotNull(stepsSyncedMs, battery?.atMs) + stepDays[today].orEmpty().mapNotNull { it.endUtcMs }
            val fresh = knownAt.any { nowMs - it in 0..FRESH_MS }
            val nothingYet = steps == null && battery == null && stress == null
            val stage = when {
                activities.isEmpty() && (now.toLocalTime() < NOON || nothingYet) -> DayStage.MORNING
                now.toLocalTime() < EVENING -> DayStage.DAY
                else -> DayStage.EVENING
            }
            return DayProgress(
                stage = stage,
                verdict = verdict(steps, usualSteps, activities.isNotEmpty(), wholeDay = stage == DayStage.EVENING && fresh),
                steps = steps,
                usualSteps = usualSteps,
                battery = battery,
                batteryPeak = days(MetricType.BODY_BATTERY)[today]?.let { Aggregation.value(MetricType.BODY_BATTERY, it) },
                stress = stress,
                activities = activities,
            )
        }

        private fun verdict(steps: Double?, usual: Double?, trained: Boolean, wholeDay: Boolean): DayVerdict {
            val compared = if (steps == null || usual == null) null else StepsVsUsual.of(steps, usual)
            return when {
                compared == DayVerdict.MORE_STEPS -> compared
                trained -> DayVerdict.TRAINED
                else -> compared?.takeIf { wholeDay } ?: DayVerdict.UNDERWAY
            }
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
