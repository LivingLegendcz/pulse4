@file:Suppress("MagicNumber") // fyziologické meze a čísla polí FIT profilu

package app.pulse4.fit

import app.pulse4.domain.HealthSnapshot
import app.pulse4.domain.MetricType
import app.pulse4.domain.tr
import com.garmin.fit.ActivityType
import com.garmin.fit.Bool
import com.garmin.fit.Decode
import com.garmin.fit.FileIdMesg
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.HrvStatusSummaryMesg
import com.garmin.fit.HrvValueMesg
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.MesgNum
import com.garmin.fit.MonitoringHrDataMesg
import com.garmin.fit.MonitoringInfoMesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.NapEventMesg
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

enum class SleepStage {
    AWAKE, LIGHT, DEEP, REM, UNMEASURABLE;

    /** Fáze, která se počítá do spánku („bdění“ a „neměřitelné“ ne). */
    val asleep: Boolean get() = this == LIGHT || this == DEEP || this == REM
}

/** Úsek spánku ve stejné fázi. */
data class SleepSegment(val startMs: Long, val endMs: Long, val stage: SleepStage) {
    val durationS: Long get() = (endMs - startMs) / 1000
}

/** Hodnocení spánku z hodinek (`sleep_assessment`). Skóre 0–100, `null` = hodinky nehodnotily. */
data class SleepAssessment(val overallScore: Int?, val awakeningsCount: Int?, val avgStressDuringSleep: Double?)

/**
 * Spánek z hodinek, které fáze samy nepočítají: soubor nese jen surové vzorky (zpráva 274, mimo veřejný profil)
 * a úrovně „bdění“ nebo „neměřitelné“. Okno je odhad po vzoru Gadgetbridge (`FitImporter.processRawSleepSamples`):
 * od času vytvoření souboru, jedna minuta na surový vzorek.
 */
data class UnstagedSleep(val startMs: Long, val endMs: Long) {
    val durationS: Long get() = (endMs - startMs) / 1000
}

/** Zdřímnutí zapsané hodinkami (`nap_event`, veřejný FIT profil); smazané zdřímnutí hodinky pošlou s příznakem. */
data class NapEvent(val startMs: Long, val endMs: Long, val deleted: Boolean = false) {
    val durationS: Long get() = (endMs - startMs) / 1000
}

/** Co soubor říká o spánku. */
enum class SleepContent {
    /** Soubor o spánku nic nenese. */
    NONE,

    /** Hodinky spočítaly fáze spánku. */
    STAGED,

    /** Fáze chybí, okno spánku je odhad ze surových vzorků ([UnstagedSleep]). */
    UNSTAGED,

