package app.pulse4.sharing

import app.pulse4.analytics.Downsample
import app.pulse4.analytics.Geo
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityDuration
import app.pulse4.domain.TimeRules
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.durationS
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Random
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlinx.serialization.Serializable

/**
 * Zóna soukromí (typicky domov): žádná souřadnice uvnitř skryté oblasti neopustí telefon.
 *
 * Skrytá oblast není kruh se středem přesně v zadaném místě: kdyby byla, stačily by tři sdílené trasy a příjemce by
 * střed (domov) dopočítal z bodů, kde trasy začínají. Každá zóna proto má tajný náhodný posun středu a zvětšení
 * poloměru, zvolené jednou ([cloaked]); zadané místo vždy zůstává hluboko uvnitř. Zóna tedy skrývá oblast, ne bod.
 */
@Serializable
data class PrivacyZone(
    val lat: Double,
    val lon: Double,
    val radiusM: Double,
    /** Tajný posun středu skryté oblasti v metrech na sever a na východ. Neopouští telefon. */
    val shiftNorthM: Double? = null,
    val shiftEastM: Double? = null,
    /** Tajné zvětšení poloměru skryté oblasti. Neopouští telefon. */
    val radiusScale: Double? = null,
) {
    val isCloaked: Boolean get() = shiftNorthM != null && shiftEastM != null && radiusScale != null

    fun contains(lat: Double, lon: Double): Boolean {
        // Neplatné (NaN/Infinity) souřadnice bodu raději odfiltrujeme (fail-closed; Audit M-13).
        if (!lat.isFinite() || !lon.isFinite()) return true
        if (!this.lat.isFinite() || !this.lon.isFinite() || !radiusM.isFinite() || radiusM <= 0.0) return false
        val dist = Geo.haversineM(hiddenLat, hiddenLon, lat, lon)
        return !dist.isFinite() || dist <= hiddenRadiusM
    }

    // Uložené hodnoty se před použitím omezí, aby zadané místo zůstalo uvnitř skryté oblasti za všech okolností.
    private val scale: Double get() = radiusScale?.takeIf { it.isFinite() }?.coerceIn(MIN_SCALE, MAX_SCALE) ?: 1.0
    private val shift: Pair<Double, Double>
        get() {
            val north = shiftNorthM?.takeIf { it.isFinite() } ?: 0.0
            val east = shiftEastM?.takeIf { it.isFinite() } ?: 0.0
            val length = hypot(north, east)
            val limit = if (radiusScale == null) 0.0 else MAX_SHIFT * radiusM
            return if (length <= limit || length == 0.0) north to east else (north * limit / length) to (east * limit / length)
        }
    private val hiddenRadiusM: Double get() = radiusM * scale
    private val hiddenLat: Double get() = lat + shift.first / METERS_PER_DEGREE
    private val hiddenLon: Double
        get() {
            val perDegree = METERS_PER_DEGREE * cos(Math.toRadians(lat))
            return if (perDegree > 1.0) lon + shift.second / perDegree else lon
        }

    /** Zóna s tajným posunem a zvětšením; už zvolené hodnoty se nemění (jinak by se z opakovaných tras zprůměrovaly). */
    fun cloaked(random: Random = SecureRandom()): PrivacyZone {
        if (isCloaked) return this
        val distance = radiusM * (MIN_SHIFT + (MAX_SHIFT - MIN_SHIFT) * random.nextDouble())
        val bearing = 2 * Math.PI * random.nextDouble()
        return copy(
            shiftNorthM = distance * cos(bearing),
            shiftEastM = distance * sin(bearing),
            radiusScale = MIN_SCALE + (MAX_SCALE - MIN_SCALE) * random.nextDouble(),
        )
    }

    companion object {
        private const val METERS_PER_DEGREE = 111_320.0

        // Posun 0,3–0,6 poloměru a zvětšení 1,2–1,6: zadané místo je vždy aspoň 0,6 poloměru od hranice.
        private const val MIN_SHIFT = 0.3
        private const val MAX_SHIFT = 0.6
        private const val MIN_SCALE = 1.2
        private const val MAX_SCALE = 1.6

        /** Doplní tajný posun zónám, které ho ještě nemají (zóny z dřívějších verzí, zóny právě zadané v nastavení). */
        fun cloakAll(zones: List<PrivacyZone>, random: Random = SecureRandom()): List<PrivacyZone> =
            if (zones.all { it.isCloaked }) zones else zones.map { it.cloaked(random) }
    }
}

