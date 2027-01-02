package app.pulse4.physio

import app.pulse4.domain.Quality

/** Parametry ranního testu HRV (vleže, klidné dýchání). */
data class MorningHrvConfig(
    /** Úvodní ustálení po prvním signálu; data z něj se do výpočtu nepočítají. */
    val settleMs: Long = 30_000,
    /** Jak dlouho musí údery před začátkem měření chodit bez výpadku (viz [SettlingWatch]). */
    val steadyMs: Long = 15_000,
    /** O kolik nejvýš se ustálení kvůli výpadkům prodlouží; potom se měří i s nimi. */
    val maxExtraSettleMs: Long = 60_000,
    /** Délka samotného měření (doporučeno 2–5 minut). */
    val measureMs: Long = 180_000,
    /** Minimum sousedních platných dvojic pro uložitelný výsledek. */
    val minPairs: Int = 60,
    /** Nejkratší měření, které jde vyhodnotit při předčasném ukončení. */
    val minMeasureMs: Long = 60_000,
    /** Do tohoto podílu artefaktů je výsledek [Quality.OK]. */
    val okArtifactRatio: Double = 0.05,
    /** Do tohoto podílu artefaktů je výsledek [Quality.ESTIMATED] (orientační), nad ním [Quality.SUSPECT]. */
    val estimatedArtifactRatio: Double = 0.15,
    /** Nad tímto podílem artefaktů výsledek nejde uložit. */
    val maxArtifactRatio: Double = 0.20,
    /** Tep chodí tak dlouho bez jediného RR intervalu: zobrazit varování. */
    val noRrWarningMs: Long = 10_000,
    /** Tep chodí tak dlouho bez jediného RR intervalu: skončit, výsledek z něj být nemůže. */
    val noRrTimeoutMs: Long = 20_000,
    /** Připojené zařízení tak dlouho neposlalo tep: zobrazit radu, co s tím. */
    val silenceWarningMs: Long = 10_000,
    /** Nejdelší čekání na první tep od připojení; nechává čas zapnout vysílání tepu na hodinkách. */
    val firstBeatTimeoutMs: Long = 90_000,
    /** Tep už chodil a tak dlouho mlčí: měření skončí s tím, co je naměřené. */
    val signalLostTimeoutMs: Long = 30_000,
) {
    init {
        require(settleMs >= 0 && steadyMs >= 0 && maxExtraSettleMs >= 0 && measureMs > 0) { "Neplatná délka fází" }
        require(minMeasureMs in 1..measureMs) { "Minimum musí být v rozsahu měření" }
        require(
            okArtifactRatio in 0.0..estimatedArtifactRatio && estimatedArtifactRatio <= maxArtifactRatio && maxArtifactRatio < 1.0,
        ) { "Neplatné prahy artefaktů" }
    }

    companion object {
        /** Volby délky měření nabízené v UI. */
        val DURATION_OPTIONS_MS: List<Long> = listOf(120_000L, 180_000L, 300_000L)
    }
}

enum class MorningHrvPhase { IDLE, WAITING_FOR_SIGNAL, SETTLING, MEASURING, FINISHED }

enum class MorningHrvWarning {
    /** Měření skončilo dřív (ručně nebo odpojením), výsledek je z kratšího úseku. */
    SHORTENED,
    /** Senzor po část měření hlásil ztrátu kontaktu s kůží. */
    CONTACT_LOST,
    /** Podíl artefaktů a chybějících úderů je nad hranicí pro spolehlivý výsledek. */
    ELEVATED_ARTIFACTS,
}

enum class MorningHrvRejectReason {
    /** Zařízení posílá jen tep bez RR intervalů (typicky některé hodinky v režimu vysílání tepu). */
    NO_RR_INTERVALS,
    /** Zařízení se připojilo, ale tep neposlalo ani jednou (typicky vypnuté vysílání tepu na hodinkách). */
    NO_SIGNAL,
    /** Tep přestal chodit dřív, než ho bylo dost na výsledek; spojení přitom trvalo. */
    SIGNAL_LOST,
    TOO_FEW_BEATS,
    TOO_MANY_ARTIFACTS,
    DISCONNECTED,
    CANCELLED,
}

