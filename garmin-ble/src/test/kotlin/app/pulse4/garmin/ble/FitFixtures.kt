package app.pulse4.garmin.ble

import com.garmin.fit.ActivityType
import com.garmin.fit.DateTime
import com.garmin.fit.File
import com.garmin.fit.FileEncoder
import com.garmin.fit.FileIdMesg
import com.garmin.fit.Fit
import com.garmin.fit.HrvStatus
import com.garmin.fit.HrvStatusSummaryMesg
import com.garmin.fit.HrvValueMesg
import com.garmin.fit.Manufacturer
import com.garmin.fit.Mesg
import com.garmin.fit.MonitoringHrDataMesg
import com.garmin.fit.MonitoringMesg
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SleepAssessmentMesg
import com.garmin.fit.SleepLevel
import com.garmin.fit.SleepLevelMesg
import com.garmin.fit.StressLevelMesg

/** Skutečné FIT soubory složené oficiálním FIT SDK, se kterými pracuje simulátor hodinek. */
object FitFixtures {
    /** 2026-12-11T22:00:00Z v sekundách FIT (od 1989-12-31). */
    val night: Long = GarminTime.fromEpochMs(1_797_026_400_000L)

    fun encode(type: File, vararg mesgs: Mesg): ByteArray {
        val f = java.io.File.createTempFile("pulse4-ble", ".fit")
        try {
            val enc = FileEncoder(f, Fit.ProtocolVersion.V2_0)
            enc.write(FileIdMesg().apply {
                this.type = type; manufacturer = Manufacturer.GARMIN; product = 3990; serialNumber = 3_456_789_012L; timeCreated = DateTime(night)
            })
            mesgs.forEach(enc::write)
            enc.close()
            return f.readBytes()
        } finally {
            f.delete()
        }
    }

    /** Monitoring: plná značka, pak záznamy jen s timestamp_16; kroky chůze a běhu jsou kumulativní. */
    fun monitoring(t0: Long = night + 9 * 3600): ByteArray = encode(
        File.MONITORING_B,
        MonitoringMesg().apply { timestamp = DateTime(t0); activityType = ActivityType.WALKING; steps = 1200L; heartRate = 61 },
        MonitoringMesg().apply { timestamp16 = ((t0 + 60) and 0xFFFF).toInt(); heartRate = 63 },
        MonitoringMesg().apply { timestamp16 = ((t0 + 120) and 0xFFFF).toInt(); heartRate = 65 },
        MonitoringMesg().apply { timestamp = DateTime(t0 + 1800); activityType = ActivityType.WALKING; steps = 2500L; heartRate = 90 },
        MonitoringMesg().apply { timestamp = DateTime(t0 + 1860); activityType = ActivityType.RUNNING; steps = 800L },
        // Pole 0 je sedmidenní průměr (57), pole 1 klidový tep dne (52).
        MonitoringHrDataMesg().apply { timestamp = DateTime(t0 + 1900); restingHeartRate = 57; currentDayRestingHeartRate = 52 },
        StressLevelMesg().apply { stressLevelTime = DateTime(t0 + 60); stressLevelValue = 30 },
        StressLevelMesg().apply { stressLevelTime = DateTime(t0 + 240); stressLevelValue = 40 },
        StressLevelMesg().apply { stressLevelTime = DateTime(t0 + 300); stressLevelValue = -2 }, // „pohyb“, neplatné
    )

    /** Spánek: 5 min bdění, 30 lehký, 20 hluboký, 15 REM, 2 bdění, 10 lehký, 3 bdění (po minutách). */
    fun sleep(t0: Long = night): ByteArray {
        val plan = listOf(SleepLevel.AWAKE to 5, SleepLevel.LIGHT to 30, SleepLevel.DEEP to 20, SleepLevel.REM to 15,
            SleepLevel.AWAKE to 2, SleepLevel.LIGHT to 10, SleepLevel.AWAKE to 3)
        val mesgs = ArrayList<Mesg>()
        var t = t0
        for ((level, minutes) in plan) repeat(minutes) {
            mesgs += SleepLevelMesg().apply { timestamp = DateTime(t); sleepLevel = level }
            t += 60
        }
        mesgs += SleepAssessmentMesg().apply { overallSleepScore = 82; awakeningsCount = 1 }
        return encode(File.MONITORING_B, *mesgs.toTypedArray())
    }

    fun hrv(t0: Long = night + 3600): ByteArray = encode(
        File.MONITORING_B,
        HrvValueMesg().apply { timestamp = DateTime(t0); value = 40f },
        HrvValueMesg().apply { timestamp = DateTime(t0 + 300); value = 50f },
        HrvValueMesg().apply { timestamp = DateTime(t0 + 600); value = 60f },
        HrvStatusSummaryMesg().apply { timestamp = DateTime(t0 + 7 * 3600); lastNightAverage = 48f; weeklyAverage = 51f; status = HrvStatus.BALANCED },
    )

    fun activity(t0: Long = night + 10 * 3600): ByteArray = encode(
        File.ACTIVITY,
        *(0 until 5).map { i -> RecordMesg().apply { timestamp = DateTime(t0 + i * 5); heartRate = (140 + i).toShort(); distance = i * 15f } }.toTypedArray(),
        SessionMesg().apply { startTime = DateTime(t0); sport = com.garmin.fit.Sport.RUNNING; totalElapsedTime = 20f; totalTimerTime = 20f; totalDistance = 60f },
    )
}
