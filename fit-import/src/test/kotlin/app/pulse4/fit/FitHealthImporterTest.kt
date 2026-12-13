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
