package app.pulse4.physio

import app.pulse4.domain.Quality
import kotlin.math.roundToInt

enum class HrRecoveryPhase { WAITING_FOR_SIGNAL, EFFORT, RECOVERING, FINISHED }

enum class HrRecoveryRejectReason { NO_SIGNAL, SIGNAL_LOST, DISCONNECTED, CANCELLED, TOO_EASY, NO_DROP, NO_EFFORT }

sealed interface HrRecoveryOutcome {
    data class Accepted(val recovery: HrRecovery) : HrRecoveryOutcome
    data class Rejected(val reason: HrRecoveryRejectReason) : HrRecoveryOutcome
}

data class HrRecoverySnapshot(
    val phase: HrRecoveryPhase,
    val bpm: Int?,
    val peakBpm: Int?,
    /** Tep na konci zátěže a doba od něj; jen při odpočinku. */
    val startBpm: Int? = null,
    val sinceStopMs: Long = 0,
    /** Konec zátěže se dá ohlásit tlačítkem: je z čeho určit tep před ním. */
    val canMarkStop: Boolean = false,
    /** Tep po zastavení zase vystoupal, čeká se na další konec. */
    val resumed: Boolean = false,
    val silent: Boolean = false,
    val curve: List<Int?> = emptyList(),
    val outcome: HrRecoveryOutcome? = null,
)

/**
 * Měření poklesu tepu po libovolné zátěži, bez spuštěné aktivity. Tep se sleduje od připojení; konec zátěže ohlásí
 * uživatel tlačítkem, nebo se pozná sám z toho, že tep začal klesat (telefon může být v kapse). Zpětně se za konec
 * bere poslední chvíle, kdy byl tep ještě u vrcholu, takže pozdní rozpoznání výsledek nezkreslí.
 *
 * Vydrží-li člověk v klidu jen minutu, platí pokles za minutu a dvouminutový chybí.
 */
@Suppress("ReturnCount", "TooManyFunctions") // stavový automat: každá událost měření je jedna krátká funkce
class HrRecoverySession : HrSession<HrRecoverySnapshot> {
    override val signal = SignalWatch(MorningHrvConfig(noRrTimeoutMs = Long.MAX_VALUE, noRrWarningMs = Long.MAX_VALUE))
    private var phase = HrRecoveryPhase.WAITING_FOR_SIGNAL
    private val samples = ArrayList<Pair<Long, Int>>()
    private val timeline = HrTimeline(samples)
    /** Vyhlazený tep od začátku zátěže: z něj se hledá vrchol a jeho konec. */
    private val smooth = ArrayList<Pair<Long, Int>>()
    private var startedMs = 0L
    private var stopMs = 0L
    private var lowestSinceStop = Int.MAX_VALUE
    private var resumed = false
    private var outcome: HrRecoveryOutcome? = null

    override val finished: Boolean get() = phase == HrRecoveryPhase.FINISHED

    override fun start(nowMs: Long) { startedMs = nowMs }

    override fun onMeasurement(m: HeartRateMeasurement, nowMs: Long) {
        if (finished || !signal.onMessage(m, nowMs)) return
        if (m.bpm !in HrTimeline.PLAUSIBLE_BPM || m.sensorContact == SensorContact.NOT_DETECTED) return
        if (phase == HrRecoveryPhase.WAITING_FOR_SIGNAL) phase = HrRecoveryPhase.EFFORT
        // Hodiny telefonu se mohou posunout zpět; řada musí zůstat setříděná.
        samples += maxOf(nowMs, samples.lastOrNull()?.first ?: nowMs) to m.bpm
        val now = timeline.between(nowMs - SMOOTH_MS, nowMs)?.roundToInt() ?: return
        smooth += nowMs to now
        when (phase) {
            HrRecoveryPhase.EFFORT -> detectStop(now)
            HrRecoveryPhase.RECOVERING -> detectResume(now, nowMs)
            else -> Unit
        }
        tick(nowMs)
    }

    private fun detectStop(bpm: Int) {
        val nowMs = smooth.last().first
        val from = smooth.indexOfFirst { it.first >= nowMs - PEAK_WINDOW_MS }
        val recent = smooth.subList(from, smooth.size)
        val peak = recent.maxOf { it.second }
        // Dlouhý plynulý pokles: vyšší tep je ještě před oknem a jeho začátek není vrchol.
        if (smooth.subList(0, from).any { it.first >= nowMs - PEAK_WINDOW_MS - BEFORE_WINDOW_MS && it.second > peak + NEAR_PEAK_BPM }) return
        val risen = peak - smooth.minOf { it.second } >= RISE_BPM || peak >= CLEAR_EFFORT_BPM
        if (peak < ActivityRecovery.MIN_START_BPM || !risen || peak - bpm < FALL_BPM) return
        val top = recent.last { it.second >= peak - NEAR_PEAK_BPM }.first
        // Vyhlazení tep opožďuje o polovinu okna. Bez tepu před vrcholem je vidět jen konec poklesu a výsledek by vyšel menší.
        if (top - SMOOTH_MS / 2 - samples.first().first >= BEFORE_STOP_MS) recover(top - SMOOTH_MS / 2)
    }

    private fun detectResume(bpm: Int, nowMs: Long) {
        lowestSinceStop = minOf(lowestSinceStop, bpm)
        if (bpm - lowestSinceStop < RESUME_BPM) return
        if (nowMs - stopMs >= ENOUGH_MS) return evaluate()
        phase = HrRecoveryPhase.EFFORT
        resumed = true
        smooth.removeAll { it.first < nowMs - SMOOTH_MS }
    }

