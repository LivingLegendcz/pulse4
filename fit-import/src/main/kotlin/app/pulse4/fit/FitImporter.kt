package app.pulse4.fit

import app.pulse4.analytics.ActivityMath
import app.pulse4.domain.Sport
import app.pulse4.domain.StrengthSet
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.tr
import com.garmin.fit.Decode
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.LapMesg
import com.garmin.fit.MesgBroadcaster
import com.garmin.fit.RecordMesg
import com.garmin.fit.SessionMesg
import com.garmin.fit.SetMesg
import java.io.ByteArrayInputStream

data class ParsedLap(
    val startMs: Long,
    val endMs: Long,
    val distanceM: Double?,
    val startLat: Double?,
    val startLon: Double?,
    val avgHeartRate: Int?,
    val maxHeartRate: Int? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val ascentM: Double? = null,
    val descentM: Double? = null,
    val avgCadence: Double? = null,
    val avgPowerW: Int? = null,
    val caloriesKcal: Double? = null,
)

data class ParsedFit(
    val sport: Sport,
    val startMs: Long,
    val totalTimeS: Double,
    val movingTimeS: Double?,
    val distanceM: Double?,
    val ascentM: Double?,
    val avgHeartRate: Int?,
    val maxHeartRate: Int?,
    val points: List<TrackPoint>,
    val laps: List<ParsedLap>,
    val descentM: Double? = null,
    val caloriesKcal: Double? = null,
    val avgSpeedMps: Double? = null,
    val maxSpeedMps: Double? = null,
    val avgCadence: Double? = null,
    val maxCadence: Double? = null,
    val avgPowerW: Double? = null,
    val maxPowerW: Double? = null,
    val normPowerW: Double? = null,
    val aerobicTrainingEffect: Double? = null,
    val anaerobicTrainingEffect: Double? = null,
    val avgStrideLengthCm: Double? = null,
    val avgVerticalOscillationCm: Double? = null,
    val avgGroundContactTimeMs: Double? = null,
    val avgVerticalRatioPct: Double? = null,
    val steps: Int? = null,
    val strengthSets: List<StrengthSet> = emptyList(),
    val totalReps: Int? = null,
    val totalStrokes: Int? = null,
    val avgSwolf: Int? = null,
    val poolLengthM: Double? = null,
    /** Čas v tepových zónách Z1–Z5 zapsaný hodinkami (FIT `time_in_zone`); prázdné, když ho soubor nenese. */
    val hrZoneTimesS: List<Double> = emptyList(),
)

data class FitSessionIndex(
    val sport: Sport,
    val startMs: Long,
)

sealed interface FitResult {
    data class Ok(
        val parsed: ParsedFit,
        val sessions: List<ParsedFit> = listOf(parsed),
    ) : FitResult
    /** Soubor je nedůvěryhodný vstup: při chybě se zachová pro diagnostiku, ale nerozbije historii. */
    data class Invalid(val reason: String) : FitResult
}

/**
 * Dekódování FIT. Neplatné hodnoty (sentinel hodnoty SDK vrací jako `null`) zůstávají `null`;
 * chybějící GPS se nikdy nepřevádí na 0°/0°.
 */
object FitImporter {
    const val MAX_BYTES = 50 * 1024 * 1024
    // Audit 2026-12 (8): ~55 h of 1 Hz records; each boxed TrackPoint plus its copies costs far more than the bytes.
    const val MAX_RECORDS = 200_000
    const val MAX_LAPS = 5_000
    const val MAX_SETS = 5_000
    const val MAX_SESSIONS = 64
    private const val SEMICIRCLE_TO_DEG = 180.0 / 2147483648.0

    private class FitLimitExceededException(message: String) : RuntimeException(message)

    private fun Double?.finiteOrNull(): Double? = this?.takeIf { it.isFinite() }