data class LapIn(val startTMs: Long, val endTMs: Long, val distanceM: Double?, val startLat: Double?, val startLon: Double?)

@Serializable
data class LapOut(val startTMs: Long, val endTMs: Long, val distanceM: Double?, val startLat: Double?, val startLon: Double?)

@Serializable
data class RoutePoint(val lat: Double, val lon: Double)

@Serializable
data class ChartSeries(val name: String, val points: List<Pair<Long, Double>>)

@Serializable
data class AttachmentRef(val name: String, val sha256: String, val length: Long)

/** Nový, sanitizovaný objekt aktivity; nikdy kopie původní aktivity. */
@Serializable
data class ActivityProjection(
    val activityId: String,
    val sport: String,
    val localDate: String,
    /** Přesný čas jen s `ACT_EXACT_TIME`, jinak `null`. */
    val startUtcMs: Long? = null,
    /** Obojí je délka aktivity: starší verze ukazují [movingTimeS], tahle [durationS]. */
    val totalTimeS: Double? = null,
    val movingTimeS: Double? = null,
    val distanceM: Double? = null,
    val ascentM: Double? = null,
    val avgHeartRate: Int? = null,
    val charts: List<ChartSeries>? = null,
    val route: List<RoutePoint>? = null,
    val laps: List<LapOut>? = null,
    val attachments: List<AttachmentRef>? = null,
    val aerobicTrainingEffect: Double? = null,
    val anaerobicTrainingEffect: Double? = null,
    val trainingEffectLabel: String? = null,
    /** Nejlepší úseky a GAP spočítané vlastníkem; starší verze je neposílají (`null`) a neznámá pole ignorují. */
    val bestEfforts: List<SharedBestEffort>? = null,
    val gapPaceSPerKm: Double? = null,
    val gapFromDevice: Boolean? = null,
    /** `true`, když vlastník vzdálenost jen dopočítal; starší verze ji ukážou bez označení. */
    val distanceEstimated: Boolean? = null,
    /** Důvod, proč se něco z požadovaného neodeslalo (zobrazí se v náhledu). */
    val omitted: List<String> = emptyList(),
) {
    val durationS: Double? get() = ActivityDuration.of(activityId, totalTimeS, movingTimeS)
}