    /** Uživatel ohlásil konec zátěže. */
    fun markStop(nowMs: Long) {
        if (canMarkStop(nowMs)) recover(nowMs)
    }

    private fun canMarkStop(nowMs: Long) = phase == HrRecoveryPhase.EFFORT && samples.isNotEmpty() && nowMs - samples.first().first >= BEFORE_STOP_MS

    private fun recover(atMs: Long) {
        phase = HrRecoveryPhase.RECOVERING
        stopMs = atMs
        lowestSinceStop = Int.MAX_VALUE
        resumed = false
    }

    override fun tick(nowMs: Long) {
        if (finished) return
        if (phase == HrRecoveryPhase.RECOVERING && nowMs - stopMs >= FULL_MS) return evaluate()
        if (phase == HrRecoveryPhase.EFFORT && nowMs - startedMs >= MAX_EFFORT_MS) return reject(HrRecoveryRejectReason.NO_EFFORT)
        when (signal.verdict(nowMs)) {
            null -> Unit
            MorningHrvRejectReason.NO_SIGNAL -> reject(HrRecoveryRejectReason.NO_SIGNAL)
            else -> lose(HrRecoveryRejectReason.SIGNAL_LOST)
        }
    }

    override fun onDisconnected(nowMs: Long) {
        tick(nowMs)
        if (!finished) lose(HrRecoveryRejectReason.DISCONNECTED)
    }

    /** Tep přestal chodit: výsledek za minutu platí, pokud je už naměřený. */
    private fun lose(reason: HrRecoveryRejectReason) {
        val last = samples.lastOrNull()?.first
        if (phase == HrRecoveryPhase.RECOVERING && last != null && last - stopMs >= ENOUGH_MS) evaluate() else reject(reason)
    }

    override fun cancel(nowMs: Long) {
        if (!finished) reject(HrRecoveryRejectReason.CANCELLED)
    }

    private fun evaluate() {
        val start = timeline.atStop(stopMs)?.roundToInt()
        val drop = timeline.drop(stopMs, RecoverySource.TEST.afterS)
        when {
            start == null || drop == null -> return reject(HrRecoveryRejectReason.SIGNAL_LOST)
            start < ActivityRecovery.MIN_START_BPM -> return reject(HrRecoveryRejectReason.TOO_EASY)
            drop <= 0 -> return reject(HrRecoveryRejectReason.NO_DROP)
        }
        val last = samples.last().first
        val twoMinutes = timeline.drop(stopMs, HrRecoveryRecord.CURVE_TO_S).takeIf { last >= stopMs + FULL_MS - 2 * HrTimeline.AROUND_MS }
        val gaps = timeline.longestGapMs(stopMs - HrTimeline.AROUND_MS, stopMs + ENOUGH_MS)
        outcome = HrRecoveryOutcome.Accepted(
            HrRecovery(stopMs, RecoverySource.TEST, start, drop, twoMinutes, curve = curve(), quality = if (gaps > WIDE_GAP_MS) Quality.ESTIMATED else Quality.OK),
        )
        phase = HrRecoveryPhase.FINISHED
    }

    private fun curve(): List<Int?> = (HrRecoveryRecord.CURVE_FROM_S..HrRecoveryRecord.CURVE_TO_S step HrRecoveryRecord.CURVE_STEP_S)
        .map { s -> (stopMs + s * HrTimeline.MS_PER_S).let { timeline.between(it - CURVE_AROUND_MS, it + CURVE_AROUND_MS) }?.roundToInt() }

    private fun reject(reason: HrRecoveryRejectReason) {
        outcome = HrRecoveryOutcome.Rejected(reason)
        phase = HrRecoveryPhase.FINISHED
    }

    override fun snapshot(nowMs: Long): HrRecoverySnapshot {
        val recovering = phase == HrRecoveryPhase.RECOVERING
        return HrRecoverySnapshot(
            phase = phase,
            bpm = smooth.lastOrNull()?.second,
            peakBpm = smooth.maxOfOrNull { it.second },
            startBpm = if (recovering) timeline.atStop(stopMs)?.roundToInt() else null,
            sinceStopMs = if (recovering) (nowMs - stopMs).coerceAtLeast(0) else 0,
            canMarkStop = canMarkStop(nowMs),
            resumed = resumed,
            silent = !finished && signal.isSilent(nowMs),
            curve = if (recovering) curve() else emptyList(),
            outcome = outcome,
        )
    }

    companion object {
        /** Kdy je naměřená celá křivka (dvě minuty a okolí posledního bodu). */
        const val FULL_MS = HrRecoveryRecord.CURVE_TO_S * HrTimeline.MS_PER_S + HrTimeline.AROUND_MS
        /** Kdy už platí pokles za minutu. */
        const val ENOUGH_MS = 60_000L + HrTimeline.AROUND_MS
        private const val MAX_EFFORT_MS = 25 * 60_000L
        private const val SMOOTH_MS = 6_000L
        private const val CURVE_AROUND_MS = 3_000L
        private const val BEFORE_STOP_MS = 8_000L
        private const val PEAK_WINDOW_MS = 45_000L
        private const val BEFORE_WINDOW_MS = 20_000L
        private const val WIDE_GAP_MS = 8_000L
        private const val FALL_BPM = 10
        private const val NEAR_PEAK_BPM = 2
        private const val RESUME_BPM = 12
        private const val RISE_BPM = 20
        private const val CLEAR_EFFORT_BPM = 120
    }
}
