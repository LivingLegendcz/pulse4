@file:Suppress("MagicNumber") // fyziologické meze a čísla polí FIT profilu

package app.pulse4.fit

import com.garmin.fit.ActivityType
import com.garmin.fit.Decode
import com.garmin.fit.FileIdMesg
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.HrvStatusSummaryMesg
import com.garmin.fit.HrvValueMesg
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.MesgNum
import com.garmin.fit.MonitoringHrDataMesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.RespirationRateMesg
import com.garmin.fit.SleepAssessmentMesg
import com.garmin.fit.SleepLevel
import com.garmin.fit.SleepLevelMesg
import com.garmin.fit.Spo2DataMesg
import com.garmin.fit.StressLevelMesg
import java.io.ByteArrayInputStream

/** Druh FIT souboru podle `file_id.type` (veřejný FIT profil); výrobcem specifické typy zůstanou jako číslo. */
data class FitFileInfo(val type: Int?, val manufacturer: Int?, val product: Int?, val serialNumber: Long?, val timeCreatedMs: Long?) {
    val isActivity: Boolean get() = type == com.garmin.fit.File.ACTIVITY.value.toInt()
}

enum class SleepStage { AWAKE, LIGHT, DEEP, REM, UNMEASURABLE }

/** Úsek spánku ve stejné fázi. */
data class SleepSegment(val startMs: Long, val endMs: Long, val stage: SleepStage) {
    val durationS: Long get() = (endMs - startMs) / 1000
}

/** Hodnocení spánku z hodinek (`sleep_assessment`). Skóre 0–100, `null` = hodinky nehodnotily. */
data class SleepAssessment(val overallScore: Int?, val awakeningsCount: Int?, val avgStressDuringSleep: Double?)

data class HrvStatusSummary(val timestampMs: Long, val lastNightAvgMs: Double?, val weeklyAvgMs: Double?, val status: String?)

data class TimedValue(val tMs: Long, val value: Double)

/**
 * Zdravotní data z FIT souborů hodinek: monitoring (tep, kroky), spánek, HRV, stres, dech, SpO2.
 * Parser rozpoznává obsah podle zpráv, ne podle typu souboru (čísla podtypů v hodinkách nejsou veřejně popsaná).
 */
data class FitHealth(
    val info: FitFileInfo?,
    val heartRate: List<TimedValue> = emptyList(),
    /** Kumulativní kroky podle (UTC čas vzorku, typ aktivity). Denní součet počítá mapper v pásmu uživatele. */
    val stepSamples: List<StepSample> = emptyList(),
    val restingHeartRate: List<TimedValue> = emptyList(),
    val stress: List<TimedValue> = emptyList(),
    /** Body Battery (0–100) z nezdokumentovaných polí Garminu (stress_level pole 3, record pole 143). */
    val bodyBattery: List<TimedValue> = emptyList(),
    val respiration: List<TimedValue> = emptyList(),
    val spo2: List<TimedValue> = emptyList(),
    val sleep: List<SleepSegment> = emptyList(),
    val sleepAssessment: SleepAssessment? = null,
    /** HRV (rMSSD) v pětiminutových oknech během noci. */
    val hrvSamples: List<TimedValue> = emptyList(),
    val hrvSummary: HrvStatusSummary? = null,
) {
    val isEmpty: Boolean
        get() = heartRate.isEmpty() && stepSamples.isEmpty() && restingHeartRate.isEmpty() && stress.isEmpty() &&
            bodyBattery.isEmpty() && respiration.isEmpty() && spo2.isEmpty() && sleep.isEmpty() &&
            sleepAssessment == null && hrvSamples.isEmpty() && hrvSummary == null
}

data class StepSample(val tMs: Long, val activityType: Int, val cumulativeSteps: Long)

sealed interface FitHealthResult {
    data class Ok(val health: FitHealth) : FitHealthResult
    data class Invalid(val reason: String) : FitHealthResult
}

object FitHealthImporter {
    // Audit 2026-12 (8): sized to real files (a day of 1 Hz data is ~86k samples per type), not to the heap limit.
    private const val MAX_SAMPLES = 400_000
    private const val SLEEP_TAIL_MS = 60_000L
    private const val MAX_SLEEP_GAP_MS = 30 * 60_000L
    private const val TS16_MASK = 0xFFFF
    private const val VALID_STRESS_MAX = 100
    private const val BODY_BATTERY_MAX = 100.0
    /** Nezdokumentované pole Body Battery v Garmin `stress_level` (mesg 227, pole 3) a `record` (mesg 20, pole 143). */
    private const val BODY_BATTERY_STRESS_FIELD = 3
    private const val BODY_BATTERY_RECORD_FIELD = 143

    private class LimitExceeded : RuntimeException()

