package app.pulse4.fit

import app.pulse4.domain.MetricType
import com.garmin.fit.ActivityType
import com.garmin.fit.Bool
import com.garmin.fit.DateTime
import com.garmin.fit.EventMesg
import com.garmin.fit.EventType
import com.garmin.fit.Field
import com.garmin.fit.File
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.Manufacturer
import com.garmin.fit.Mesg
import com.garmin.fit.MonitoringHrDataMesg
import com.garmin.fit.MonitoringInfoMesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.NapEventMesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.RespirationRateMesg
import com.garmin.fit.SleepLevel
import com.garmin.fit.SleepLevelMesg
import com.garmin.fit.Spo2DataMesg
import com.garmin.fit.StressLevelMesg
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class FitHealthImporterTest {
    private val t0 = 1_100_000_000L

    private fun build(type: File, vararg m: Mesg): ByteArray {
        val f = java.io.File.createTempFile("pulse4-health", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply { this.type = type; manufacturer = Manufacturer.GARMIN; serialNumber = 1L; timeCreated = DateTime(t0) })
            m.forEach(enc::write)
            enc.close()
            return f.readBytes()
        } finally { f.delete() }
    }

    private fun ms(fit: Long) = (fit + 631_065_600L) * 1000L

    @Test fun `timestamp16 is resolved across 16 bit rollover`() {
        val base = (t0 or 0xFFF0L) // těsně před přetečením spodních 16 bitů
        val bytes = build(
            File.MONITORING_B,
            MonitoringMesg().apply { timestamp = DateTime(base); heartRate = 60 },
            MonitoringMesg().apply { timestamp16 = ((base + 0x20) and 0xFFFF).toInt(); heartRate = 70 },
            // Druhé přetečení o dalších >65 536 s musí zůstat monotónní.
            MonitoringMesg().apply { timestamp16 = ((base + 0x20 + 0x8000) and 0xFFFF).toInt(); heartRate = 72 },
            MonitoringMesg().apply { timestamp16 = ((base + 0x20 + 0x10010) and 0xFFFF).toInt(); heartRate = 75 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(
            listOf(ms(base), ms(base + 0x20), ms(base + 0x20 + 0x8000), ms(base + 0x20 + 0x10010)),
            h.heartRate.map { it.tMs },
        )
        assertEquals(File.MONITORING_B.value.toInt(), h.info?.type)
    }

    /**
     * FIT pravidlo zkráceného času: dopočítaná hodnota je základem pro další záznam, takže řetěz záznamů jen s
     * `timestamp_16` postupuje dál i více než 65 535 s (18,2 h) po poslední plné značce.
     */
    @Test fun `timestamp_16 chain keeps advancing beyond 18 hours after the last full timestamp`() {
        val mesgs = ArrayList<Mesg>()
        mesgs += MonitoringMesg().apply { timestamp = DateTime(t0); heartRate = 60 }
        for (i in 1..80) mesgs += MonitoringMesg().apply { timestamp16 = ((t0 + i * 900L) and 0xFFFF).toInt(); heartRate = 61 }
        val hr = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(build(File.MONITORING_B, *mesgs.toTypedArray()))).health.heartRate
        assertEquals(81, hr.size)
        assertEquals(ms(t0 + 80 * 900L), hr.maxOf { it.tMs }, "last sample (t0 + 20 h) must not fold back by 65 536 s")
    }

    /**
     * Základem pro `timestamp_16` je jen předchozí záznam monitoringu. Zpráva s časem zarovnaným na den
     * (`monitoring_hr_data`) nesmí večerní vzorky přesunout zpět do noci.
     */
    @Test fun `daily-aligned record does not drag later timestamp_16 samples back to the night`() {
        val midnight = t0 - Math.floorMod(t0 + 631_065_600L, 86_400L)
        val evening = midnight + 19 * 3600L
        val bytes = build(
            File.MONITORING_B,
            MonitoringMesg().apply { timestamp = DateTime(evening); heartRate = 70 },
            MonitoringHrDataMesg().apply { timestamp = DateTime(midnight); restingHeartRate = 55; currentDayRestingHeartRate = 54 },
            MonitoringMesg().apply { timestamp16 = ((evening + 900L) and 0xFFFF).toInt(); heartRate = 72 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(ms(evening), ms(evening + 900L)), h.heartRate.map { it.tMs })
    }

    @Test fun `timestamp_16 records before the first full monitoring timestamp count from the file start`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringInfoMesg().apply { timestamp = DateTime(t0) },
            MonitoringMesg().apply { timestamp16 = ((t0 + 60L) and 0xFFFF).toInt(); heartRate = 64 },
            MonitoringMesg().apply { timestamp16 = ((t0 + 120L) and 0xFFFF).toInt(); heartRate = 66 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(ms(t0 + 60L), ms(t0 + 120L)), h.heartRate.map { it.tMs })
    }

    @Test fun `timestamp_16 record without any time reference is dropped, not guessed`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringHrDataMesg().apply { timestamp = DateTime(t0); currentDayRestingHeartRate = 54 },
            MonitoringMesg().apply { timestamp16 = ((t0 + 60L) and 0xFFFF).toInt(); heartRate = 64 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertTrue(h.heartRate.isEmpty())
    }

    /**
     * FIT profil, `monitoring_hr_data`: pole 0 `resting_heart_rate` je „7-day rolling average“, pole 1
     * `current_day_resting_heart_rate` je „RHR for today only“. Klidový tep dne je pole 1.
     */
    @Test fun `resting heart rate of the day is the current-day value, not the 7-day rolling average`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringHrDataMesg().apply { timestamp = DateTime(t0); restingHeartRate = 60; currentDayRestingHeartRate = 52 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(52.0), h.restingHeartRate.map { it.value })
        assertTrue(h.restingHeartRateWeekAverage.isEmpty())
    }

    @Test fun `watch that sends only the 7-day average does not get it reported as the value of the day`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringHrDataMesg().apply { timestamp = DateTime(t0); restingHeartRate = 60 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertTrue(h.restingHeartRate.isEmpty())
        assertEquals(listOf(60.0), h.restingHeartRateWeekAverage.map { it.value })
        assertTrue(!h.isEmpty)
    }

    @Test fun `walking cycles fallback converts 1 cycle to 2 steps`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringMesg().apply { timestamp = DateTime(t0); activityType = ActivityType.WALKING; cycles = 50f },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(100L), h.stepSamples.map { it.cumulativeSteps })
    }

    @Test fun `steps only from walking and running cycles, implausible values dropped`() {
        val bytes = build(
            File.MONITORING_B,
            MonitoringMesg().apply { timestamp = DateTime(t0); activityType = ActivityType.WALKING; steps = 100L; heartRate = 255.toShort() },
            MonitoringMesg().apply { timestamp = DateTime(t0 + 60); activityType = ActivityType.CYCLING; cycles = 50f },
            MonitoringMesg().apply { timestamp = DateTime(t0 + 120); activityType = ActivityType.WALKING; steps = 4_000_000L },
            RespirationRateMesg().apply { timestamp = DateTime(t0); respirationRate = 14.5f },
            Spo2DataMesg().apply { timestamp = DateTime(t0); readingSpo2 = 96 },
            Spo2DataMesg().apply { timestamp = DateTime(t0 + 60); readingSpo2 = 20 },
        )
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(100L), h.stepSamples.map { it.cumulativeSteps })
        assertTrue(h.heartRate.isEmpty())
        assertEquals(listOf(14.5), h.respiration.map { it.value })
        assertEquals(listOf(96.0), h.spo2.map { it.value })
    }

    @Test fun `sleep levels merge into segments and long gaps are not sleep`() {
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 60); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 120); sleepLevel = SleepLevel.DEEP },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 120 + 3600); sleepLevel = SleepLevel.REM },
        )
        val segs = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health.sleep
        assertEquals(listOf(SleepStage.LIGHT, SleepStage.DEEP, SleepStage.REM), segs.map { it.stage })
        assertEquals(listOf(120L, 60L, 60L), segs.map { it.durationS })
    }

    @Test fun `sleep level timestamp is the end of its stage`() {
        // Horní meze jako v Gadgetbridge: značka v t0+60 říká, že LIGHT trval do t0+60, ne od t0+60.
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0); sleepLevel = SleepLevel.AWAKE },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 60); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 120); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 180); sleepLevel = SleepLevel.DEEP },
        )
        val segs = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health.sleep
        assertEquals(
            listOf(
                SleepSegment(ms(t0 - 60), ms(t0), SleepStage.AWAKE),
                SleepSegment(ms(t0), ms(t0 + 120), SleepStage.LIGHT),
                SleepSegment(ms(t0 + 120), ms(t0 + 180), SleepStage.DEEP),
            ),
            segs,
        )
    }

    private fun sleepStart(fit: Long) = EventMesg().apply {
        timestamp = DateTime(fit)
        setFieldValue(EventMesg.EventFieldNum, 0, 74, Fit.SUBFIELD_INDEX_MAIN_FIELD) // „spánek“, mimo veřejný profil
        eventType = EventType.START
    }

    @Test fun `watch that writes a sleep level only on stage change keeps the whole stage`() {
        // Usnutí v t0, pak jen změny fází: 20 min lehký, 70 min hluboký, 10 min lehký, 40 min REM.
        val bytes = build(
            File.MONITORING_B,
            sleepStart(t0),
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 20 * 60); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 90 * 60); sleepLevel = SleepLevel.DEEP },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 100 * 60); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 140 * 60); sleepLevel = SleepLevel.REM },
        )
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(SleepStage.LIGHT, SleepStage.DEEP, SleepStage.LIGHT, SleepStage.REM), health.sleep.map { it.stage })
        assertEquals(listOf(20L, 70L, 10L, 40L), health.sleep.map { it.durationS / 60 })
        assertEquals(ms(t0), health.sleep.first().startMs)
        assertEquals(SleepContent.STAGED, health.sleepContent)
    }

    @Test fun `first sleep stage without a start event is counted with the nominal length only`() {
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 20 * 60); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 90 * 60); sleepLevel = SleepLevel.DEEP },
        )
        val segs = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health.sleep
        assertEquals(listOf(1L, 70L), segs.map { it.durationS / 60 })
    }

    @Test fun `implausibly long single stage is treated as a gap in the data`() {
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0); sleepLevel = SleepLevel.LIGHT },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 40 * 60); sleepLevel = SleepLevel.DEEP },
            // Další značka až za 9 h (druhý spánek v témže souboru): REM netrval 9 h.
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 40 * 60 + 9 * 3600); sleepLevel = SleepLevel.REM },
        )
        val segs = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health.sleep
        assertEquals(listOf(1L, 40L, 1L), segs.map { it.durationS / 60 })
    }

    private fun byteMesg(num: Int, field: Int, bytes: ByteArray): Mesg = object : Mesg("unknown", num) {}.apply {
        addField(
            object : Field("bytes", field, Fit.BASE_TYPE_BYTE, 1.0, 0.0, "", false, com.garmin.fit.Profile.Type.BYTE) {}
                .apply { bytes.forEach { addValue((it.toInt() and 0xFF).toShort()) } },
        )
    }

    private fun rawSleepSample(): Mesg = byteMesg(274, 0, ByteArray(20) { it.toByte() })

    @Test fun `day summary gives calories, floors and intensity minutes only when its calories add up`() {
        fun item(item: Int, value: Int) = byteMesg(
            WatchDaySummary.MESG, 2,
            ByteBuffer.allocate(10).order(ByteOrder.LITTLE_ENDIAN).putInt(t0.toInt()).put(3).put(item.toByte()).putInt(value).array(),
        )
        fun totals(resting: Int) = assertIs<FitHealthResult.Ok>(
            FitHealthImporter.parse(build(File.MONITORING_B, item(3, 412_300), item(4, 2_000), item(5, 300), item(6, resting), item(7, 20f.toRawBits()), item(11, 95))),
        ).health.dayTotals
        assertEquals(
            listOf(
                MetricType.CALORIES to 2_000.0, MetricType.ACTIVE_CALORIES to 300.0, MetricType.DISTANCE to 4_123.0,
                MetricType.FLOORS to 6.0, MetricType.ASCENT to 20.0, MetricType.INTENSITY_MINUTES to 95.0,
            ).map { (type, v) -> DayTotal(type, ms(t0), v) },
            totals(1_700),
        )
        assertEquals(emptyList(), totals(1_600))
    }

    @Test fun `monitoring summary written at midnight gives the totals of the whole day`() {
        fun moved(type: ActivityType, metres: Float, kcal: Int) = MonitoringMesg().apply {
            timestamp = DateTime(t0); activityType = type; distance = metres; activeCalories = kcal; durationMin = 1_440
        }
        val climbed = object : Mesg("monitoring", 55) {}.apply {
            for ((num, value) in listOf(253 to t0, 35 to 42_888L)) {
                addField(object : Field("f$num", num, Fit.BASE_TYPE_UINT32, 1.0, 0.0, "", false, com.garmin.fit.Profile.Type.UINT32) {}.apply { setValue(value) })
            }
        }
        val info = MonitoringInfoMesg().apply { timestamp = DateTime(t0 - 3_600); restingMetabolicRate = 2_250 }
        val summary = arrayOf(moved(ActivityType.SEDENTARY, 0f, 14), moved(ActivityType.WALKING, 3_000f, 199), climbed)
        fun totals(vararg m: Mesg) = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(build(File.MONITORING_B, *m))).health.dayTotals
        val all = listOf(
            MetricType.CALORIES to 2_463.0, MetricType.ACTIVE_CALORIES to 213.0, MetricType.DISTANCE to 3_000.0,
            MetricType.FLOORS to 14.0, MetricType.ASCENT to 42.888,
        ).map { (type, v) -> DayTotal(type, ms(t0), v) }
        assertEquals(all, totals(info, *summary))
        assertEquals(all.drop(1), totals(*summary), "bez klidového výdeje hodinek se celkové kalorie neodhadují")
        val text = assertNotNull(FitInspector.inspect(build(File.MONITORING_B, object : Mesg("unknown", 273) {}.apply {
            addField(object : Field("f4", 4, Fit.BASE_TYPE_STRING, 1.0, 0.0, "", false, com.garmin.fit.Profile.Type.STRING) {}.apply { setValue("6.24") })
        })))
        assertEquals(2, text.totalMessages, "textové neznámé pole nesmí vyřadit celý soubor z přehledu")
    }

    @Test fun `altitude is read in metres and nonsense is dropped`() {
        fun altitude(at: Long, raw: Long) = object : Mesg("unknown", 279) {}.apply {
            for ((num, value) in listOf(253 to at, 0 to raw)) {
                addField(object : Field("f$num", num, Fit.BASE_TYPE_UINT32, 1.0, 0.0, "", false, com.garmin.fit.Profile.Type.UINT32) {}.apply { setValue(value) })
            }
        }
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(build(File.MONITORING_B, altitude(t0, 3_750), altitude(t0 + 60, 90_000)))).health
        assertEquals(listOf(TimedValue(ms(t0), 250.0)), health.altitude)
    }

    @Test fun `sleep file without stages yields an estimated window from the raw samples`() {
        // Hodinky bez vlastního výpočtu fází (Gadgetbridge #4048): úrovně jsou jen „bdění“, k tomu surové vzorky po minutě.
        val mesgs = ArrayList<Mesg>()
        repeat(3) { i -> mesgs += SleepLevelMesg().apply { timestamp = DateTime(t0 + i * 60L); sleepLevel = SleepLevel.AWAKE } }
        repeat(420) { mesgs += rawSleepSample() }
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(build(File.MONITORING_B, *mesgs.toTypedArray()))).health
        assertEquals(SleepContent.UNSTAGED, health.sleepContent)
        // Okno jako v Gadgetbridge: od vytvoření souboru (file_id.time_created = t0), minuta na vzorek.
        assertEquals(UnstagedSleep(ms(t0), ms(t0 + 420 * 60)), health.unstagedSleep)
        assertEquals(420 * 60L, health.unstagedSleep?.durationS)
    }

    @Test fun `raw samples are ignored when the watch staged the sleep itself`() {
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0); sleepLevel = SleepLevel.LIGHT },
            rawSleepSample(),
            rawSleepSample(),
        )
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(SleepContent.STAGED, health.sleepContent)
        assertNull(health.unstagedSleep)
    }

    @Test fun `sleep file with only awake levels and no raw samples is reported as having no sleep stages`() {
        val bytes = build(
            File.MONITORING_B,
            SleepLevelMesg().apply { timestamp = DateTime(t0); sleepLevel = SleepLevel.AWAKE },
            SleepLevelMesg().apply { timestamp = DateTime(t0 + 60); sleepLevel = SleepLevel.UNMEASURABLE },
        )
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(SleepContent.NO_SLEEP_STAGES, health.sleepContent)
        assertNull(health.unstagedSleep)
        val monitoringOnly = build(File.MONITORING_B, MonitoringMesg().apply { timestamp = DateTime(t0); heartRate = 60 })
        assertEquals(SleepContent.NONE, assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(monitoringOnly)).health.sleepContent)
    }

    @Test fun `nap events are read with their deleted flag`() {
        val bytes = build(
            File.MONITORING_B,
            NapEventMesg().apply { startTime = DateTime(t0); endTime = DateTime(t0 + 25 * 60) },
            NapEventMesg().apply { startTime = DateTime(t0 + 7200); endTime = DateTime(t0 + 7200 + 600); isDeleted = Bool.TRUE },
            NapEventMesg().apply { startTime = DateTime(t0 + 9000); endTime = DateTime(t0 + 9000) }, // nulová délka: neplatné
        )
        val health = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(NapEvent(ms(t0), ms(t0 + 25 * 60)), NapEvent(ms(t0 + 7200), ms(t0 + 7800), deleted = true)), health.naps)
    }

    @Test fun `monitoring_info gives the offset of the watch local time`() {
        val plusOne = build(
            File.MONITORING_B,
            MonitoringInfoMesg().apply { timestamp = DateTime(t0); localTimestamp = t0 + 3600 },
            MonitoringMesg().apply { timestamp = DateTime(t0 + 60); heartRate = 60 },
        )
        assertEquals(3600, assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(plusOne)).health.localTimeOffsetS)
        val minusFive = build(File.MONITORING_B, MonitoringInfoMesg().apply { timestamp = DateTime(t0); localTimestamp = t0 - 5 * 3600 })
        assertEquals(-5 * 3600, assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(minusFive)).health.localTimeOffsetS)
        // Nesmyslný rozdíl (není násobek čtvrthodiny, nebo mimo rozsah pásem) se nepoužije.
        val odd = build(File.MONITORING_B, MonitoringInfoMesg().apply { timestamp = DateTime(t0); localTimestamp = t0 + 3601 })
        assertNull(assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(odd)).health.localTimeOffsetS)
        val far = build(File.MONITORING_B, MonitoringInfoMesg().apply { timestamp = DateTime(t0); localTimestamp = t0 + 20 * 3600 })
        assertNull(assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(far)).health.localTimeOffsetS)
    }

    @Test fun `garbage and truncated input are rejected without exceptions`() {
        assertIs<FitHealthResult.Invalid>(FitHealthImporter.parse(ByteArray(0)))
        assertIs<FitHealthResult.Invalid>(FitHealthImporter.parse(ByteArray(100) { 7 }))
        val ok = build(File.MONITORING_B, MonitoringMesg().apply { timestamp = DateTime(t0); heartRate = 60 })
        assertIs<FitHealthResult.Invalid>(FitHealthImporter.parse(ok.copyOf(ok.size - 3)))
    }

    private fun unknownUint8Field(num: Int, value: Int): Field =
        object : Field("unknown", num, Fit.BASE_TYPE_UINT8, 1.0, 0.0, "", false, com.garmin.fit.Profile.Type.UINT8) {}
            .apply { setValue(value) }

    @Test fun `body battery from stress_level field 3 and record field 143 is parsed and inspected`() {
        val stress = StressLevelMesg().apply {
            stressLevelTime = DateTime(t0)
            stressLevelValue = 28
            addField(unknownUint8Field(3, 74))
        }
        val rec = RecordMesg().apply {
            timestamp = DateTime(t0 + 60)
            addField(unknownUint8Field(143, 71))
        }
        val bytes = build(File.MONITORING_B, stress, rec)
        val h = assertIs<FitHealthResult.Ok>(FitHealthImporter.parse(bytes)).health
        assertEquals(listOf(74.0, 71.0), h.bodyBattery.map { it.value })
        val report = assertNotNull(FitInspector.inspect(bytes))
        val text = report.format()
        assertTrue(text.contains("f3:1x [74..74]"), text)
        assertTrue(text.contains("f143:1x [71..71]"), text)
    }
}
