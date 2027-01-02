package app.pulse4.android.brand.polar

import app.pulse4.brand.BrandDay
import app.pulse4.brand.BrandNight
import app.pulse4.brand.BrandSample
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HcSleepStage
import app.pulse4.withings.HcStage
import com.polar.sdk.api.model.PolarSpo2TestData
import com.polar.sdk.api.model.Spo2TestStatus
import com.polar.sdk.api.model.activity.AutomaticSampleTriggerType
import com.polar.sdk.api.model.activity.Polar247HrSamplesData
import com.polar.sdk.api.model.activity.PolarDailySummaryData
import com.polar.sdk.api.model.activity.PolarStepsData
import com.polar.sdk.api.model.sleep.PolarNightlyRechargeData
import com.polar.sdk.api.model.sleep.PolarSleepAnalysisResult
import com.polar.sdk.api.model.sleep.SleepWakeState
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter

/** Denní údaje z knihovny Polaru převedené na společný tvar. */
internal object PolarMapper {
    private const val MINUTE_MS = 60_000L
    private const val MINUTE_S = 60
    private const val SUMMARY_MINUTES = 5
    private val TEST_TIME = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")

    /** Výdej se u Polaru dělí na klidový, z běžného pohybu a z tréninků. Nula kroků znamená i „nepřečteno“. */
    fun days(summaries: List<PolarDailySummaryData>, steps: List<PolarStepsData>): List<BrandDay> {
        val byDate = summaries.mapNotNull { s -> s.date?.let { it to s } }.toMap()
        val stepsByDate = steps.mapNotNull { s -> s.date?.let { it to s.steps } }.toMap()
        return (byDate.keys + stepsByDate.keys).sorted().map { date ->
            val s = byDate[date]
            val active = listOfNotNull(s?.activityCalories, s?.trainingCalories).sum().toDouble()
            val resting = s?.bmrCalories?.takeIf { it > 0 }
            BrandDay(date, maxOf(stepsByDate[date] ?: 0, s?.steps ?: 0).takeIf { it > 0 }, s?.activityDistance?.toDouble(), active.takeIf { it > 0 }, resting?.let { it + active })
        }
    }

    /**
     * Tep po minutách. Při vysoké aktivitě posílají hodinky hodnotu každou sekundu, jinak průměr za pět minut; bez
     * převodu na stejně dlouhé úseky by čtvrthodinový průměr určil sport.
     */
    fun heartRate(day: Polar247HrSamplesData, zone: String): List<BrandSample> = day.samples.flatMap { block ->
        val start = day.date.atTime(block.startTime).atZone(ZoneId.of(zone)).toInstant().toEpochMilli()
        val perSecond = block.triggerType == AutomaticSampleTriggerType.TRIGGER_TYPE_HIGH_ACTIVITY || block.triggerType == AutomaticSampleTriggerType.TRIGGER_TYPE_MANUAL
        val minutes = if (perSecond) block.hrSamples.chunked(MINUTE_S).map { s -> s.filter { it > 0 }.average() }
        else block.hrSamples.flatMap { bpm -> List(SUMMARY_MINUTES) { bpm.toDouble() } }
        minutes.mapIndexedNotNull { i, bpm -> bpm.takeIf { it.isFinite() && it > 0 }?.let { BrandSample(start + i * MINUTE_MS, it) } }
    }

    fun sleep(r: PolarSleepAnalysisResult): HcSleep? {
        val start = r.sleepStartTime ?: return null
        val startMs = start.toInstant().toEpochMilli()
        val endMs = r.sleepEndTime?.toInstant()?.toEpochMilli()?.takeIf { it > startMs } ?: return null
        val phases = r.sleepWakePhases.orEmpty().sortedBy { it.secondsFromSleepStart }
        val stages = phases.mapIndexedNotNull { i, p ->
            val from = (startMs + p.secondsFromSleepStart * 1_000L).coerceIn(startMs, endMs)
            val to = phases.getOrNull(i + 1)?.let { startMs + it.secondsFromSleepStart * 1_000L }?.coerceIn(from, endMs) ?: endMs
            HcSleepStage(stage(p.state), from, to).takeIf { to > from }
        }
        return HcSleep("", startMs, endMs, start.offset.totalSeconds, stages)
    }

    private fun stage(s: SleepWakeState) = when (s) {
        SleepWakeState.WAKE -> HcStage.AWAKE
        SleepWakeState.REM -> HcStage.REM
        SleepWakeState.NONREM12 -> HcStage.LIGHT
        SleepWakeState.NONREM3 -> HcStage.DEEP
        SleepWakeState.UNKNOWN -> HcStage.OTHER
    }

    /** Noční teplota kůže je jediné číslo za celý spánek, zařadí se k jeho konci. */
    fun temperature(r: PolarSleepAnalysisResult): BrandSample? = r.sleepSkinTemperatureResult?.let { t ->
        r.sleepEndTime?.let { BrandSample(it.toInstant().toEpochMilli(), t.sleepSkinTemperatureCelsius.toDouble()) }
    }

    /** Nightly Recharge: průměry z prvních hodin spánku. Tep a dech udává jako délku jednoho tepu a dechu v ms. */
    fun night(r: PolarNightlyRechargeData): BrandNight? = r.sleepResultDate?.let { date ->
        fun perMinute(ms: Int?) = ms?.takeIf { it > 0 }?.let { MINUTE_MS.toDouble() / it }
        BrandNight(date, perMinute(r.meanNightlyRecoveryRRI), r.meanNightlyRecoveryRMSSD?.takeIf { it > 0 }?.toDouble(), perMinute(r.meanNightlyRecoveryRespirationInterval))
    }

    fun spo2(t: PolarSpo2TestData, zone: String): BrandSample? {
        val percent = t.bloodOxygenPercent?.takeIf { t.testStatus == Spo2TestStatus.PASSED } ?: return null
        val local = t.testTime?.let { LocalDateTime.parse(it, TEST_TIME) } ?: return null
        val instant = t.timeZoneOffsetMinutes?.let { local.toInstant(ZoneOffset.ofTotalSeconds(it * MINUTE_S)) } ?: local.atZone(ZoneId.of(zone)).toInstant()
        return BrandSample(instant.toEpochMilli(), percent.toDouble())
    }
}