sealed interface MorningHrvOutcome {
    data class Accepted(
        val metrics: HrvMetrics,
        val quality: Quality,
        val startUtcMs: Long,
        val endUtcMs: Long,
        val warnings: Set<MorningHrvWarning>,
    ) : MorningHrvOutcome

    data class Rejected(val reason: MorningHrvRejectReason, val metrics: HrvMetrics?) : MorningHrvOutcome
}

data class MorningHrvSnapshot(
    val phase: MorningHrvPhase,
    /** Uplynulý čas aktuální fáze. */
    val phaseElapsedMs: Long,
    /** Celková délka aktuální fáze (0, pokud nemá pevnou délku). */
    val phaseTotalMs: Long,
    val liveBpm: Int?,
    val liveRmssdMs: Double?,
    val beats: Int,
    val artifactRatio: Double?,
    val contact: SensorContact?,
    val noRrWarning: Boolean,
    /** Zařízení je připojené, ale tep od něj nechodí (déle než [MorningHrvConfig.silenceWarningMs]). */
    val silent: Boolean,
    /** Ustálení se prodlužuje, protože údery ještě vypadávají. */
    val settlingLonger: Boolean,
    val outcome: MorningHrvOutcome?,
)

/**
 * Stavový automat ranního testu. Nezávisí na Bluetooth ani na hodinách systému: čas předává
 * volající (`nowMs`), takže je celý průběh deterministicky testovatelný.
 *
 * Průběh: [start] → čekání na první signál → ustálení ([SettlingWatch]) → měření
 * ([MorningHrvConfig.measureMs]) → vyhodnocení. RR intervaly ze zpráv bez kontaktu se zahazují.
 * Kde v řadě chybí údery (zahozená zpráva, nebo čas příchodu zpráv předběhne součet doručených RR,
 * viz [RrContinuityTracker]), vznikne hranice úseku: přes ni se nepočítá rozdíl a chybějící údery
 * se započítají do podílu artefaktů.
 *
 * Připojené zařízení, které tep neposílá, měření nedrží donekonečna: hlídá to [signal].
 */
