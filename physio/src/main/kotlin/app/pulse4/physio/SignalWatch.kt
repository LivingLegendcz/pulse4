package app.pulse4.physio

/**
 * Hlídá, jestli z připojeného zařízení chodí to, z čeho jde HRV spočítat, aby měření nečekalo donekonečna
 * (limity v [MorningHrvConfig]). Ticho se počítá od připojení nebo od posledního tepu.
 */
class SignalWatch internal constructor(private val config: MorningHrvConfig) {
    /** Od kdy zařízení mlčí; `null` = ještě není připojené. */
    internal var silentSinceMs: Long? = null
        private set
    private var firstBeatMs: Long? = null
    private var rrSeen = false

    /** Zařízení se teprve připojuje (i podruhé, jinou cestou): na první tep se ještě nečeká. */
    fun onConnecting() {
        if (firstBeatMs == null) silentSinceMs = null
    }

    /** Zařízení je připojené a tep by měl začít chodit. Opakované volání (např. po načtení baterie) nic nemění. */
    fun onConnected(nowMs: Long) {
        if (silentSinceMs == null) silentSinceMs = nowMs
    }

    /** @return přišel už někdy tep? Nulový tep bez intervalů tep není: senzor jen hlásí, že nic neměří. */
    internal fun onMessage(m: HeartRateMeasurement, nowMs: Long): Boolean {
        if (m.bpm > 0 || m.rrIntervalsMs.isNotEmpty()) {
            silentSinceMs = nowMs
            if (firstBeatMs == null) firstBeatMs = nowMs
            if (m.rrIntervalsMs.isNotEmpty()) rrSeen = true
        }
        return firstBeatMs != null
    }

    internal fun isSilent(nowMs: Long) = silenceMs(nowMs) >= config.silenceWarningMs

    /** Tep chodí, ale zatím bez jediného RR intervalu. */
    internal fun lacksRr(nowMs: Long) = !isSilent(nowMs) && withoutRrMs(nowMs) >= config.noRrWarningMs

    /** Proč nemá smysl pokračovat; `null` = měření může běžet dál. */
    internal fun verdict(nowMs: Long): MorningHrvRejectReason? = when {
        firstBeatMs == null -> MorningHrvRejectReason.NO_SIGNAL.takeIf { silenceMs(nowMs) >= config.firstBeatTimeoutMs }
        silentSinceMs?.let(::withoutRrMs).let { it != null && it >= config.noRrTimeoutMs } -> MorningHrvRejectReason.NO_RR_INTERVALS
        else -> MorningHrvRejectReason.SIGNAL_LOST.takeIf { silenceMs(nowMs) >= config.signalLostTimeoutMs }
    }

    private fun silenceMs(nowMs: Long) = silentSinceMs?.let { nowMs - it } ?: 0L

    private fun withoutRrMs(nowMs: Long) = firstBeatMs?.takeIf { !rrSeen }?.let { nowMs - it } ?: 0L
}
