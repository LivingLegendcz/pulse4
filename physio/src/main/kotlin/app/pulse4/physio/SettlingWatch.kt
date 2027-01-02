package app.pulse4.physio

/**
 * Hlídá úvodní ustálení: měření začne, až když údery chodí [MorningHrvConfig.steadyMs] bez výpadku. Snímač v hodinkách
 * se po zapnutí teprve chytá a první desítky sekund údery vynechává (fenix 7, 2027-01-01: poslední výpadek 50 s po
 * prvním úderu, potom žádný). Nejdéle se čeká o [MorningHrvConfig.maxExtraSettleMs] déle; výpadky během měření se počítají dál.
 */
internal class SettlingWatch(private val config: MorningHrvConfig) {
    private var startMs = 0L
    private var lastLossMs: Long? = null
    private var lastRrMs = 0L

    fun begin(nowMs: Long) {
        startMs = nowMs
        lastRrMs = nowMs
        lastLossMs = null
    }

    fun onMessage(m: HeartRateMeasurement, lostBeats: Int, nowMs: Long) {
        if (m.rrIntervalsMs.isEmpty()) return
        lastRrMs = nowMs
        if (lostBeats > 0) lastLossMs = nowMs
    }

    /** Kdy začne měření, když už žádný úder nevypadne. */
    val readyAtMs: Long
        get() {
            val planned = startMs + config.settleMs
            return (lastLossMs?.plus(config.steadyMs) ?: planned).coerceIn(planned, planned + config.maxExtraSettleMs)
        }

    /** Ustálení trvá déle, než bylo v plánu, protože údery vypadávají. */
    fun isExtended(nowMs: Long): Boolean = readyAtMs > startMs + config.settleMs || nowMs > startMs + config.settleMs

    /** Ticho znamená, že výpadek právě trvá, i když ho ještě žádný další úder nepotvrdil. */
    fun isOver(nowMs: Long): Boolean =
        nowMs >= readyAtMs && (nowMs - lastRrMs < SILENCE_MS || nowMs >= startMs + config.settleMs + config.maxExtraSettleMs)

    private companion object {
        const val SILENCE_MS = 3_000L
    }
}
