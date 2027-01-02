package app.pulse4.physio

/** Co se bude dýchat. Před cvičením se [restMs] dýchá normálně, aby bylo s čím srovnat. */
data class BreathingConfig(val stages: List<BreathStage>, val findsRate: Boolean, val restMs: Long = REST_MS) {
    init {
        require(stages.isNotEmpty() && stages.all { it.durationMs > 0 && it.rate > 0 }) { "no breathing stages" }
    }

    companion object {
        private const val REST_MS = 60_000L
        internal const val FIND_STAGE_MS = 120_000L
        private val FIND_RATES = listOf(6.5, 6.0, 5.5, 5.0, 4.5)

        /** Délky cvičení nabízené v UI. */
        val DURATION_OPTIONS_MS: List<Long> = listOf(180_000L, 300_000L, 600_000L, 900_000L)

        fun train(rate: Double, durationMs: Long) =
            BreathingConfig(listOf(BreathStage(rate, BreathPace.wholeBreaths(durationMs, rate))), findsRate = false)

        /**
         * Hledání vlastního tempa: 6,5 až 4,5 dechu po půl dechu, každé dvě minuty, od nejrychlejšího (Lehrer 2000,
         * Shaffer a Meehan 2020). Bez přestávek mezi tempy, jak to měřili Capdevila a kol. (2021).
         */
        fun find() = BreathingConfig(FIND_RATES.map { BreathStage(it, FIND_STAGE_MS) }, findsRate = true)
    }
}

enum class BreathingPhase { WAITING, REST, BREATHING, FINISHED }

enum class BreathingFailure { NO_SIGNAL, NO_RR_INTERVALS, SIGNAL_LOST, DISCONNECTED, TOO_FEW_BEATS, NOT_FOLLOWED, CANCELLED }

/** Výsledek jednoho tempa; [response] je `null`, když úderů dorazilo málo. */
data class StageResult(val rate: Double, val response: BreathResponse?) {
    val usable: Boolean get() = response != null && BreathAnalyzer.followed(response, rate)
}

data class BreathingResult(
    val startMs: Long,
    val endMs: Long,
    val findsRate: Boolean,
    /** Nalezené tempo, u cvičení tempo, ve kterém se dýchalo. */
    val rate: Double,
    val swingBpm: Double,
    val follow: Double,
    val before: BeatStats?,
    val during: BeatStats,
    val stages: List<StageResult>,
    /** Tempa, která vyšla skoro stejně dobře jako [rate]. */
    val close: List<Double> = emptyList(),
)

sealed interface BreathingOutcome {
    data class Done(val result: BreathingResult) : BreathingOutcome
    data class Failed(val reason: BreathingFailure) : BreathingOutcome
}

/** Odezva za posledních pár dechů. */
data class BreathLive(val swingBpm: Double, val follow: Double)

data class BreathingSnapshot(
    val phase: BreathingPhase,
    /** Začátek současné fáze v čase, který předává volající; podle něj UI kreslí dech plynule. */
    val phaseStartMs: Long,
    val phaseElapsedMs: Long,
    val phaseTotalMs: Long,
    val stages: List<BreathStage>,
    val bpm: Int?,
    val live: BreathLive?,
    val rmssdMs: Double?,
    val before: BeatStats?,
    /** Poslední údery: čas a tep. */
    val curve: List<Pair<Double, Double>>,
    /** Údery teď nechodí. */
    val silent: Boolean,
    val noRrWarning: Boolean,
    val outcome: BreathingOutcome?,
)

/**
 * Dechové cvičení s odezvou srdce. Čas předává volající, na Bluetooth ani systémových hodinách nezávisí.
 *
 * Průběh: čekání na tep → klid ([BreathingConfig.restMs]) → vedený dech → výsledek. Ztráta tepu neukončí cvičení
 * s daným tempem: člověk dýchá dál a výsledek se spočítá z toho, co přišlo. Hledání tempa bez úderů smysl nemá,
 * proto skončí a vyhodnotí tempa, která už jsou hotová.
 */
