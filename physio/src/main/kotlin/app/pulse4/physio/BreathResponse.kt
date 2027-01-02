package app.pulse4.physio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/** Úder na časové ose měření. [lostBefore] = kolik úderů před ním nedorazilo. */
data class Beat(val atMs: Double, val rrMs: Double, val lostBefore: Int)

/** Jak srdce odpovídalo na dech v jednom úseku. */
data class BreathResponse(
    /** O kolik tepů za minutu se tep s každým dechem zvedne a klesne (rozkmit vlny v tempu dechu). */
    val swingBpm: Double,
    /** Jaká část kolísání tepu patří dechu, 0..1. */
    val follow: Double,
    /** Ve kterém tempu se tep opravdu vlnil; když nesedí s vedením, člověk dýchal jinak. */
    val measuredRate: Double,
)

/** Klidové ukazatele úseku bez ohledu na tempo dechu. */
data class BeatStats(val meanBpm: Double, val rmssdMs: Double, val artifactRatio: Double)

/**
 * Skládá údery na časovou osu. Hodinky občas pár úderů vynechají (i čtyři po sobě): po mezeře se čas dorovná podle
 * příchodu zprávy, v mezích daných počtem chybějících úderů, aby se vlna tepu proti dechu neposunula.
 */
internal class BeatTimeline {
    private val continuity = RrContinuityTracker()
    private var lastArrivalMs = 0.0
    private var unusable = 0
    private val _beats = ArrayList<Beat>()
    val beats: List<Beat> get() = _beats

    fun add(m: HeartRateMeasurement, nowMs: Long) {
        val arrival = (m.receivedAtMs ?: nowMs).toDouble()
        val lost = continuity.lostBefore(m, nowMs)
        if (m.sensorContact == SensorContact.NOT_DETECTED) {
            unusable += lost + m.rrIntervalsMs.size
            return
        }
        var missing = lost + unusable
        m.rrIntervalsMs.filter { it.isFinite() && it > 0 }.forEachIndexed { i, rr ->
            val last = _beats.lastOrNull()
            val at = when {
                last == null -> arrival - m.rrIntervalsMs.drop(i + 1).sum()
                missing == 0 -> last.atMs + rr
                else -> last.atMs + (arrival - lastArrivalMs - m.rrIntervalsMs.drop(i + 1).sum())
                    .coerceIn(rr * (missing + 1 - GAP_SLACK), rr * (missing + 1 + GAP_SLACK))
            }
            _beats += Beat(at, rr, missing)
            missing = 0
            unusable = 0
        }
        if (m.rrIntervalsMs.isNotEmpty()) lastArrivalMs = arrival
    }

    private companion object {
        const val GAP_SLACK = 0.5
    }
}

/**
 * Hledá v tepu vlnu v tempu dechu. Vlna se prokládá metodou nejmenších čtverců přímo body „čas úderu, tep“, takže
 * nevadí, když údery chybí: žádné se nedopočítávají. Nejvyšší minus nejnižší tep by naopak chybějící úder na vrcholu
 * zkreslil. Posun vlny proti vedení se nehodnotí, protože údery z hodinek přicházejí s neznámým zpožděním.
 */
object BreathAnalyzer {
    /** Méně času pokrytého platnými údery než tolik = z úseku se nic netvrdí. */
    private const val MIN_COVERAGE = 0.7
    private const val MIN_BEATS = 12
    private const val MS_PER_MINUTE = 60_000.0
    private const val SCAN_FROM = 3.0
    private const val SCAN_STEPS = 90
    private const val SCAN_STEP = 0.1
    private val filter = RrArtifactFilter()

    private class Window(val beats: List<Beat>, val valid: BooleanArray)

    private fun window(beats: List<Beat>, fromMs: Double, toMs: Double): Window? {
        // Od konce, aby dlouhé cvičení neprocházelo při každém úderu celý záznam.
        var first = beats.size
        while (first > 0 && beats[first - 1].atMs - beats[first - 1].rrMs >= fromMs) first--
        val part = beats.subList(first, beats.size).filter { it.atMs <= toMs }
        if (part.size < MIN_BEATS) return null
        val valid = filter.classify(part.map { it.rrMs }, breaks(part))
        val covered = part.indices.sumOf { if (valid[it]) part[it].rrMs else 0.0 }
        return Window(part, valid).takeIf { covered >= MIN_COVERAGE * (toMs - fromMs) }
    }