    // Nedůvěryhodný vstup z hodinek: jakákoli chyba dekodéru končí jako Invalid, nikdy pádem (stejně jako FitImporter).
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun parse(bytes: ByteArray): FitHealthResult {
        if (bytes.isEmpty() || bytes.size > FitImporter.MAX_BYTES) return FitHealthResult.Invalid("Velikost souboru mimo limit")
        return try {
            if (!Decode().isFileFit(ByteArrayInputStream(bytes))) return FitHealthResult.Invalid("Není to FIT soubor")
            if (!Decode().checkFileIntegrity(ByteArrayInputStream(bytes))) return FitHealthResult.Invalid("Selhala kontrola integrity (CRC)")
            val c = Collector()
            Decode().read(ByteArrayInputStream(bytes), c)
            FitHealthResult.Ok(c.result())
        } catch (_: OutOfMemoryError) {
            FitHealthResult.Invalid("Soubor je příliš velký")
        } catch (_: LimitExceeded) {
            FitHealthResult.Invalid("Příliš mnoho záznamů")
        } catch (e: FitRuntimeException) {
            FitHealthResult.Invalid("Chyba dekódování FIT: ${e.message}")
        } catch (e: RuntimeException) {
            FitHealthResult.Invalid("Neočekávaná chyba parseru: ${e.javaClass.simpleName}")
        }
    }

    /** Zprávy se zpracují v pořadí souboru: zkrácené časy (`timestamp_16`) se dopočítávají z poslední plné značky. */
    @Suppress("TooManyFunctions") // jeden malý obslužný kód na druh FIT zprávy
    private class Collector : MesgListener {
        var info: FitFileInfo? = null
        var lastFullTs: Long? = null // FIT sekundy
        val hr = ArrayList<TimedValue>()
        val steps = ArrayList<StepSample>()
        val rhr = ArrayList<TimedValue>()
        val stress = ArrayList<TimedValue>()
        val bodyBattery = ArrayList<TimedValue>()
        val resp = ArrayList<TimedValue>()
        val spo2 = ArrayList<TimedValue>()
        val sleepLevels = ArrayList<Pair<Long, SleepStage>>()
        var assessment: SleepAssessment? = null
        val hrv = ArrayList<TimedValue>()
        var hrvSummary: HrvStatusSummary? = null
        var count = 0

        private fun fitToMs(fitSeconds: Long): Long = (fitSeconds + com.garmin.fit.DateTime.OFFSET / 1000L) * 1000L

        private fun guard() {
            if (++count > MAX_SAMPLES) throw LimitExceeded()
        }

        @Suppress("CyclomaticComplexMethod") // plochý rozcestník podle čísla zprávy, logika je v obslužných funkcích
        override fun onMesg(m: Mesg) {
            // Plná časová značka (pole 253) u jakékoli zprávy aktualizuje základ pro timestamp_16.
            m.getFieldLongValue(253)?.let { if (it in 1..0xFFFF_FFFEL) lastFullTs = it }
            when (m.num) {
                MesgNum.FILE_ID -> onFileId(FileIdMesg(m))
                MesgNum.MONITORING -> onMonitoring(MonitoringMesg(m))
                MesgNum.MONITORING_HR_DATA -> onRestingHr(MonitoringHrDataMesg(m))
                MesgNum.STRESS_LEVEL -> StressLevelMesg(m).let { s ->
                    val tsMs = s.stressLevelTime?.date?.time
                    // Záporné hodnoty a hodnoty nad 100 jsou v hodinkách značky „neměřeno / pohyb“.
                    add(stress, tsMs, s.stressLevelValue?.toDouble()) { it in 0.0..VALID_STRESS_MAX.toDouble() }
                    add(bodyBattery, tsMs, m.getFieldLongValue(BODY_BATTERY_STRESS_FIELD)?.toDouble()) { it in 0.0..BODY_BATTERY_MAX }
                }
                MesgNum.RECORD -> {
                    val ts = m.getFieldLongValue(253)?.takeIf { it in 1..0xFFFF_FFFEL }?.let(::fitToMs)
                    add(bodyBattery, ts, m.getFieldLongValue(BODY_BATTERY_RECORD_FIELD)?.toDouble()) { it in 0.0..BODY_BATTERY_MAX }
                }
                MesgNum.RESPIRATION_RATE -> RespirationRateMesg(m).let { r ->
                    add(resp, r.timestamp?.date?.time, r.respirationRate?.toDouble()) { it.isFinite() && it > 0 }
                }
                MesgNum.SPO2_DATA -> Spo2DataMesg(m).let { r ->
                    add(spo2, r.timestamp?.date?.time, r.readingSpo2?.toDouble()) { it in 50.0..100.0 }
                }
                MesgNum.SLEEP_LEVEL -> onSleepLevel(SleepLevelMesg(m))
                MesgNum.SLEEP_ASSESSMENT -> onSleepAssessment(SleepAssessmentMesg(m))
                MesgNum.HRV_VALUE -> HrvValueMesg(m).let { h ->
                    add(hrv, h.timestamp?.date?.time, h.value?.toDouble()) { it.isFinite() && it > 0 && it < 1000 }
                }
                MesgNum.HRV_STATUS_SUMMARY -> onHrvSummary(HrvStatusSummaryMesg(m))
                else -> Unit
            }
        }