@Suppress("TooManyFunctions") // jeden stavový automat: každá událost měření má svou funkci
class BreathingSession(val config: BreathingConfig) : HrSession<BreathingSnapshot> {
    override val signal = SignalWatch(MorningHrvConfig())
    private val timeline = BeatTimeline()
    private val stages = config.stages.toMutableList()
    private var phase = BreathingPhase.WAITING
    private var phaseStartMs = 0L
    private var restStartMs = 0L
    private var before: BeatStats? = null
    private var connected = true
    private var bpm: Int? = null
    private var outcome: BreathingOutcome? = null
    private var live: BreathLive? = null
    private var liveRmssd: Double? = null
    private var curve: List<Pair<Double, Double>> = emptyList()

    override val finished: Boolean get() = phase == BreathingPhase.FINISHED

    override fun start(nowMs: Long) = enter(BreathingPhase.WAITING, nowMs)

    override fun onMeasurement(m: HeartRateMeasurement, nowMs: Long) {
        if (finished) return
        bpm = m.bpm.takeIf { it > 0 }
        if (!signal.onMessage(m, nowMs)) return
        if (phase == BreathingPhase.WAITING) {
            restStartMs = nowMs
            enter(if (config.restMs > 0) BreathingPhase.REST else BreathingPhase.BREATHING, nowMs)
        }
        timeline.add(m, nowMs)
        tick(nowMs)
        if (!finished) refreshLive(nowMs)
    }

    override fun tick(nowMs: Long) {
        if (phase == BreathingPhase.REST && nowMs - phaseStartMs >= config.restMs) beginBreathing(phaseStartMs + config.restMs)
        if (phase == BreathingPhase.BREATHING && nowMs - phaseStartMs >= totalMs()) {
            val next = if (config.findsRate) evaluation().edgeStage(phaseStartMs + totalMs()) else null
            if (next != null) {
                stages += next
                return
            }
            finish(phaseStartMs + totalMs(), null)
        }
        if (finished) return
        when (val why = signal.verdict(nowMs)) {
            null -> Unit
            MorningHrvRejectReason.SIGNAL_LOST -> lose(nowMs, BreathingFailure.SIGNAL_LOST)
            MorningHrvRejectReason.NO_RR_INTERVALS -> fail(BreathingFailure.NO_RR_INTERVALS, nowMs)
            else -> fail(if (why == MorningHrvRejectReason.NO_SIGNAL) BreathingFailure.NO_SIGNAL else BreathingFailure.DISCONNECTED, nowMs)
        }
    }

    override fun onDisconnected(nowMs: Long) {
        tick(nowMs)
        connected = false
        if (!finished) lose(nowMs, BreathingFailure.DISCONNECTED)
    }

    /** Klid před cvičením není povinný. */
    fun skipRest(nowMs: Long) {
        if (phase == BreathingPhase.REST) beginBreathing(nowMs)
    }

    /** Ruční konec: vyhodnotí, co je hotové. */
    fun finishEarly(nowMs: Long) {
        tick(nowMs)
        if (!finished) finish(nowMs, null)
    }

    override fun cancel(nowMs: Long) {
        if (!finished) fail(BreathingFailure.CANCELLED, nowMs)
    }

    override fun snapshot(nowMs: Long) = BreathingSnapshot(
        phase = phase,
        phaseStartMs = phaseStartMs,
        phaseElapsedMs = (nowMs - phaseStartMs).coerceAtLeast(0),
        phaseTotalMs = when (phase) {
            BreathingPhase.REST -> config.restMs
            BreathingPhase.BREATHING -> totalMs()
            else -> 0
        },
        stages = stages.toList(),
        bpm = bpm,
        live = live,
        rmssdMs = liveRmssd,
        before = before,
        curve = curve,
        silent = !finished && (!connected || signal.isSilent(nowMs)),
        noRrWarning = !finished && signal.lacksRr(nowMs),
        outcome = outcome,
    )