    private fun breaks(beats: List<Beat>): Set<Int> = beats.indices.filterTo(HashSet()) { beats[it].lostBefore > 0 }

    fun stats(beats: List<Beat>, fromMs: Double, toMs: Double): BeatStats? {
        val part = window(beats, fromMs, toMs)?.beats ?: return null
        return HrvCalculator.compute(part.map { it.rrMs }, filter, breaks(part), part.sumOf { it.lostBefore })
            ?.let { BeatStats(it.meanHrBpm, it.rmssdMs, it.artifactRatio) }
    }

    /** Platné údery úseku jako body křivky tepu. */
    fun curve(beats: List<Beat>, fromMs: Double, toMs: Double): List<Pair<Double, Double>> =
        window(beats, fromMs, toMs)?.let(::points).orEmpty()

    private fun points(w: Window) = w.beats.indices.filter { w.valid[it] }.map { i ->
        val b = w.beats[i]
        // Tep z intervalu patří doprostřed intervalu, ne na jeho konec.
        b.atMs - b.rrMs / 2 to MS_PER_MINUTE / b.rrMs
    }

    /** [scan] = ověřit i to, jestli se tep vlnil opravdu v tempu [rate]; naživo to není potřeba. */
    fun response(beats: List<Beat>, fromMs: Double, toMs: Double, rate: Double, scan: Boolean = true): BreathResponse? {
        val points = window(beats, fromMs, toMs)?.let(::points) ?: return null
        val trend = fit(points, null).residual
        val wave = fit(points, rate)
        val measured = if (!scan) rate else (0..SCAN_STEPS).map { SCAN_FROM + it * SCAN_STEP }.minBy { fit(points, it).residual }
        val follow = if (trend > 0) (1 - wave.residual / trend).coerceIn(0.0, 1.0) else 0.0
        return BreathResponse(2 * wave.amplitude, follow, measured)
    }

    /** Vedení sledovala aspoň přibližně: tep se vlnil v jeho tempu, ne v jiném. */
    fun followed(r: BreathResponse, rate: Double): Boolean =
        r.follow >= MIN_FOLLOW && abs(r.measuredRate - rate) <= rate * RATE_TOLERANCE

    /** Vlastní opatrné meze: pod nimi se vlna v tempu dechu neodliší od běžného kolísání tepu. */
    private const val MIN_FOLLOW = 0.15
    private const val RATE_TOLERANCE = 0.12

    private class Fit(val amplitude: Double, val residual: Double)

    /** Přímka a k ní (s [rate]) vlna v daném tempu. */
    private fun fit(points: List<Pair<Double, Double>>, rate: Double?): Fit {
        val mid = (points.first().first + points.last().first) / 2
        val span = (points.last().first - points.first().first).coerceAtLeast(1.0)
        val rows = points.map { (t, _) ->
            val x = doubleArrayOf(1.0, (t - mid) / span)
            val phase = 2 * PI * (t - mid) * (rate ?: return@map x) / MS_PER_MINUTE
            x + doubleArrayOf(sin(phase), cos(phase))
        }
        val c = solve(rows, points.map { it.second })
        var residual = 0.0
        rows.forEachIndexed { i, x ->
            val e = points[i].second - x.indices.sumOf { x[it] * c[it] }
            residual += e * e
        }
        val (sine, cosine) = if (rate == null) listOf(0.0, 0.0) else c.takeLast(2)
        return Fit(sqrt(sine * sine + cosine * cosine), residual)
    }

    /** Normální rovnice, Gaussova eliminace s výběrem hlavního prvku. */
    private fun solve(rows: List<DoubleArray>, y: List<Double>): DoubleArray {
        val n = rows.first().size
        val a = Array(n) { r -> DoubleArray(n + 1) { c -> rows.indices.sumOf { k -> rows[k][r] * (if (c < n) rows[k][c] else y[k]) } } }
        for (p in 0 until n) {
            val best = (p until n).maxBy { abs(a[it][p]) }
            a[p] = a[best].also { a[best] = a[p] }
            if (abs(a[p][p]) < SINGULAR) continue
            for (r in 0 until n) if (r != p) {
                val k = a[r][p] / a[p][p]
                for (c in p..n) a[r][c] -= k * a[p][c]
            }
        }
        return DoubleArray(n) { if (abs(a[it][it]) < SINGULAR) 0.0 else a[it][n] / a[it][it] }
    }

    private const val SINGULAR = 1e-9
}