        private inline fun add(into: MutableList<TimedValue>, tMs: Long?, value: Double?, valid: (Double) -> Boolean) {
            if (tMs == null || value == null || !valid(value)) return
            guard()
            into += TimedValue(tMs, value)
        }

        private fun onFileId(it: FileIdMesg) {
            info = FitFileInfo(it.type?.value?.toInt(), it.manufacturer, it.product, it.serialNumber, it.timeCreated?.date?.time)
        }

        private fun onRestingHr(r: MonitoringHrDataMesg) {
            add(rhr, r.timestamp?.date?.time, (r.restingHeartRate ?: r.currentDayRestingHeartRate)?.toDouble()) { it in 20.0..250.0 }
        }

        private fun onSleepLevel(r: SleepLevelMesg) {
            val ts = r.timestamp?.date?.time ?: return
            val stage = when (r.sleepLevel) {
                SleepLevel.AWAKE -> SleepStage.AWAKE
                SleepLevel.LIGHT -> SleepStage.LIGHT
                SleepLevel.DEEP -> SleepStage.DEEP
                SleepLevel.REM -> SleepStage.REM
                else -> SleepStage.UNMEASURABLE
            }
            guard()
            sleepLevels += ts to stage
        }

        private fun onSleepAssessment(a: SleepAssessmentMesg) {
            assessment = SleepAssessment(
                overallScore = a.overallSleepScore?.toInt()?.takeIf { it in 0..100 },
                awakeningsCount = a.awakeningsCount?.toInt()?.takeIf { it in 0..254 },
                avgStressDuringSleep = a.averageStressDuringSleep?.toDouble()?.takeIf { it.isFinite() && it >= 0 },
            )
        }

        private fun onHrvSummary(h: HrvStatusSummaryMesg) {
            val ts = h.timestamp?.date?.time ?: return
            hrvSummary = HrvStatusSummary(
                timestampMs = ts,
                lastNightAvgMs = h.lastNightAverage?.toDouble()?.takeIf { it.isFinite() && it > 0 },
                weeklyAvgMs = h.weeklyAverage?.toDouble()?.takeIf { it.isFinite() && it > 0 },
                status = h.status?.name,
            )
        }

        private fun onMonitoring(r: MonitoringMesg) {
            val full = r.timestamp?.date?.time
            val tsMs = full ?: run {
                val ts16 = r.timestamp16 ?: return@run null
                val base = lastFullTs ?: return@run null
                val fit = base + ((ts16 - base.toInt()) and TS16_MASK)
                // Posunout základ, aby opakované přetečení 16bitové značky (>18,2 h) zůstalo monotónní.
                lastFullTs = fit
                fitToMs(fit)
            } ?: return
            r.heartRate?.toInt()?.takeIf { it in 20..250 }?.let { guard(); hr += TimedValue(tsMs, it.toDouble()) }
            val type = r.activityType
            // V FIT profilu je `cycles` v dvojkrocích (scale 2.0), podpole `steps` má scale 1.0 → 1 cycle = 2 kroky.
            val stepCount = r.steps ?: if (type == ActivityType.WALKING || type == ActivityType.RUNNING) {
                r.cycles?.let { kotlin.math.round(it * 2.0).toLong() }
            } else {
                null
            }
            if (stepCount != null && stepCount >= 0 && type != null) {
                guard()
                steps += StepSample(tsMs, type.value.toInt(), stepCount)
            }
        }

        fun result(): FitHealth = FitHealth(
            info = info,
            heartRate = hr.sortedBy { it.tMs },
            stepSamples = steps.sortedBy { it.tMs },
            restingHeartRate = rhr.sortedBy { it.tMs },
            stress = stress.sortedBy { it.tMs },
            bodyBattery = bodyBattery.sortedBy { it.tMs },
            respiration = resp.sortedBy { it.tMs },
            spo2 = spo2.sortedBy { it.tMs },
            sleep = segments(),
            sleepAssessment = assessment,
            hrvSamples = hrv.sortedBy { it.tMs },
            hrvSummary = hrvSummary,
        )

        /** Fáze platí od své značky do další; mezera delší než 30 min se nepočítá jako spánek. */
        private fun segments(): List<SleepSegment> {
            val levels = sleepLevels.sortedBy { it.first }
            if (levels.isEmpty()) return emptyList()
            val out = ArrayList<SleepSegment>()
            for (i in levels.indices) {
                val (t, stage) = levels[i]
                val next = levels.getOrNull(i + 1)?.first
                val end = if (next == null || next - t > MAX_SLEEP_GAP_MS) t + SLEEP_TAIL_MS else next
                val last = out.lastOrNull()
                if (last != null && last.stage == stage && last.endMs == t) {
                    out[out.size - 1] = last.copy(endMs = end)
                } else {
                    out += SleepSegment(t, end, stage)
                }
            }
            return out
        }
    }
}