object ActivityProjector {
    fun project(
        grant: ShareGrant,
        activity: Activity,
        track: List<TrackPoint>,
        laps: List<LapIn>,
        zones: List<PrivacyZone>,
        originalFit: AttachmentRef? = null,
        chartBuckets: Int = 80,
    ): ActivityProjection? {
        if (!grant.active || !grant.allowsProvider(activity.provider)) return null
        val date = TimeRules.localDate(activity.startUtcMs, activity.zoneId)
        if (!grant.scope.covers(date)) return null
        val omitted = mutableListOf<String>()

        val wantsSummary = grant.allows(Field.ACT_SUMMARY)
        val wantsCharts = grant.allows(Field.ACT_CHARTS)
        val wantsRoute = grant.allows(Field.ACT_ROUTE) || grant.allows(Field.ACT_FULL_RECORD)
        val wantsFull = grant.allows(Field.ACT_FULL_RECORD)
        if (!(wantsSummary || wantsCharts || wantsRoute)) return null

        var attachments: List<AttachmentRef>? = null
        if (wantsFull) {
            // Původní FIT nelze sanitizovat; při zónách soukromí se nepřikládá vůbec.
            if (zones.isNotEmpty()) omitted += "Původní FIT soubor se nepřikládá, protože je nastavena zóna soukromí."
            else if (originalFit != null) {
                // Audit 2026-12 (8): the FIT holds absolute timestamps, so it also needs the exact-time permission.
                // The note is added only when a file is really withheld: without one, the full record sends exactly
                // what the route does (FieldCatalogue.withoutProducer) and must not change the shared content.
                if (!grant.allows(Field.ACT_EXACT_TIME)) {
                    omitted += "Původní FIT soubor se nepřikládá, protože sdílení nezahrnuje přesný čas."
                } else {
                    val safeName = originalFit.name
                        .substringAfterLast('/')
                        .substringAfterLast('\\')
                        .replace("..", "_")
                        .take(128)
                        .ifBlank { "attachment.fit" }
                    attachments = listOf(originalFit.copy(name = safeName))
                }
            }
        }

        val exactTime = grant.allows(Field.ACT_EXACT_TIME)
        val route = if (wantsRoute) sanitizedRoute(track, zones, salt = activity.id) else null
        // Rozdíl mezi celkovou vzdáleností a délkou viditelné trasy by prozradil, jak dlouhý úsek zóna skryla.
        val zoneHidRoute = wantsRoute && track.any { p -> p.lat != null && p.lon != null && zones.any { it.contains(p.lat!!, p.lon!!) } }
        val outLaps = if (wantsRoute) laps.map { sanitizeLap(it, zones, exactTime, activity.startUtcMs, zoneHidRoute) } else null
        val charts = if (wantsCharts) charts(track, chartBuckets) else null
        val insights = ActivityShareInsights.of(activity, track, wantsSummary)

        return ActivityProjection(
            activityId = activity.id,
            sport = activity.sport.name,
            localDate = date.toString(),
            startUtcMs = if (exactTime) activity.startUtcMs else null,
            totalTimeS = activity.durationS.takeIf { wantsSummary },
            movingTimeS = activity.durationS.takeIf { wantsSummary },
            distanceM = activity.distanceM.takeIf { wantsSummary }?.let { if (zoneHidRoute) roundedDistance(it) else it },
            ascentM = activity.ascentM.takeIf { wantsSummary },
            avgHeartRate = activity.avgHeartRate.takeIf { wantsSummary },
            charts = charts,
            route = route,
            laps = outLaps,
            attachments = attachments,
            aerobicTrainingEffect = activity.aerobicTrainingEffect.takeIf { wantsSummary },
            anaerobicTrainingEffect = activity.anaerobicTrainingEffect.takeIf { wantsSummary },
            trainingEffectLabel = activity.trainingEffectLabel.takeIf { wantsSummary },
            bestEfforts = ActivityShareInsights.efforts(insights),
            gapPaceSPerKm = insights.gapPaceSPerKm,
            gapFromDevice = insights.gapFromDevice.takeIf { insights.gapPaceSPerKm != null },
            distanceEstimated = true.takeIf { wantsSummary && activity.distanceFrom != null },
            omitted = omitted,
        )
    }

    /**
     * Trasa bez bodů ve skrytých oblastech. Viditelný úsek navíc nezačíná ani nekončí přesně na hranici zóny: u každého
     * konce, který na skrytý úsek navazuje, se odřízne dalších 50–150 m. Délka odřezu je pro danou aktivitu a zóny
     * vždy stejná ([salt] = id aktivity), takže se opakovaným odesláním nemění a nejde zprůměrovat.
     */
    fun sanitizedRoute(track: List<TrackPoint>, zones: List<PrivacyZone>, maxPoints: Int = 120, salt: String = ""): List<RoutePoint> {
        val segments = ArrayList<MutableList<RoutePoint>>()
        val hiddenBefore = ArrayList<Boolean>()
        var afterHidden = false
        var open: MutableList<RoutePoint>? = null
        for (p in track) {
            val la = p.lat
            val lo = p.lon
            if (la == null || lo == null) continue
            if (zones.any { it.contains(la, lo) }) {
                afterHidden = true
                open = null
            } else {
                val segment = open ?: ArrayList<RoutePoint>().also {
                    segments += it
                    hiddenBefore += afterHidden
                    open = it
                }
                segment += RoutePoint(la, lo)
            }
        }
        val endsHidden = open == null && segments.isNotEmpty()
        val filtered = segments.flatMapIndexed { i, segment ->
            val hiddenAfter = i < segments.lastIndex || endsHidden
            val fromStart = if (hiddenBefore[i]) trimM(zones, salt, i, "start") else 0.0
            val fromEnd = if (hiddenAfter) trimM(zones, salt, i, "end") else 0.0
            trimmed(segment, fromStart, fromEnd)
        }
        if (filtered.size <= maxPoints) return filtered
        val step = filtered.size.toDouble() / maxPoints
        return (0 until maxPoints).map { i -> filtered[(i * step).toInt()] } + filtered.last()
    }