@Suppress("TooManyFunctions") // jeden stavový automat: každá událost měření má svou funkci
class MorningHrvSession(
    val config: MorningHrvConfig = MorningHrvConfig(),
    private val filter: RrArtifactFilter = RrArtifactFilter(),
) : HrSession<MorningHrvSnapshot> {
    override val signal = SignalWatch(config)
    private var phase = MorningHrvPhase.IDLE
    private var phaseStartMs = 0L
    private var measureStartMs = 0L
    private val rr = ArrayList<Double>()
    /** Indexy v [rr], před kterými chybí údery (ztráta kontaktu s kůží nebo výpadek přenosu); přes mezeru se nesmí spojovat. */
    private val gapBefore = HashSet<Int>()
    private var gapPending = false
    private val continuity = RrContinuityTracker()
    private val settling = SettlingWatch(config)
    /** Údery, které během měření nedorazily nebo byly zahozeny kvůli ztrátě kontaktu. */
    private var missingBeats = 0
    private var lastBpm: Int? = null
    private var lastContact: SensorContact? = null
    private var measuringMessages = 0
    private var measuringNoContact = 0
    private var outcome: MorningHrvOutcome? = null
    private var cachedLive: HrvMetrics? = null
    private var cachedLiveKey = -1

    val currentPhase: MorningHrvPhase get() = phase
    override val finished: Boolean get() = phase == MorningHrvPhase.FINISHED
    val result: MorningHrvOutcome? get() = outcome

    /** Kopie RR intervalů použitých k výpočtu (jen fáze měření). */
    val measuredRrMs: List<Double> get() = rr.toList()

    override fun start(nowMs: Long) {
        check(phase == MorningHrvPhase.IDLE) { "Sezení už běží" }
        enter(MorningHrvPhase.WAITING_FOR_SIGNAL, nowMs)
    }

    override fun onMeasurement(m: HeartRateMeasurement, nowMs: Long) {
        if (phase == MorningHrvPhase.IDLE || phase == MorningHrvPhase.FINISHED) return
        lastBpm = m.bpm.takeIf { it > 0 }
        lastContact = m.sensorContact
        if (!signal.onMessage(m, nowMs)) return
        // Ustálení nulové délky hned v tick() přejde do měření.
        if (phase == MorningHrvPhase.WAITING_FOR_SIGNAL) {
            enter(MorningHrvPhase.SETTLING, nowMs)
            settling.begin(nowMs)
        }
        // Sleduje se už při ustálení, aby na začátku měření byla známá obvyklá prodleva zpráv.
        val lostBeats = continuity.lostBefore(m, nowMs)
        if (phase == MorningHrvPhase.SETTLING) settling.onMessage(m, lostBeats, nowMs)
        tick(nowMs)
        if (phase == MorningHrvPhase.MEASURING) {
            measuringMessages++
            val noContact = m.sensorContact == SensorContact.NOT_DETECTED
            if (noContact) measuringNoContact++
            // Údery chybějící před dalším přijatým intervalem: zahozené kvůli kontaktu nebo nedoručené.
            val missing = lostBeats + if (noContact) m.rrIntervalsMs.size else 0
            if (rr.isNotEmpty() && missing > 0) {
                gapPending = true
                missingBeats += missing
            }
            if (!noContact && m.rrIntervalsMs.isNotEmpty()) {
                if (gapPending) {
                    gapBefore += rr.size
                    gapPending = false
                }
                rr += m.rrIntervalsMs
            }
        }
    }

    /** Posune fáze podle času; volat pravidelně (např. každou sekundu) i bez nových dat. */
    override fun tick(nowMs: Long) {
        if (phase == MorningHrvPhase.SETTLING && settling.isOver(nowMs)) beginMeasuring(settling.readyAtMs)
        if (phase == MorningHrvPhase.MEASURING && nowMs - measureStartMs >= config.measureMs) {
            evaluate(measureStartMs + config.measureMs, shortened = false)
        }
        if (phase == MorningHrvPhase.IDLE || phase == MorningHrvPhase.FINISHED) return
        when (val reason = signal.verdict(nowMs)) {
            null -> Unit
            MorningHrvRejectReason.SIGNAL_LOST -> onDisconnected(signal.silentSinceMs ?: nowMs, reason)
            else -> reject(reason, null, nowMs)
        }
    }

    /** Ruční ukončení: vyhodnotí, pokud je dat dost, jinak výsledek odmítne. */
    fun finishEarly(nowMs: Long) {
        when (phase) {
            MorningHrvPhase.MEASURING -> evaluate(nowMs, shortened = true)
            MorningHrvPhase.FINISHED -> Unit
            else -> reject(MorningHrvRejectReason.CANCELLED, null, nowMs)
        }
    }

    override fun onDisconnected(nowMs: Long) = onDisconnected(nowMs, MorningHrvRejectReason.DISCONNECTED)

    /** Data přestala v čase [nowMs] chodit: co je naměřené, se vyhodnotí, jen pokud splní minima, jinak skončí z důvodu [reason]. */
    private fun onDisconnected(nowMs: Long, reason: MorningHrvRejectReason) {
        tick(nowMs)
        when (phase) {
            MorningHrvPhase.MEASURING -> {
                if (nowMs - measureStartMs >= config.minMeasureMs) {
                    evaluate(nowMs, shortened = true)
                } else {
                    reject(reason, HrvCalculator.compute(rr, filter, gapBefore, missingBeats), nowMs)
                }
            }
            MorningHrvPhase.FINISHED -> Unit
            else -> reject(reason, null, nowMs)
        }
    }

    override fun cancel(nowMs: Long) {
        if (phase != MorningHrvPhase.FINISHED) {
            outcome = MorningHrvOutcome.Rejected(MorningHrvRejectReason.CANCELLED, null)
            enter(MorningHrvPhase.FINISHED, nowMs)
        }
    }

    override fun snapshot(nowMs: Long): MorningHrvSnapshot {
        val elapsed = if (phase == MorningHrvPhase.IDLE) 0L else (nowMs - phaseStartMs).coerceAtLeast(0)
        val total = when (phase) {
            MorningHrvPhase.SETTLING -> settling.readyAtMs - phaseStartMs
            MorningHrvPhase.MEASURING -> config.measureMs
            else -> 0L
        }
        if (phase == MorningHrvPhase.MEASURING && cachedLiveKey != rr.size + missingBeats) {
            cachedLive = HrvCalculator.compute(rr, filter, gapBefore, missingBeats)
            cachedLiveKey = rr.size + missingBeats
        }
        val live = if (phase == MorningHrvPhase.MEASURING) cachedLive else null
        val running = phase != MorningHrvPhase.FINISHED
        return MorningHrvSnapshot(
            phase = phase,
            phaseElapsedMs = if (total > 0) elapsed.coerceAtMost(total) else elapsed,
            phaseTotalMs = total,
            liveBpm = lastBpm,
            liveRmssdMs = live?.rmssdMs,
            beats = rr.size,
            artifactRatio = live?.artifactRatio,
            contact = lastContact,
            noRrWarning = running && signal.lacksRr(nowMs),
            silent = running && signal.isSilent(nowMs),
            settlingLonger = phase == MorningHrvPhase.SETTLING && settling.isExtended(nowMs),
            outcome = outcome,
        )
    }

    private fun beginMeasuring(atMs: Long) {
        enter(MorningHrvPhase.MEASURING, atMs)
        measureStartMs = atMs
        rr.clear()
        gapBefore.clear()
        gapPending = false
        missingBeats = 0
        measuringMessages = 0
        measuringNoContact = 0
    }

    private fun evaluate(endMs: Long, shortened: Boolean) {
        if (rr.isEmpty()) {
            reject(MorningHrvRejectReason.NO_RR_INTERVALS, null, endMs)
            return
        }
        val metrics = HrvCalculator.compute(rr, filter, gapBefore, missingBeats)
        val duration = endMs - measureStartMs
        when {
            metrics != null && metrics.artifactRatio > config.maxArtifactRatio ->
                reject(MorningHrvRejectReason.TOO_MANY_ARTIFACTS, metrics, endMs)
            metrics == null || metrics.pairCount < config.minPairs || duration < config.minMeasureMs ->
                reject(MorningHrvRejectReason.TOO_FEW_BEATS, metrics, endMs)
            else -> {
                val contactLost = measuringMessages > 0 &&
                    measuringNoContact.toDouble() / measuringMessages >= MorningHrvGrading.CONTACT_LOST_FRACTION
                val warnings = MorningHrvGrading.warnings(config, metrics, shortened, contactLost)
                outcome = MorningHrvOutcome.Accepted(metrics, MorningHrvGrading.quality(config, metrics, warnings), measureStartMs, endMs, warnings)
                enter(MorningHrvPhase.FINISHED, endMs)
            }
        }
    }

    private fun reject(reason: MorningHrvRejectReason, metrics: HrvMetrics?, nowMs: Long) {
        outcome = MorningHrvOutcome.Rejected(reason, metrics)
        enter(MorningHrvPhase.FINISHED, nowMs)
    }

    private fun enter(p: MorningHrvPhase, atMs: Long) {
        phase = p
        phaseStartMs = atMs
    }
}