    fun parse(bytes: ByteArray): FitResult {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return FitResult.Invalid(tr("Velikost souboru mimo limit", "File size over the limit"))
        return try {
            val probe = Decode()
            if (!probe.isFileFit(ByteArrayInputStream(bytes))) return FitResult.Invalid(tr("Není to FIT soubor", "This is not a FIT file"))
            if (!Decode().checkFileIntegrity(ByteArrayInputStream(bytes))) return FitResult.Invalid(tr("Selhala kontrola integrity (CRC)", "The integrity check (CRC) failed"))

            val rawPoints = ArrayList<Pair<TrackPoint, Double?>>() // point + raw fractional cadence
            val rawLaps = ArrayList<Pair<LapMesg, ParsedLap>>()
            val strengthSets = ArrayList<StrengthSet>()
            val rawSessions = ArrayList<SessionMesg>()
            val rawZones = ArrayList<com.garmin.fit.TimeInZoneMesg>()

            val decode = Decode()
            val broadcaster = MesgBroadcaster(decode)
            broadcaster.addListener(com.garmin.fit.TimeInZoneMesgListener { if (rawZones.size < MAX_LAPS + MAX_SESSIONS) rawZones += it })
            broadcaster.addListener(com.garmin.fit.RecordMesgListener { m: RecordMesg ->
                if (rawPoints.size >= MAX_RECORDS) throw FitLimitExceededException(tr("Příliš mnoho záznamů", "Too many records"))
                val ts = m.timestamp ?: return@RecordMesgListener
                // RecordMesg.StepLengthFieldNum (85) je délka kroku v mm (nikoli Performance Condition).
                val stepLen = m.stepLength?.toDouble()?.div(1000.0).finiteOrNull()
                // RecordMesg.VerticalOscillationFieldNum je vždy v mm -> převod na cm (/ 10).
                val vertOsc = m.verticalOscillation?.toDouble()?.div(10.0).finiteOrNull()
                val vertRatio = m.verticalRatio?.toDouble().finiteOrNull()
                val stanceTime = m.stanceTime?.toDouble().finiteOrNull()
                val stanceBal = m.stanceTimeBalance?.toDouble().finiteOrNull()
                val rawCad = m.cadence?.let { it.toDouble() + (m.fractionalCadence?.toDouble().finiteOrNull() ?: 0.0) }.finiteOrNull()
                // Nedokumentovaná pole 140/141 (stamina) a 85 (chybně mapované jako perfCond) záměrně nemapujeme.

                rawPoints += TrackPoint(
                    tMs = ts.date.time,
                    lat = m.positionLat?.let { it * SEMICIRCLE_TO_DEG }.finiteOrNull(),
                    lon = m.positionLong?.let { it * SEMICIRCLE_TO_DEG }.finiteOrNull(),
                    elevationM = (m.enhancedAltitude ?: m.altitude)?.toDouble().finiteOrNull(),
                    heartRate = m.heartRate?.toInt(),
                    speedMps = (m.enhancedSpeed ?: m.speed)?.toDouble().finiteOrNull(),
                    cadence = m.cadence?.toInt(),
                    powerW = m.power,
                    distanceM = m.distance?.toDouble().finiteOrNull(),
                    strideLengthM = stepLen,
                    verticalOscillationCm = vertOsc,
                    verticalRatioPct = vertRatio,
                    groundContactTimeMs = stanceTime,
                    groundContactBalancePct = stanceBal,
                    staminaPct = null,
                    staminaPotentialPct = null,
                    performanceCondition = null,
                ) to rawCad
            })
            broadcaster.addListener(com.garmin.fit.LapMesgListener { m: LapMesg ->
                if (rawLaps.size >= MAX_LAPS) throw FitLimitExceededException(tr("Příliš mnoho kol", "Too many laps"))
                val start = m.startTime?.date?.time ?: return@LapMesgListener
                val end = m.timestamp?.date?.time
                    ?: (start + ((m.totalElapsedTime ?: m.totalTimerTime)?.toDouble().finiteOrNull()?.let { (it * 1000).toLong() } ?: 0L))
                rawLaps += m to ParsedLap(
                    startMs = start,
                    endMs = end.coerceAtLeast(start),
                    distanceM = m.totalDistance?.toDouble().finiteOrNull(),
                    startLat = m.startPositionLat?.let { it * SEMICIRCLE_TO_DEG }.finiteOrNull(),
                    startLon = m.startPositionLong?.let { it * SEMICIRCLE_TO_DEG }.finiteOrNull(),
                    avgHeartRate = m.avgHeartRate?.toInt(),
                    maxHeartRate = m.maxHeartRate?.toInt(),
                    avgSpeedMps = (m.enhancedAvgSpeed ?: m.avgSpeed)?.toDouble().finiteOrNull(),
                    maxSpeedMps = (m.enhancedMaxSpeed ?: m.maxSpeed)?.toDouble().finiteOrNull(),
                    ascentM = m.totalAscent?.toDouble().finiteOrNull(),
                    descentM = m.totalDescent?.toDouble().finiteOrNull(),
                    avgCadence = m.avgCadence?.toDouble().finiteOrNull(),
                    avgPowerW = m.avgPower,
                    caloriesKcal = m.totalCalories?.toDouble().finiteOrNull(),
                )
            })
            broadcaster.addListener(com.garmin.fit.SetMesgListener { m: SetMesg ->
                if (strengthSets.size >= MAX_SETS) throw FitLimitExceededException(tr("Příliš mnoho sérií", "Too many sets"))
                val setTypeStr = when (m.setType) {
                    com.garmin.fit.SetType.ACTIVE -> "ACTIVE"
                    com.garmin.fit.SetType.REST -> "REST"
                    else -> if ((m.repetitions ?: 0) > 0) "ACTIVE" else "REST"
                }
                val catStr = if (m.numCategory > 0) {
                    m.getCategory(0)?.let { com.garmin.fit.ExerciseCategory.getStringFromValue(it) }?.takeIf { it.isNotBlank() }
                } else null

                strengthSets += StrengthSet(
                    index = strengthSets.size + 1,
                    setType = setTypeStr,
                    reps = m.repetitions?.takeIf { it > 0 },
                    weightKg = m.weight?.toDouble().finiteOrNull()?.takeIf { it > 0.0 },
                    durationS = m.duration?.toDouble().finiteOrNull()?.takeIf { it > 0.0 },
                    exerciseCategory = catStr,
                    exerciseName = catStr,
                    startUtcMs = m.startTime?.date?.time ?: m.timestamp?.date?.time,
                    wktStepIndex = m.wktStepIndex,
                )
            })
            broadcaster.addListener(com.garmin.fit.SessionMesgListener {
                if (rawSessions.size >= MAX_SESSIONS) throw FitLimitExceededException(tr("Příliš mnoho relací", "Too many sessions"))
                rawSessions += it
            })
            broadcaster.run(ByteArrayInputStream(bytes))
            if (rawPoints.isEmpty() && rawSessions.isEmpty() && strengthSets.isEmpty()) return FitResult.Invalid(tr("Soubor neobsahuje aktivitu", "The file contains no activity"))

            if (rawSessions.isNotEmpty() && rawSessions.all(FitSnapshots::isSnapshot)) return FitResult.Invalid(tr("Je to zdravotní snímek, ne aktivita", "This is a Health Snapshot, not an activity"))

            rawPoints.sortBy { it.first.tMs }

            fun isFootSport(sp: Sport): Boolean =
                sp == Sport.RUNNING || sp == Sport.WALKING || sp == Sport.HIKING

            fun buildParsedFit(
                s: SessionMesg?,
                sessPoints: List<Pair<TrackPoint, Double?>>,
                sessLaps: List<Pair<LapMesg, ParsedLap>>,
                sessStrength: List<StrengthSet>,
            ): ParsedFit? {
                val start = s?.startTime?.date?.time
                    ?: sessPoints.firstOrNull()?.first?.tMs
                    ?: sessStrength.firstOrNull()?.startUtcMs
                    ?: return null
                val baseSport = s?.sport?.let { mapSport(it, s.subSport) } ?: Sport.OTHER
                val mappedSport = if (baseSport == Sport.OTHER && sessStrength.isNotEmpty()) Sport.STRENGTH else baseSport
                val cadMult = if (isFootSport(mappedSport)) 2.0 else 1.0

                val scaledPoints = sessPoints.map { (pt, rawCad) ->
                    val scaledCad = rawCad?.let { kotlin.math.round(it * cadMult).toInt() }
                    if (scaledCad != pt.cadence) pt.copy(cadence = scaledCad) else pt
                }
                val scaledLaps = sessLaps.map { (lapMesg, lap) ->
                    val lapSport = lapMesg.sport?.let { mapSport(it, lapMesg.subSport) } ?: mappedSport
                    val lapCadMult = if (isFootSport(lapSport)) 2.0 else 1.0
                    val scaledAvgCad = lapMesg.avgCadence?.let { it.toDouble() * lapCadMult }
                    if (scaledAvgCad != lap.avgCadence) lap.copy(avgCadence = scaledAvgCad) else lap
                }

                val computed = ActivityMath.summarize(scaledPoints)
                val totalTimeS = s?.totalElapsedTime?.toDouble()?.takeIf { it > 0.0 } ?: computed.totalTimeS
                return ParsedFit(
                    sport = mappedSport,
                    startMs = start,
                    totalTimeS = totalTimeS,
                    movingTimeS = s?.totalTimerTime?.toDouble()?.takeIf { it > 0.0 }
                        ?: computed.movingTimeS.takeIf { it > 0.0 && scaledPoints.size > 1 }
                        ?: totalTimeS.takeIf { it > 0.0 },
                    distanceM = s?.totalDistance?.toDouble() ?: computed.distanceM.takeIf { it > 0 },
                    ascentM = s?.totalAscent?.toDouble() ?: computed.ascentM.takeIf { scaledPoints.any { p -> p.elevationM != null } },
                    avgHeartRate = s?.avgHeartRate?.toInt() ?: scaledPoints.mapNotNull { it.heartRate }.takeIf { it.isNotEmpty() }?.average()?.toInt(),
                    maxHeartRate = s?.maxHeartRate?.toInt() ?: scaledPoints.mapNotNull { it.heartRate }.maxOrNull(),
                    points = scaledPoints,
                    laps = scaledLaps,
                    descentM = s?.totalDescent?.toDouble() ?: computed.descentM.takeIf { scaledPoints.any { p -> p.elevationM != null } },
                    caloriesKcal = s?.totalCalories?.toDouble(),
                    avgSpeedMps = (s?.enhancedAvgSpeed ?: s?.avgSpeed)?.toDouble() ?: scaledPoints.mapNotNull { it.speedMps }.takeIf { it.isNotEmpty() }?.average(),
                    maxSpeedMps = (s?.enhancedMaxSpeed ?: s?.maxSpeed)?.toDouble() ?: scaledPoints.mapNotNull { it.speedMps }.maxOrNull(),
                    avgCadence = s?.avgCadence?.let { it.toDouble() * cadMult } ?: scaledPoints.mapNotNull { it.cadence }.takeIf { it.isNotEmpty() }?.average(),
                    maxCadence = s?.maxCadence?.let { it.toDouble() * cadMult } ?: scaledPoints.mapNotNull { it.cadence }.maxOrNull()?.toDouble(),
                    avgPowerW = s?.avgPower?.toDouble() ?: scaledPoints.mapNotNull { it.powerW }.takeIf { it.isNotEmpty() }?.average(),
                    maxPowerW = s?.maxPower?.toDouble() ?: scaledPoints.mapNotNull { it.powerW }.maxOrNull()?.toDouble(),
                    normPowerW = s?.normalizedPower?.toDouble(),
                    aerobicTrainingEffect = s?.totalTrainingEffect?.toDouble(),
                    anaerobicTrainingEffect = s?.totalAnaerobicTrainingEffect?.toDouble(),
                    avgStrideLengthCm = s?.avgStepLength?.let { it.toDouble() / 10.0 },
                    avgVerticalOscillationCm = s?.avgVerticalOscillation?.let { it.toDouble() / 10.0 },
                    avgGroundContactTimeMs = s?.avgStanceTime?.toDouble(),
                    avgVerticalRatioPct = s?.avgVerticalRatio?.toDouble(),
                    steps = if (isFootSport(mappedSport)) {
                        s?.totalStrides?.let { (it * 2L).coerceIn(0L, Int.MAX_VALUE.toLong()).toInt() }
                    } else null,
                    strengthSets = sessStrength,
                    totalReps = s?.totalReps?.toInt()
                        ?: sessStrength.filter { it.isActive }
                            .fold(0L) { acc, st -> acc + (st.reps ?: 0).coerceAtLeast(0).toLong() }
                            .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
                            .takeIf { it > 0 },
                    totalStrokes = s?.totalStrokes?.toInt(),
                    avgSwolf = s?.avgSwolf,
                    poolLengthM = s?.poolLength?.toDouble().finiteOrNull(),
                    hrZoneTimesS = FitHrZones.forSession(s, rawSessions.size, rawZones),
                )
            }

            val parsedSessions = if (rawSessions.size <= 1) {
                listOfNotNull(buildParsedFit(rawSessions.firstOrNull(), rawPoints, rawLaps, strengthSets))
            } else {
                // Audit H-12: lineární přiřazení bodů/kol/sérií do nepřekrývajících se oken (eliminace O(S×P) amplifikace).
                val sorted = rawSessions.sortedBy { it.startTime?.date?.time ?: 0L }
                rawLaps.sortBy { it.second.startMs }
                var ptCursor = 0
                var lapCursor = 0
                val usedSets = BooleanArray(strengthSets.size)
                sorted.mapIndexedNotNull { idx, s ->
                    val sStart = s.startTime?.date?.time ?: return@mapIndexedNotNull null
                    val nextStart = sorted.getOrNull(idx + 1)?.startTime?.date?.time
                    val sEnd = s.timestamp?.date?.time
                        ?: (sStart + ((s.totalElapsedTime ?: s.totalTimerTime)?.toDouble().finiteOrNull()?.let { (it * 1000).toLong() } ?: 0L))
                    val upperBound = if (nextStart != null && nextStart > sStart) minOf(sEnd, nextStart - 1) else sEnd
                    while (ptCursor < rawPoints.size && rawPoints[ptCursor].first.tMs < sStart) ptCursor++
                    val pts = ArrayList<Pair<TrackPoint, Double?>>()
                    while (ptCursor < rawPoints.size && rawPoints[ptCursor].first.tMs <= upperBound) {
                        pts += rawPoints[ptCursor++]
                    }
                    while (lapCursor < rawLaps.size && rawLaps[lapCursor].second.startMs < sStart - 1000) lapCursor++
                    val lps = ArrayList<Pair<LapMesg, ParsedLap>>()
                    while (lapCursor < rawLaps.size && rawLaps[lapCursor].second.startMs <= upperBound) {
                        lps += rawLaps[lapCursor++]
                    }
                    val strs = ArrayList<StrengthSet>()
                    for (si in strengthSets.indices) {
                        if (usedSets[si]) continue
                        val t = strengthSets[si].startUtcMs
                        if (t != null && t in sStart..upperBound) {
                            usedSets[si] = true
                            strs += strengthSets[si]
                        }
                    }
                    buildParsedFit(s, pts, lps, strs)
                }
            }
            val primary = parsedSessions.firstOrNull() ?: return FitResult.Invalid(tr("Chybí čas začátku", "The start time is missing"))
            FitResult.Ok(parsed = primary, sessions = parsedSessions)
        } catch (_: OutOfMemoryError) {
            FitResult.Invalid(tr("Soubor je příliš velký", "The file is too large"))
        } catch (e: FitLimitExceededException) {
            FitResult.Invalid(e.message ?: tr("Příliš mnoho záznamů", "Too many records"))
        } catch (e: FitRuntimeException) {
            FitResult.Invalid(tr("Chyba dekódování FIT: ${e.message}", "FIT decoding error: ${e.message}"))
        } catch (e: RuntimeException) {
            FitResult.Invalid(tr("Neočekávaná chyba parseru: ${e.javaClass.simpleName}", "Unexpected parser error: ${e.javaClass.simpleName}"))
        }
    }