    /** Soubor nese úrovně, ale žádnou fázi spánku ani surové vzorky: spánek z něj určit nejde. */
    NO_SLEEP_STAGES,
}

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
    /** Klidový tep dne (`monitoring_hr_data` pole 1, „RHR for today only“). */
    val restingHeartRate: List<TimedValue> = emptyList(),
    val stress: List<TimedValue> = emptyList(),
    /** Body Battery (0–100) z nezdokumentovaných polí Garminu (stress_level pole 3, record pole 143). */
    val bodyBattery: List<TimedValue> = emptyList(),
    val respiration: List<TimedValue> = emptyList(),
    val spo2: List<TimedValue> = emptyList(),
    /** Nadmořská výška v metrech ze zprávy 279, kterou veřejný profil FIT nepopisuje (viz docs/garmin-ble-provenance.md). */
    val altitude: List<TimedValue> = emptyList(),
    val sleep: List<SleepSegment> = emptyList(),
    val sleepAssessment: SleepAssessment? = null,
    /** HRV (rMSSD) v pětiminutových oknech během noci. */
    val hrvSamples: List<TimedValue> = emptyList(),
    val hrvSummary: HrvStatusSummary? = null,
    /**
     * Sedmidenní klouzavý průměr klidového tepu (`monitoring_hr_data` pole 0) ze záznamů, které hodnotu dne nenesou.
     * Není to hodnota dne: použije se jen jako odhad, když hodinky denní hodnotu neposílají.
     */
    val restingHeartRateWeekAverage: List<TimedValue> = emptyList(),
    /** Odhad okna spánku bez fází; vyplněný jen když soubor žádnou fázi spánku nenese (viz [UnstagedSleep]). */
    val unstagedSleep: UnstagedSleep? = null,
    /**
     * Posun místního času hodinek proti UTC v sekundách na začátku souboru (`monitoring_info`: `local_timestamp` −
     * `timestamp`). Podle něj se pozná den hodinek, ve kterém se nulují čítače kroků.
     */
    val localTimeOffsetS: Int? = null,
    val naps: List<NapEvent> = emptyList(),
    /** Průběžné součty, které hodinky samy ukazují (kalorie, patra, minuty intenzity). */
    val dayTotals: List<DayTotal> = emptyList(),
    /** Zdravotní snímky; soubor, který je nese, je sice typu aktivita, ale trénink to není. */
    val snapshots: List<HealthSnapshot> = emptyList(),
) {
    /** Soubor s tréninkem, který patří mezi aktivity. */
    val isWorkout: Boolean get() = info?.isActivity == true && snapshots.isEmpty()

    val isEmpty: Boolean
        get() = heartRate.isEmpty() && stepSamples.isEmpty() && restingHeartRate.isEmpty() && stress.isEmpty() &&
            bodyBattery.isEmpty() && respiration.isEmpty() && spo2.isEmpty() && sleep.isEmpty() &&
            sleepAssessment == null && hrvSamples.isEmpty() && hrvSummary == null && restingHeartRateWeekAverage.isEmpty() &&
            unstagedSleep == null && naps.isEmpty() && dayTotals.isEmpty() && altitude.isEmpty() && snapshots.isEmpty()

    val sleepContent: SleepContent
        get() = when {
            sleep.any { it.stage.asleep } -> SleepContent.STAGED
            unstagedSleep != null -> SleepContent.UNSTAGED
            sleep.isNotEmpty() -> SleepContent.NO_SLEEP_STAGES
            else -> SleepContent.NONE
        }
}

/** Stav součtu [type] v čase [tMs]. */
data class DayTotal(val type: MetricType, val tMs: Long, val value: Double)

data class StepSample(val tMs: Long, val activityType: Int, val cumulativeSteps: Long)

sealed interface FitHealthResult {
    data class Ok(val health: FitHealth) : FitHealthResult
    data class Invalid(val reason: String) : FitHealthResult
}

object FitHealthImporter {
    // Audit 2026-12 (8): sized to real files (a day of 1 Hz data is ~86k samples per type), not to the heap limit.
    private const val MAX_SAMPLES = 400_000
    /** Všechny zprávy souboru včetně těch, které se nečtou; mnohadenní záznam po vteřině se vejde. */
    private const val MAX_MESSAGES = 2_000_000
    /** Délka fáze, jejíž začátek není znám (první značka, značka po výpadku). */
    private const val SLEEP_NOMINAL_MS = 60_000L
    /** Značky nejvýš takhle daleko od sebe znamenají pravidelný záznam (po minutě). */
    private const val REGULAR_SLEEP_CADENCE_MS = 90_000L
    /** U pravidelného záznamu je delší mezera výpadek dat, ne trvání fáze. */
    private const val MAX_SLEEP_GAP_MS = 30 * 60_000L
    /** Pojistka u záznamu jen při změně fáze: jedna nepřerušená fáze delší než 4 h není věrohodná. */
    private const val MAX_SLEEP_STAGE_MS = 4 * 3_600_000L
    /** Surový vzorek spánku (zpráva 274) = jedna minuta; stejný předpoklad jako Gadgetbridge. */
    private const val RAW_SLEEP_SAMPLE_MS = 60_000L
    private const val SLEEP_DATA_RAW_MESG = 274
    /** Událost „spánek“ ve zprávě `event` (není ve veřejném profilu); typ 0 = začátek, 1 = konec. */
    private const val SLEEP_EVENT = 74L
    private const val EVENT_FIELD = 0
    private const val EVENT_TYPE_FIELD = 1
    private const val EVENT_TYPE_START = 0L
    private const val LOCAL_TIMESTAMP_FIELD = 0
    private const val MAX_UTC_OFFSET_S = 14 * 3600L
    private const val MAX_NAP_MS = 12 * 3_600_000L
    private const val UTC_OFFSET_STEP_S = 900L
    private const val TS16_MASK = 0xFFFF
    private const val VALID_STRESS_MAX = 100
    private const val BODY_BATTERY_MAX = 100.0
    /** Nezdokumentované pole Body Battery v Garmin `stress_level` (mesg 227, pole 3) a `record` (mesg 20, pole 143). */
    private const val BODY_BATTERY_STRESS_FIELD = 3
    private const val BODY_BATTERY_RECORD_FIELD = 143
    private const val ALTITUDE_MESG = 279
    private const val ALTITUDE_SCALE = 5.0
    private const val ALTITUDE_OFFSET = 500.0
    private val ALTITUDE_RANGE = -450.0..9_000.0
    private const val TIMESTAMP_FIELD = 253
    private val RESTING_HR_RANGE = 20.0..250.0