    /** Úsek bez prvních [fromStartM] a posledních [fromEndM] metrů (měřeno po trase); kratší úsek zmizí celý. */
    private fun trimmed(segment: List<RoutePoint>, fromStartM: Double, fromEndM: Double): List<RoutePoint> {
        if (fromStartM <= 0.0 && fromEndM <= 0.0) return segment
        val along = DoubleArray(segment.size)
        for (i in 1 until segment.size) {
            along[i] = along[i - 1] + Geo.haversineM(segment[i - 1].lat, segment[i - 1].lon, segment[i].lat, segment[i].lon)
        }
        val total = along.lastOrNull() ?: 0.0
        return segment.filterIndexed { i, _ ->
            (fromStartM <= 0.0 || along[i] >= fromStartM) && (fromEndM <= 0.0 || total - along[i] >= fromEndM)
        }
    }

    /** 50–150 m, odvozeno z tajných hodnot zón a z aktivity: pro příjemce náhodné, pro stejný vstup vždy stejné. */
    private fun trimM(zones: List<PrivacyZone>, salt: String, segment: Int, side: String): Double {
        val digest = MessageDigest.getInstance("SHA-256").digest("$zones|$salt|$segment|$side".toByteArray())
        var bits = 0L
        for (i in 0 until TRIM_HASH_BYTES) bits = (bits shl Byte.SIZE_BITS) or (digest[i].toLong() and BYTE_MASK)
        val fraction = bits.toDouble() / (1L shl (TRIM_HASH_BYTES * Byte.SIZE_BITS)).toDouble()
        return MIN_TRIM_M + (MAX_TRIM_M - MIN_TRIM_M) * fraction
    }

    private fun roundedDistance(distanceM: Double): Double =
        if (distanceM.isFinite()) (distanceM / DISTANCE_STEP_M).roundToLong() * DISTANCE_STEP_M else distanceM

    private const val MIN_TRIM_M = 50.0
    private const val MAX_TRIM_M = 150.0
    private const val TRIM_HASH_BYTES = 6
    private const val BYTE_MASK = 0xFFL
    private const val DISTANCE_STEP_M = 100.0

    private fun sanitizeLap(l: LapIn, zones: List<PrivacyZone>, exactTime: Boolean, activityStartMs: Long, zoneHidRoute: Boolean): LapOut {
        // Audit 2026-12-22 (9, finding 21): the route is trimmed by up to MAX_TRIM_M around a zone and its distance is
        // rounded when a zone hid part of it. Laps get the same: a lap start that close to a zone loses its position,
        // and lap distances are rounded, so that their sum does not give away what the zone hid.
        val nearZone = l.startLat != null && l.startLon != null &&
            zones.any { z -> z.contains(l.startLat, l.startLon) || (zoneHidRoute && z.copy(radiusM = z.radiusM + MAX_TRIM_M).contains(l.startLat, l.startLon)) }
        // Bez práva ACT_EXACT_TIME musí být časy kol relativní k začátku aktivity (Audit H-15).
        val startT = if (exactTime) l.startTMs else (l.startTMs - activityStartMs).coerceAtLeast(0L)
        val endT = if (exactTime) l.endTMs else (l.endTMs - activityStartMs).coerceAtLeast(startT)
        val distance = l.distanceM?.let { if (zoneHidRoute) roundedDistance(it) else it }
        return LapOut(startT, endT, distance, if (nearZone) null else l.startLat, if (nearZone) null else l.startLon)
    }

    /** Grafy nenesou souřadnice; čas je relativní k začátku, takže neprozrazuje přesný okamžik. */
    private fun charts(track: List<TrackPoint>, buckets: Int): List<ChartSeries> {
        if (track.isEmpty()) return emptyList()
        val t0 = track.first().tMs
        fun series(name: String, sel: (TrackPoint) -> Double?): ChartSeries? {
            val pts = Downsample.minMax(track.map { (it.tMs - t0) to sel(it) }, buckets)
            return if (pts.isEmpty()) null else ChartSeries(name, pts)
        }
        return listOfNotNull(
            series("heartRate") { it.heartRate?.toDouble() },
            series("speed") { it.speedMps },
            series("elevation") { it.elevationM },
            series("cadence") { it.cadence?.toDouble() },
            series("power") { it.powerW?.toDouble() },
            series("strideLength") { it.strideLengthM },
            series("verticalOscillation") { it.verticalOscillationCm },
            series("groundContactTime") { it.groundContactTimeMs },
            series("verticalRatio") { it.verticalRatioPct },
            series("stamina") { it.staminaPct },
            series("performanceCondition") { it.performanceCondition?.toDouble() },
        )
    }
}
