package app.pulse4.android.reticulum

import app.pulse4.domain.runCatchingCancellable
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Evidence, kdo právě potřebuje síť Reticula (spojení s bránou, místní Wi-Fi, linky k uzlu a kontaktům).
 * Když ji nepotřebuje nikdo, zastaví se po [graceMs] celá síťová část mostu ([stopNetwork]); další použití
 * (`ensureStarted`, typicky z pumpy transportu) ji spustí znovu.
 *
 * Dřív most běžel, dokud žil proces: po každém workeru nebo zavření aplikace zůstalo otevřené TCP spojení s bránou,
 * čtecí smyčka (probouzela procesor každým paketem z hubu), NSD registrace a opakované announce. Samsung to hlásí
 * jako vysokou spotřebu na pozadí.
 *
 * Uživatelé: každý běh pumpy transportu (worker, smyčka výměny, ruční akce) a smyčka výměny po celou dobu, kdy ji
 * drží viditelné UI nebo služba živého doručování.
 */
class BridgeNetworkUsage(
    private val graceMs: Long,
    private val scheduler: Scheduler,
    /**
     * Smí se síť bez uživatele zastavit? `false` tam, kde by zastavení znamenalo ztrátu doručení: kontakty bez
     * schránky (propagačního uzlu) si zprávy předávají jen přímo, když jsou oba telefony zrovna připojené.
     */
    private val canStopWhenIdle: () -> Boolean = { true },
    private val stopNetwork: () -> Unit,
) {
    fun interface Cancellable {
        fun cancel()
    }

    fun interface Scheduler {
        fun schedule(delayMs: Long, task: () -> Unit): Cancellable
    }

    private val lock = Any()
    private var users = 0
    private var pendingStop: Cancellable? = null
    private var generation = 0L

    fun acquire() {
        synchronized(lock) {
            users++
            cancelPendingLocked()
        }
    }

    fun release() {
        synchronized(lock) {
            users = (users - 1).coerceAtLeast(0)
            if (users == 0) scheduleStopLocked()
        }
    }

    /**
     * Most se spustil. Když ho nikdo nedrží (např. obrazovka si jen zjistila vlastní identitu), po lhůtě se
     * zase zastaví. Volat mimo zámek mostu (zastavení zámek mostu bere).
     */
    fun onStarted() {
        synchronized(lock) {
            if (users == 0 && pendingStop == null) scheduleStopLocked()
        }
    }

    fun activeUsers(): Int = synchronized(lock) { users }

    fun isStopPending(): Boolean = synchronized(lock) { pendingStop != null }

    inline fun <T> use(block: () -> T): T {
        acquire()
        try {
            return block()
        } finally {
            release()
        }
    }

    private fun scheduleStopLocked() {
        cancelPendingLocked()
        val gen = generation
        pendingStop = scheduler.schedule(graceMs) { stopIfIdle(gen) }
    }

    private fun cancelPendingLocked() {
        generation++
        pendingStop?.cancel()
        pendingStop = null
    }

    private fun stopIfIdle(gen: Long) {
        synchronized(lock) {
            if (gen != generation || users != 0) return
            pendingStop = null
            if (!runCatchingCancellable { canStopWhenIdle() }.getOrDefault(false)) return
            // Pod zámkem: souběžný acquire počká, až se síť zastaví, a jeho ensureStarted ji pak spustí znovu.
            runCatchingCancellable { stopNetwork() }
        }
    }

    companion object {
        /** Jedno démonické vlákno pro odložené zastavení. */
        fun executorScheduler(): Scheduler {
            val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "pulse4-bridge-idle").apply { isDaemon = true }
            }
            return Scheduler { delayMs, task ->
                val future = executor.schedule(task, delayMs, TimeUnit.MILLISECONDS)
                Cancellable { future.cancel(false) }
            }
        }
    }
}