    private fun evaluation() = BreathEvaluation(timeline.beats, stages, phaseStartMs)

    private fun totalMs() = stages.sumOf { it.durationMs }

    private fun enter(next: BreathingPhase, atMs: Long) {
        phase = next
        phaseStartMs = atMs
    }

    private fun beginBreathing(atMs: Long) {
        // Prvních pár vteřin se člověk teprve uklidňuje; kratší klid by se s cvičením srovnat nedal.
        if (atMs - restStartMs >= MIN_REST_MS) {
            before = BreathAnalyzer.stats(timeline.beats, restStartMs + REST_SETTLE_MS, atMs.toDouble())
        }
        enter(BreathingPhase.BREATHING, atMs)
        live = null
        liveRmssd = null
    }

    private fun lose(nowMs: Long, why: BreathingFailure) {
        when {
            phase != BreathingPhase.BREATHING -> fail(why, nowMs)
            config.findsRate -> finish(signal.silentSinceMs ?: nowMs, why)
            else -> { live = null; liveRmssd = null; curve = emptyList() }
        }
    }

    private fun fail(reason: BreathingFailure, nowMs: Long) {
        outcome = BreathingOutcome.Failed(reason)
        enter(BreathingPhase.FINISHED, nowMs)
    }

    private fun refreshLive(nowMs: Long) {
        val now = nowMs.toDouble()
        curve = BreathAnalyzer.curve(timeline.beats, now - CURVE_MS, now)
        if (phase != BreathingPhase.BREATHING) return
        val elapsed = nowMs - phaseStartMs
        val rate = stages[BreathPace.at(stages, elapsed).stage].rate
        val span = LIVE_BREATHS * BreathPace.periodMs(rate)
        live = if (elapsed < span) null else {
            BreathAnalyzer.response(timeline.beats, now - span, now, rate, scan = false)?.let { BreathLive(it.swingBpm, it.follow) }
        }
        liveRmssd = if (elapsed < RMSSD_MIN_MS) null else {
            BreathAnalyzer.stats(timeline.beats, maxOf(now - RMSSD_MS, phaseStartMs.toDouble()), now)?.rmssdMs
        }
    }

    private fun finish(endMs: Long, lost: BreathingFailure?) {
        if (phase != BreathingPhase.BREATHING) return fail(lost ?: BreathingFailure.CANCELLED, endMs)
        val from = phaseStartMs
        // Výpadek úderů na konci cvičení nesmí zahodit to, co přišlo před ním.
        val lastBeat = timeline.beats.lastOrNull()?.atMs ?: 0.0
        val dataEnd = minOf(endMs.toDouble(), lastBeat)
        val during = BreathAnalyzer.stats(timeline.beats, from.toDouble(), dataEnd)
        val found = if (config.findsRate) evaluation().foundRate(endMs) else evaluation().trained(dataEnd)
        outcome = if (during == null || found == null || dataEnd - from < MIN_BREATHING_MS) {
            val unclear = config.findsRate && during != null && evaluation().completed(endMs).count { it.response != null } >= BreathRateChoice.MIN_STAGES
            BreathingOutcome.Failed(lost ?: if (unclear) BreathingFailure.NOT_FOLLOWED else BreathingFailure.TOO_FEW_BEATS)
        } else {
            BreathingOutcome.Done(
                BreathingResult(from, endMs, config.findsRate, found.rate, found.response.swingBpm, found.response.follow, before, during, found.stages, found.close),
            )
        }
        enter(BreathingPhase.FINISHED, endMs)
    }

    private companion object {
        const val MIN_REST_MS = 40_000L
        const val REST_SETTLE_MS = 10_000.0
        const val MIN_BREATHING_MS = 60_000L
        const val CURVE_MS = 40_000.0
        const val RMSSD_MS = 60_000.0
        const val RMSSD_MIN_MS = 30_000L
        const val LIVE_BREATHS = 3
    }
}

