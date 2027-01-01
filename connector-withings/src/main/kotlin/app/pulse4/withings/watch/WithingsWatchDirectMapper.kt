package app.pulse4.withings.watch

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.TimeRules
import app.pulse4.domain.WatchWindows
import app.pulse4.withings.HcHeartWindows
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import app.pulse4.withings.HealthConnectDaily
import java.time.LocalDate
import java.time.ZoneId

/**
 * Převod záznamů z hodinek Withings na řádky aplikace ([Provider.WITHINGS_DIRECT]). Noci a čtvrthodinová okna skládá
 * stejně jako Health Connect ([HealthConnectDaily]).
 */
object WithingsWatchDirectMapper {
    /** První den, jehož záznamy jsou v [samples] celé. */
    fun firstDay(samples: WithingsWatchSamples, zone: String): LocalDate =
        TimeRules.localDate(ms(samples.fromSec + WithingsWatchSamples.LEAD_S + HOUR_S), zone)

    /** Odkud číst, aby byl [day] celý, i s nocí, která začala den předtím. */
    fun startFor(day: LocalDate, zone: String): Long = day.atStartOfDay(ZoneId.of(zone)).toEpochSecond() - WithingsWatchSamples.LEAD_S

    fun map(samples: WithingsWatchSamples, accountId: String, zone: String, watchName: String, nowMs: Long): List<MetricObservation> {
        val nights = HealthConnectDaily.sleep(nights(samples.of(WatchSeries.MOTION), nowMs), zone)
        val rows = totals(samples.of(WatchSeries.MOTION), zone) + nights +
            nights.filter { it.type == MetricType.SLEEP_DURATION }.flatMap { overNight(samples, it, zone) } +
            windows(samples, WatchSeries.HEART_RATE, HcHeartWindows(), zone) +
            windows(samples, WatchSeries.SPO2, HcHeartWindows(MetricType.SPO2, "spo2", SPO2), zone) +
            windows(samples, WatchSeries.TEMPERATURE, HcHeartWindows(MetricType.TEMPERATURE, "temperature", TEMPERATURE), zone)
        val first = firstDay(samples, zone).toString()
        return rows.filter { it.localDate!! >= first }.map { it.ofWatch(accountId, watchName) }
    }

    private fun MetricObservation.ofWatch(account: String, name: String): MetricObservation {
        val external = "${type.name}:${externalId.orEmpty().removeSuffix(":$WATCH")}"
        return copy(
            id = ImportKey.of(Provider.WITHINGS_DIRECT, account, external, emptyList()), provider = Provider.WITHINGS_DIRECT, accountId = account,
            externalId = external, origin = WatchWindows.source(name) + origin.orEmpty().removePrefix(WATCH),
        )
    }

    private fun totals(motion: List<WatchSample>, zone: String): List<MetricObservation> =
        motion.groupBy { TimeRules.localDate(ms(it.atSec), zone) }.flatMap { (day, all) ->
            val start = day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()
            listOf(MetricType.STEPS to all.sumOf { it.value ?: 0.0 }, MetricType.DISTANCE to all.sumOf { it.distanceM ?: 0.0 })
                .filter { it.second > 0 }.map { (type, sum) -> HealthConnectDaily.row(WATCH, "$day", type, sum, start, start, day, zone) }
        }

    /** Úseky spánku bez bdění na krajích. Spánek, který ještě trvá, počká: jinak by se půlka noci ukázala jako zdřímnutí. */
    private fun nights(motion: List<WatchSample>, nowMs: Long): List<HcSleep> {
        val runs = ArrayList<MutableList<WatchSample>>()
        for (r in motion.filter { it.sleep != null }) {
            val last = runs.lastOrNull()?.last()
            if (last != null && r.atSec - last.endSec <= RUN_GAP_S) runs.last() += r else runs += mutableListOf(r)
        }
        return runs.mapNotNull { run ->
            val night = run.dropWhile { it.sleep == AWAKE }.dropLastWhile { it.sleep == AWAKE }
            val asleep = night.filter { it.sleep != AWAKE }.sumOf { it.seconds }
            if (asleep < MIN_SLEEP_S || nowMs - ms(night.last().endSec) < STILL_ASLEEP_MS) null
            else HcSleep(WATCH, ms(night.first().atSec), ms(night.last().endSec), null, stages(night))
        }
    }

    /** Hodinky zapisují fázi po minutách; sousední stejné jsou jedna (jinak by každá minuta bdění byla probuzení). */
    private fun stages(night: List<WatchSample>): List<HcSleepStage> {
        val out = ArrayList<HcSleepStage>()
        for (r in night) {
            val stage = STAGES.getOrElse(r.sleep ?: AWAKE) { HcStage.ASLEEP }
            val last = out.lastOrNull()
            val start = last?.let { maxOf(it.endMs, ms(r.atSec)) } ?: ms(r.atSec)
            val end = maxOf(start, ms(r.endSec))
            if (last?.stage == stage && start - last.endMs <= STAGE_GAP_MS) out[out.lastIndex] = last.copy(endMs = end) else out += HcSleepStage(stage, start, end)
        }
        return out
    }

    /** Hodnoty, které se udávají za noc: klidový tep jako nejnižší tep spánku (stejně ho počítá účet Withings), HRV a dech průměrem. */
    private fun overNight(samples: WithingsWatchSamples, night: MetricObservation, zone: String): List<MetricObservation> {
        fun during(s: WatchSeries, valid: ClosedFloatingPointRange<Double>) =
            samples.of(s).filter { ms(it.atSec) in night.startUtcMs..night.endUtcMs!! }.mapNotNull { it.value }.filter { it in valid }
        return listOf(
            MetricType.RESTING_HEART_RATE to during(WatchSeries.HEART_RATE, RESTING).minOrNull(),
            MetricType.HRV to during(WatchSeries.HRV, HRV).takeIf { it.isNotEmpty() }?.average(),
            MetricType.RESPIRATION to during(WatchSeries.RESPIRATION, BREATHS).takeIf { it.isNotEmpty() }?.average(),
        ).mapNotNull { (type, value) ->
            value?.let { HealthConnectDaily.row(WATCH, night.localDate!!, type, it, night.startUtcMs, night.endUtcMs!!, LocalDate.parse(night.localDate), zone) }
        }
    }

    private fun windows(samples: WithingsWatchSamples, s: WatchSeries, into: HcHeartWindows, zone: String): List<MetricObservation> {
        samples.of(s).forEach { r -> r.value?.let { into.add(WATCH, ms(r.atSec), it) } }
        return HealthConnectDaily.heartRate(into, zone)
    }

    private fun ms(sec: Long) = java.util.concurrent.TimeUnit.SECONDS.toMillis(sec)
    private val WatchSample.endSec get() = atSec + seconds

    /** Zástupný původ při skládání; do řádku se zapíše jméno hodinek. */
    private const val WATCH = "watch"
    private const val HOUR_S = 3600L
    private const val AWAKE = 0
    private val STAGES = listOf(HcStage.AWAKE, HcStage.LIGHT, HcStage.DEEP, HcStage.REM)
    private const val RUN_GAP_S = 3600L
    private const val MIN_SLEEP_S = 1800
    private const val STAGE_GAP_MS = 60_000L
    private const val STILL_ASLEEP_MS = 20 * 60_000L
    private val SPO2 = 50.0..100.0
    private val TEMPERATURE = 30.0..45.0
    private val RESTING = 30.0..140.0
    private val HRV = 1.0..300.0
    private val BREATHS = 5.0..60.0
}