    private class LimitExceeded : RuntimeException()

    // Nedůvěryhodný vstup z hodinek: jakákoli chyba dekodéru končí jako Invalid, nikdy pádem (stejně jako FitImporter).
    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun parse(bytes: ByteArray): FitHealthResult {
        if (bytes.isEmpty() || bytes.size > FitImporter.MAX_BYTES) return FitHealthResult.Invalid(tr("Velikost souboru mimo limit", "File size over the limit"))
        return try {
            if (!Decode().isFileFit(ByteArrayInputStream(bytes))) return FitHealthResult.Invalid(tr("Není to FIT soubor", "This is not a FIT file"))
            if (!Decode().checkFileIntegrity(ByteArrayInputStream(bytes))) return FitHealthResult.Invalid(tr("Selhala kontrola integrity (CRC)", "The integrity check (CRC) failed"))
            val c = Collector()
            Decode().read(ByteArrayInputStream(bytes), c)
            FitHealthResult.Ok(c.result())
        } catch (_: OutOfMemoryError) {
            FitHealthResult.Invalid(tr("Soubor je příliš velký", "The file is too large"))
        } catch (_: LimitExceeded) {
            FitHealthResult.Invalid(tr("Příliš mnoho záznamů", "Too many records"))
        } catch (e: FitRuntimeException) {
            FitHealthResult.Invalid(tr("Chyba dekódování FIT: ${e.message}", "FIT decoding error: ${e.message}"))
        } catch (e: RuntimeException) {
            FitHealthResult.Invalid(tr("Neočekávaná chyba parseru: ${e.javaClass.simpleName}", "Unexpected parser error: ${e.javaClass.simpleName}"))
        }
    }

    /**
     * Zprávy se zpracují v pořadí souboru. Zkrácený čas (`timestamp_16`) záznamu monitoringu se dopočítává z času
     * předchozího záznamu monitoringu (plného nebo dopočítaného), stejně jako v ukázce dekódování ve FIT SDK. Plné
     * značky jiných zpráv základ nemění: např. `monitoring_hr_data` nese čas zarovnaný na den a vzorky po něm by
     * přesunul o hodiny zpět.
     */
    @Suppress("TooManyFunctions") // jeden malý obslužný kód na druh FIT zprávy
    private class Collector : MesgListener {
        var info: FitFileInfo? = null
        /** Čas posledního záznamu monitoringu, FIT sekundy. */
        var monitoringRef: Long? = null
        /** Začátek souboru z `monitoring_info`; základ jen do prvního záznamu monitoringu s vlastním časem. */
        var fileStartRef: Long? = null
        val hr = ArrayList<TimedValue>()
        val steps = ArrayList<StepSample>()
        val rhr = ArrayList<TimedValue>()
        val rhrWeekAverage = ArrayList<TimedValue>()
        val stress = ArrayList<TimedValue>()
        val bodyBattery = ArrayList<TimedValue>()
        val resp = ArrayList<TimedValue>()
        val spo2 = ArrayList<TimedValue>()
        val altitude = ArrayList<TimedValue>()
        val sleepLevels = ArrayList<Pair<Long, SleepStage>>()
        /** Události začátku spánku (ms): dolní mez první fáze. */
        val sleepStarts = ArrayList<Long>()
        var rawSleepSamples = 0
        val naps = ArrayList<NapEvent>()
        val daySummary = WatchDaySummary()
        val monitoringTotals = MonitoringTotals()
        var localOffsetS: Int? = null
        var assessment: SleepAssessment? = null
        val snapshots = FitSnapshots()
        val hrv = ArrayList<TimedValue>()
        var hrvSummary: HrvStatusSummary? = null
        var count = 0
        private var messages = 0