/** Hodnocení kvality ranního měření (oddělené od stavového automatu kvůli přehlednosti a testům). */
object MorningHrvGrading {
    /** Od tohoto podílu zpráv bez kontaktu s kůží se hlásí [MorningHrvWarning.CONTACT_LOST]. */
    const val CONTACT_LOST_FRACTION = 0.10

    fun warnings(config: MorningHrvConfig, metrics: HrvMetrics, shortened: Boolean, contactLost: Boolean): Set<MorningHrvWarning> =
        buildSet {
            if (shortened) add(MorningHrvWarning.SHORTENED)
            if (contactLost) add(MorningHrvWarning.CONTACT_LOST)
            if (metrics.artifactRatio > config.okArtifactRatio) add(MorningHrvWarning.ELEVATED_ARTIFACTS)
        }

    /** Artefakty do 5 % = OK, do 15 % = ESTIMATED, jinak (nebo při ztrátě kontaktu) SUSPECT. */
    fun quality(config: MorningHrvConfig, metrics: HrvMetrics, warnings: Set<MorningHrvWarning>): Quality = when {
        MorningHrvWarning.CONTACT_LOST in warnings || metrics.artifactRatio > config.estimatedArtifactRatio -> Quality.SUSPECT
        metrics.artifactRatio > config.okArtifactRatio -> Quality.ESTIMATED
        else -> Quality.OK
    }
}
