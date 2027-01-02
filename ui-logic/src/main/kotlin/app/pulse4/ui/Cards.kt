package app.pulse4.ui

import app.pulse4.analytics.Baseline
import app.pulse4.domain.DailySources
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.MorningHrvDay
import app.pulse4.domain.Reading
import app.pulse4.domain.SleepWindows
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.tr
import app.pulse4.provider.SyncArea
import java.time.LocalDate

/**
 * Jak se z více vzorků dne udělá jedna hodnota. Kroky a spánek se sčítají; průměr by byl chyba. Body Battery je denní
 * maximum (obvykle ranní nabití po spánku): poslední vzorek by závisel na hodině synchronizace.
 */
enum class Agg { SUM, LAST, AVG, MAX }

object Aggregation {
    fun of(t: MetricType): Agg = when (t) {
        MetricType.STEPS, MetricType.SLEEP_DURATION -> Agg.SUM
        MetricType.BODY_BATTERY, in WatchWindows.RUNNING_TOTALS -> Agg.MAX
        MetricType.RESTING_HEART_RATE,
        MetricType.WEIGHT,
        MetricType.BODY_FAT,
        MetricType.FAT_FREE_MASS,
        MetricType.MUSCLE_MASS,
        MetricType.BONE_MASS,
        MetricType.BODY_WATER,
        MetricType.VISCERAL_FAT,
        MetricType.VASCULAR_AGE,
        MetricType.PULSE_WAVE_VELOCITY,
        MetricType.BMR,
        MetricType.METABOLIC_AGE,
        MetricType.SLEEP_SCORE,
        MetricType.SLEEP_DEEP,
        MetricType.SLEEP_LIGHT,
        MetricType.SLEEP_REM,
        MetricType.SLEEP_AWAKE,
        MetricType.SLEEP_AWAKE_COUNT,
        MetricType.SLEEP_NAP,
        MetricType.ECG_AFIB,
        MetricType.HRV_MORNING,
        MetricType.HR_RECOVERY,
        MetricType.BREATHING_HRV,
        MetricType.ECG -> Agg.LAST
        else -> Agg.AVG
    }

    /** Pořadí zdrojů a denní souhrny sdílí vlastníkův souhrn se sdíleným dnem ([DailySources], E-V03). */
    private val dailySummaryTypes = DailySources.SUMMARY_TYPES

    /** Vzorky jediného zdroje podle [DailySources.PROVIDER_ORDER]; při jednom zdroji beze změny. */
    private fun ofPreferredProvider(sorted: List<MetricObservation>): List<MetricObservation> = DailySources.ofPreferredProvider(sorted)

    fun value(t: MetricType, samples: List<MetricObservation>): Double? {
        val s = samples.filter { it.type == t && !it.deleted && it.value.isFinite() }.sortedBy { it.startUtcMs }
        if (s.isEmpty()) return null
        return when (of(t)) {
            Agg.SUM -> {
                val deduped = ofPreferredProvider(s)
                // Spánek: překrývající se okna téhož zdroje jsou tatáž noc uložená dvakrát, nesmí se sečíst.
                (if (t == MetricType.SLEEP_DURATION) SleepWindows.distinctNights(deduped) else deduped).sumOf { it.value }
            }
            Agg.LAST -> when (t) {
                MetricType.HRV_MORNING -> MorningHrvDay.of(s)?.value
                in dailySummaryTypes -> ofPreferredProvider(s).last().value
                else -> s.last().value
            }
            Agg.AVG -> DailySources.withoutRepeatedWatch(s).map { it.value }.average()
            Agg.MAX -> if (WatchWindows.coverDayPeak(s)) s.maxOf { it.value } else null
        }
    }
}

/** [measuredLabel] říká, k jakému času nebo dni hodnota patří ([MeasuredAt]); bez hodnoty je `null`. */
data class Card(val key: String, val title: String, val reading: Reading<String>, val measuredLabel: String? = null)