/** Které tempo člověku sedí nejvíc: to, při kterém se tep s dechem vlnil nejvíc. */
internal class BreathRateChoice(val rate: Double, val close: List<Double>) {
    companion object {
        const val MIN_STAGES = 3

        /** Menší rozdíl je v jednom dvouminutovém úseku náhoda; taková tempa se ukážou jako stejně dobrá. */
        private const val CLOSE = 0.9

        /** `null`, když použitelná tempa nejsou aspoň [MIN_STAGES]: z méně temp se vybírat nedá. */
        fun of(stages: List<StageResult>): BreathRateChoice? {
            val usable = stages.filter { it.usable }
            if (usable.size < MIN_STAGES) return null
            val top = usable.maxOf { it.response!!.swingBpm }
            val near = usable.filter { it.response!!.swingBpm >= top * CLOSE }
            // Mezi skoro stejnými rozhodne, kde šel tep za dechem nejčistěji.
            val best = near.maxBy { it.response!!.follow }
            return BreathRateChoice(best.rate, (near - best).map { it.rate }.sortedDescending())
        }
    }
}

/** Vyhodnocení toho, co se od [startMs] nadýchalo. */
internal class BreathEvaluation(private val beats: List<Beat>, private val stages: List<BreathStage>, private val startMs: Long) {
    /** První dva dechy v novém tempu srdce teprve přechází, do hodnocení nepatří. */
    private fun evaluateStage(index: Int, endMs: Double): StageResult {
        val rate = stages[index].rate
        val from = startMs + stages.take(index).sumOf { it.durationMs } + SKIP_BREATHS * BreathPace.periodMs(rate)
        return StageResult(rate, BreathAnalyzer.response(beats, from, endMs, rate))
    }

    fun completed(endMs: Long): List<StageResult> {
        var at = startMs
        return stages.indices.mapNotNull { i ->
            at += stages[i].durationMs
            evaluateStage(i, at.toDouble()).takeIf { at <= endMs }
        }
    }

    /** Nejlepší bylo krajní tempo: lepší může ležet až za ním, proto se zkusí ještě jedno. */
    fun edgeStage(endMs: Long): BreathStage? {
        val best = BreathRateChoice.of(completed(endMs))?.rate
        val next = when (best) {
            null -> null
            stages.minOf { it.rate } -> best - BreathPace.STEP
            stages.maxOf { it.rate } -> best + BreathPace.STEP
            else -> null
        }
        return next?.takeIf { it in BreathPace.MIN_RATE..BreathPace.MAX_RATE }?.let { BreathStage(it, BreathingConfig.FIND_STAGE_MS) }
    }

    class Found(val rate: Double, val response: BreathResponse, val stages: List<StageResult>, val close: List<Double> = emptyList())

    fun foundRate(endMs: Long): Found? {
        val results = completed(endMs)
        val choice = BreathRateChoice.of(results) ?: return null
        return results.first { it.rate == choice.rate }.response?.let { Found(choice.rate, it, results, choice.close) }
    }

    /** Průměr po minutách: jedna vlna přes čtvrt hodiny by zeslábla s každým malým zaváháním v dechu. */
    fun trained(dataEndMs: Double): Found? {
        val rate = stages.first().rate
        val from = startMs + SKIP_BREATHS * BreathPace.periodMs(rate)
        val count = ((dataEndMs - from) / MINUTE_MS).toInt()
        val parts = (0 until count).mapNotNull { BreathAnalyzer.response(beats, from + it * MINUTE_MS, from + (it + 1) * MINUTE_MS, rate) }
            .ifEmpty { listOfNotNull(BreathAnalyzer.response(beats, from, dataEndMs, rate)) }
        if (parts.isEmpty()) return null
        val mean = BreathResponse(parts.map { it.swingBpm }.average(), parts.map { it.follow }.average(), rate)
        return Found(rate, mean, parts.map { StageResult(rate, it) })
    }

    private companion object {
        const val MINUTE_MS = 60_000.0
        const val SKIP_BREATHS = 2
    }
}