    /**
     * Lehký průchod hlavičkou a `SessionMesg` bez načítání bodů trasy, kol ani sérií (R3-2).
     */
    fun parseSessionIndex(bytes: ByteArray): List<FitSessionIndex> {
        if (bytes.isEmpty() || bytes.size > MAX_BYTES) return emptyList()
        return try {
            val probe = Decode()
            if (!probe.isFileFit(ByteArrayInputStream(bytes))) return emptyList()
            if (!Decode().checkFileIntegrity(ByteArrayInputStream(bytes))) return emptyList()
            val sessions = ArrayList<FitSessionIndex>(2)
            val decode = Decode()
            val broadcaster = MesgBroadcaster(decode)
            broadcaster.addListener(com.garmin.fit.SessionMesgListener { m: SessionMesg ->
                if (sessions.size >= MAX_SESSIONS) throw FitLimitExceededException(tr("Příliš mnoho relací", "Too many sessions"))
                val startMs = m.startTime?.date?.time ?: return@SessionMesgListener
                val sport = m.sport?.let { mapSport(it, m.subSport) } ?: Sport.OTHER
                sessions += FitSessionIndex(sport = sport, startMs = startMs)
            })
            broadcaster.run(ByteArrayInputStream(bytes))
            sessions.sortBy { it.startMs }
            sessions
        } catch (_: FitLimitExceededException) {
            emptyList()
        } catch (_: FitRuntimeException) {
            emptyList()
        } catch (_: RuntimeException) {
            emptyList()
        }
    }