/** Karty obrazovky „Dnes“. „Není sdíleno“, „zařízení neměří“, „zatím nesynchronizováno“ a skutečná nula jsou různé stavy. */
object TodayCards {
    private class Spec(val key: String, val title: String, val type: MetricType, val area: SyncArea, val fmt: (Fmt, Double) -> String)

    private val specs get() = listOf(
        Spec("sleep", tr("Spánek", "Sleep"), MetricType.SLEEP_DURATION, SyncArea.SLEEP) { f, v -> f.sleep(v) },
        Spec("bb", "Body Battery", MetricType.BODY_BATTERY, SyncArea.BODY_BATTERY) { f, v -> f.number(v) },
        Spec("rhr", tr("Klidový tep", "Resting heart rate"), MetricType.RESTING_HEART_RATE, SyncArea.HEART_RATE) { f, v -> f.number(v) + " bpm" },
        Spec("hrv", "HRV", MetricType.HRV, SyncArea.HRV) { f, v -> f.number(v) + " ms" },
        Spec("stress", tr("Stres", "Stress"), MetricType.STRESS, SyncArea.STEPS_STRESS) { f, v -> f.number(v) },
        Spec("steps", tr("Kroky", "Steps"), MetricType.STEPS, SyncArea.STEPS_STRESS) { f, v -> f.number(v) },
    )

    fun build(day: List<MetricObservation>, lastSuccessMs: Map<SyncArea, Long?>, fmt: Fmt = Fmt.default): List<Card> =
        specs.map { sp ->
            val samples = day.filter { it.type == sp.type && !it.deleted }
            val dayValue = Aggregation.value(sp.type, samples)
            // Body Battery přímo z hodinek: stav teď (jako v hodinkách a v Garmin Connect), denní maximum v popisku.
            val current = samples.takeIf { sp.type == MetricType.BODY_BATTERY }?.filter(WatchWindows::isWindow)
                ?.map(WatchWindows::lastSample)?.maxByOrNull { it.startUtcMs }
            val value = current?.value ?: dayValue
            val fetched = lastSuccessMs[sp.area]
            val reading: Reading<String> = when {
                value == null && fetched == null -> Reading.NotSyncedYet
                value == null -> Reading.DeviceDoesNotMeasure // synchronizováno, ale pro dnešek žádné měření
                else -> Reading.Value(sp.fmt(fmt, value), current?.startUtcMs ?: samples.maxOf { it.endUtcMs ?: it.startUtcMs }, fetched ?: 0)
            }
            val label = when {
                current == null -> MeasuredAt.dayLabel(sp.type, samples, fmt)
                dayValue == null -> MeasuredAt.label(current, fmt)
                else -> tr(
                    "${MeasuredAt.label(current, fmt)} · nejvíc dnes ${sp.fmt(fmt, dayValue)}",
                    "${MeasuredAt.label(current, fmt)} · highest today ${sp.fmt(fmt, dayValue)}",
                )
            }
            Card(sp.key, sp.title, reading, label)
        }
}

class MetricSeries(val dates: List<LocalDate>, val values: List<Double?>, val usual: Baseline.UsualRange?) {
    val hasData get() = values.any { it != null }

    companion object {
        /** Denní hodnoty za posledních [days] dní; den bez měření je `null` (mezera v čáře), nikdy nula. */
        fun build(type: MetricType, rows: List<MetricObservation>, today: LocalDate, days: Int = 30): MetricSeries {
            val byDate = rows.filter { it.type == type && !it.deleted }.groupBy { it.localDate }
            val dates = (0 until days).map { today.minusDays((days - 1 - it).toLong()) }
            val values = dates.map { Aggregation.value(type, byDate[it.toString()].orEmpty()) }
            return MetricSeries(dates, values, Baseline.usualRange(values.filterNotNull()))
        }
    }
}