        private fun fitToMs(fitSeconds: Long): Long = (fitSeconds + com.garmin.fit.DateTime.OFFSET / 1000L) * 1000L

        private fun guard() {
            if (++count > MAX_SAMPLES) throw LimitExceeded()
        }

        @Suppress("CyclomaticComplexMethod") // plochý rozcestník podle čísla zprávy, logika je v obslužných funkcích
        override fun onMesg(m: Mesg) {
            if (++messages > MAX_MESSAGES) throw LimitExceeded()
            when (m.num) {
                MesgNum.FILE_ID -> onFileId(FileIdMesg(m))
                MesgNum.MONITORING_INFO -> onMonitoringInfo(m)
                MesgNum.MONITORING -> onMonitoring(MonitoringMesg(m))
                MesgNum.MONITORING_HR_DATA -> onRestingHr(MonitoringHrDataMesg(m))
                MesgNum.STRESS_LEVEL -> StressLevelMesg(m).let { s ->
                    val tsMs = s.stressLevelTime?.date?.time
                    // Záporné hodnoty a hodnoty nad 100 jsou v hodinkách značky „neměřeno / pohyb“.
                    add(stress, tsMs, s.stressLevelValue?.toDouble()) { it in 0.0..VALID_STRESS_MAX.toDouble() }
                    add(bodyBattery, tsMs, m.getFieldLongValue(BODY_BATTERY_STRESS_FIELD)?.toDouble()) { it in 0.0..BODY_BATTERY_MAX }
                }
                MesgNum.RECORD -> {
                    val ts = fullTimestamp(m)?.let(::fitToMs)
                    add(bodyBattery, ts, m.getFieldLongValue(BODY_BATTERY_RECORD_FIELD)?.toDouble()) { it in 0.0..BODY_BATTERY_MAX }
                    snapshots.addRecord(m)
                }
                MesgNum.SESSION -> snapshots.addSession(m)
                MesgNum.RESPIRATION_RATE -> RespirationRateMesg(m).let { r ->
                    add(resp, r.timestamp?.date?.time, r.respirationRate?.toDouble()) { it.isFinite() && it > 0 }
                }
                MesgNum.SPO2_DATA -> Spo2DataMesg(m).let { r ->
                    add(spo2, r.timestamp?.date?.time, r.readingSpo2?.toDouble()) { it in 50.0..100.0 }
                }
                ALTITUDE_MESG -> {
                    val metres = m.getFieldLongValue(0)?.let { it / ALTITUDE_SCALE - ALTITUDE_OFFSET }
                    add(altitude, fullTimestamp(m)?.let(::fitToMs), metres) { it in ALTITUDE_RANGE }
                }
                WatchDaySummary.MESG -> { guard(); daySummary.add(m) }
                MesgNum.SLEEP_LEVEL -> onSleepLevel(SleepLevelMesg(m))
                MesgNum.EVENT -> onEvent(m)
                MesgNum.NAP_EVENT -> onNap(NapEventMesg(m))
                SLEEP_DATA_RAW_MESG -> { guard(); rawSleepSamples++ }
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

        /** Plná časová značka zprávy (pole 253) ve FIT sekundách; neplatné hodnoty jsou `null`. */
        private fun fullTimestamp(m: Mesg): Long? = m.getFieldLongValue(TIMESTAMP_FIELD)?.takeIf { it in 1..0xFFFF_FFFEL }

        private fun onMonitoringInfo(m: Mesg) {
            val ts = fullTimestamp(m) ?: return
            fileStartRef = ts
            monitoringTotals.restingKcalPerDay = MonitoringInfoMesg(m).restingMetabolicRate
            // `local_timestamp` je tentýž okamžik v místním čase hodinek; rozdíl je posun pásma (násobek čtvrthodiny).
            val offset = m.getFieldLongValue(LOCAL_TIMESTAMP_FIELD)?.minus(ts) ?: return
            if (offset in -MAX_UTC_OFFSET_S..MAX_UTC_OFFSET_S && offset % UTC_OFFSET_STEP_S == 0L) localOffsetS = offset.toInt()
        }

        private fun onNap(n: NapEventMesg) {
            val start = n.startTime?.date?.time
            val end = n.endTime?.date?.time
            if (start == null || end == null) return
            if (end - start !in 1..MAX_NAP_MS) return
            guard()
            naps += NapEvent(start, end, deleted = n.isDeleted == Bool.TRUE)
        }

        private fun onEvent(m: Mesg) {
            if (m.getFieldLongValue(EVENT_FIELD) != SLEEP_EVENT || m.getFieldLongValue(EVENT_TYPE_FIELD) != EVENT_TYPE_START) return
            val ts = fullTimestamp(m) ?: return
            guard()
            sleepStarts += fitToMs(ts)
        }

        /**
         * Klidový tep dne je pole 1 (`current_day_resting_heart_rate`). Pole 0 (`resting_heart_rate`) je podle FIT
         * profilu sedmidenní klouzavý průměr; drží se zvlášť a hodnotu dne nikdy nenahrazuje.
         */
        private fun onRestingHr(r: MonitoringHrDataMesg) {
            val ts = r.timestamp?.date?.time
            val today = r.currentDayRestingHeartRate?.toDouble()?.takeIf { it in RESTING_HR_RANGE }
            if (today != null) {
                add(rhr, ts, today) { true }
            } else {
                add(rhrWeekAverage, ts, r.restingHeartRate?.toDouble()) { it in RESTING_HR_RANGE }
            }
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

        /** Čas záznamu monitoringu ve FIT sekundách: plná značka, jinak `timestamp_16` dopočítaný od předchozího záznamu. */
        private fun monitoringTime(r: MonitoringMesg): Long? {
            val ts16 = r.timestamp16
            val base = monitoringRef ?: fileStartRef
            return r.timestamp?.timestamp ?: if (ts16 == null || base == null) null else base + ((ts16 - base.toInt()) and TS16_MASK)
        }

        private fun onMonitoring(r: MonitoringMesg) {
            val fit = monitoringTime(r) ?: return
            // Každý záznam (i dopočítaný) je základem pro další, takže řetěz zůstává monotónní i přes 18,2 h.
            monitoringRef = fit
            monitoringTotals.add(r)
            val tsMs = fitToMs(fit)
            r.heartRate?.toInt()?.takeIf { it in 20..250 }?.let { guard(); hr += TimedValue(tsMs, it.toDouble()) }
            val type = r.activityType
            // V FIT profilu je `cycles` v dvojkrocích (scale 2.0), podpole `steps` má scale 1.0 → 1 cycle = 2 kroky.
            val stepCount = r.steps ?: if (type == ActivityType.WALKING || type == ActivityType.RUNNING) {
                r.cycles?.let { kotlin.math.round(it * 2.0).toLong() }
            } else {
                null
            }
            if (stepCount != null && stepCount in 0..WatchDayLimits.STEPS && type != null) {
                guard()
                steps += StepSample(tsMs, type.value.toInt(), stepCount)
            }
        }

        fun result(): FitHealth {
            val sleep = segments()
            val created = info?.timeCreatedMs
            val unstaged = if (sleep.none { it.stage.asleep } && rawSleepSamples > 0 && created != null) {
                UnstagedSleep(created, created + rawSleepSamples * RAW_SLEEP_SAMPLE_MS)
            } else {
                null
            }
            return health(sleep, unstaged)
        }

        private fun health(sleep: List<SleepSegment>, unstaged: UnstagedSleep?): FitHealth = FitHealth(
            info = info,
            heartRate = hr.sortedBy { it.tMs },
            stepSamples = steps.sortedBy { it.tMs },
            restingHeartRate = rhr.sortedBy { it.tMs },
            restingHeartRateWeekAverage = rhrWeekAverage.sortedBy { it.tMs },
            stress = stress.sortedBy { it.tMs },
            bodyBattery = bodyBattery.sortedBy { it.tMs },
            respiration = resp.sortedBy { it.tMs },
            spo2 = spo2.sortedBy { it.tMs },
            altitude = altitude.sortedBy { it.tMs },
            sleep = sleep,
            sleepAssessment = assessment,
            hrvSamples = hrv.sortedBy { it.tMs },
            hrvSummary = hrvSummary,
            unstagedSleep = unstaged,
            localTimeOffsetS = localOffsetS,
            naps = naps.sortedBy { it.startMs },
            dayTotals = daySummary.totals(::fitToMs) + monitoringTotals.totals(::fitToMs),
            snapshots = snapshots.result(),
        )

        /**
         * Značka úrovně spánku je horní mez: fáze trvá od předchozí značky (nebo od události začátku spánku) do své
         * značky, stejně jako ji čte Gadgetbridge (`GarminActivitySampleProvider.overlaySleep`). Čtení tak platí pro
         * hodinky, které zapisují značku každou minutu, i pro ty, které ji zapisují jen při změně fáze.
         *
         * Začátek, který určit nejde (první značka bez události, značka po výpadku), se počítá jmenovitou délkou.
         * Co je výpadek, záleží na rytmu souboru: u minutového záznamu mezera nad 30 min, jinak nad 4 h.
         */
        private fun segments(): List<SleepSegment> {
            val levels = sleepLevels.sortedBy { it.first }
            if (levels.isEmpty()) return emptyList()
            val gaps = levels.zipWithNext { a, b -> b.first - a.first }.filter { it > 0 }.sorted()
            val median = gaps.getOrNull(gaps.size / 2)
            val regular = median == null || median <= REGULAR_SLEEP_CADENCE_MS
            val nominal = if (regular && median != null) median else SLEEP_NOMINAL_MS
            val maxSpan = if (regular) MAX_SLEEP_GAP_MS else MAX_SLEEP_STAGE_MS
            val starts = sleepStarts.sorted()
            val out = ArrayList<SleepSegment>()
            var previous: Long? = null
            // Audit 2026-12-22 (9, finding 18): the levels come in time order, so one cursor over the sorted starts
            // finds the last start before each level. The former search from the end for every level was quadratic.
            val lastStart = LastBefore(starts)
            for ((end, stage) in levels) {
                val event = lastStart.before(end)
                val known = listOfNotNull(previous, event).maxOrNull()?.takeIf { end - it <= maxSpan }
                val start = known ?: (end - nominal)
                previous = end
                val last = out.lastOrNull()
                when {
                    start >= end -> Unit
                    last != null && last.stage == stage && last.endMs == start -> out[out.size - 1] = last.copy(endMs = end)
                    else -> out += SleepSegment(start, end, stage)
                }
            }
            return out
        }
    }

    /** The last of the sorted [values] below a bound, for bounds that only grow: one pass over [values] in all. */
    private class LastBefore(private val values: List<Long>) {
        private var cursor = 0

        fun before(bound: Long): Long? {
            while (cursor < values.size && values[cursor] < bound) cursor++
            return values.getOrNull(cursor - 1)
        }
    }
}