    /**
     * Sport pro přehledy. Jóga, dechová cvičení, eliptický trenažér apod. nejsou silový trénink a veslování není
     * plavání: stejně jako v cestě přes Garmin Connect (typeKey) spadají do „Ostatní“ (F-12).
     */
    internal fun mapSport(s: com.garmin.fit.Sport, sub: com.garmin.fit.SubSport? = null): Sport = when {
        sub in NOT_STRENGTH -> Sport.OTHER
        else -> mapSport(s)
    }

    private val NOT_STRENGTH = setOf(
        com.garmin.fit.SubSport.YOGA, com.garmin.fit.SubSport.PILATES, com.garmin.fit.SubSport.BREATHING,
        com.garmin.fit.SubSport.FLEXIBILITY_TRAINING, com.garmin.fit.SubSport.ELLIPTICAL,
        com.garmin.fit.SubSport.STAIR_CLIMBING, com.garmin.fit.SubSport.INDOOR_ROWING,
    )

    private fun mapSport(s: com.garmin.fit.Sport): Sport = when (s) {
        com.garmin.fit.Sport.RUNNING -> Sport.RUNNING
        com.garmin.fit.Sport.CYCLING, com.garmin.fit.Sport.E_BIKING -> Sport.CYCLING
        com.garmin.fit.Sport.WALKING -> Sport.WALKING
        com.garmin.fit.Sport.HIKING, com.garmin.fit.Sport.MOUNTAINEERING -> Sport.HIKING
        com.garmin.fit.Sport.SWIMMING -> Sport.SWIMMING
        com.garmin.fit.Sport.TRAINING, com.garmin.fit.Sport.FITNESS_EQUIPMENT, com.garmin.fit.Sport.HIIT -> Sport.STRENGTH
        else -> Sport.OTHER
    }
}
