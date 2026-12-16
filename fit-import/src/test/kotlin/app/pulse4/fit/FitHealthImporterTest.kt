package app.pulse4.fit

import com.garmin.fit.ActivityType
import com.garmin.fit.DateTime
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
import com.garmin.fit.RecordMesg
import com.garmin.fit.RespirationRateMesg
import com.garmin.fit.SleepLevel
import com.garmin.fit.SleepLevelMesg
import com.garmin.fit.Spo2DataMesg
import com.garmin.fit.StressLevelMesg
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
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
