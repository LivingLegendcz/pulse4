package app.pulse4.physio

/**
 * Průběh jednoho měření nad živým tepem. Nezávisí na Bluetooth ani na hodinách systému: čas předává volající (`nowMs`).
 * [S] je stav pro obrazovku.
 */
interface HrSession<out S> {
    /** Hlášení o připojení a hlídání, jestli tep chodí. */
    val signal: SignalWatch
    val finished: Boolean

    fun start(nowMs: Long)
    fun onMeasurement(m: HeartRateMeasurement, nowMs: Long)

    /** Posune průběh podle času; volá se pravidelně i bez nových dat. */
    fun tick(nowMs: Long)

    /** Spojení skončilo: co je naměřené, se vyhodnotí, jen pokud to stačí. */
    fun onDisconnected(nowMs: Long)
    fun cancel(nowMs: Long)
    fun snapshot(nowMs: Long): S
}
