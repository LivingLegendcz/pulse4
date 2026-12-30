package app.pulse4.android.work

import android.content.Context
import android.os.SystemClock
import app.pulse4.android.Pulse4App
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.ExchangeCadence
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Výměna s kontakty uvnitř běžícího procesu: naplánuje nové projekce a provede pump transportu Reticulum.
 *
 * Smyčka běží jen tehdy, když je vidět UI. Jinak se o sdílení stará WorkManager ([ShareWorker]); stálé spojení
 * s kontakty aplikace na pozadí nedrží. Importy z Garminu, Withings a Health Connect sem nepatří: ty běží vždy ve
 * WorkManageru ([ImportWorker]).
 *
 * Časování je na hodinách `elapsedRealtime`, které běží i ve spánku telefonu; po probuzení se proto zmeškaný krok
 * provede hned (G-09).
 */
internal object ExchangeLoop {
    /** Vše, co jeden krok potřebuje; oddělené kvůli testům (`ExchangeLoopTest`). */
    interface Env {
        fun nowMs(): Long
        fun manualNetwork(): Boolean
        fun ensureBridgeStarted()

        /** Naplánuje nové projekce; vrací počet zařazených položek. */
        fun planAndEnqueue(nowMs: Long): Int
        fun hasDue(nowMs: Long): Boolean
        fun hasPropagationNode(): Boolean
        fun pump(nowMs: Long, windowMs: Long)
        fun flushPlanNotifications(nowMs: Long)
    }

    enum class TickOutcome { SKIPPED_MANUAL_NETWORK, IDLE, PUMPED, FAILED }

    /**
     * Jeden krok. Nikdy nevyhazuje výjimku (kromě zrušení): chyba transportu není důvod smyčku ukončit, nepotvrzené
     * položky zůstávají v outboxu.
     */
    fun tick(env: Env): TickOutcome {
        if (runCatchingCancellable { env.manualNetwork() }.getOrDefault(true)) return TickOutcome.SKIPPED_MANUAL_NETWORK
        return runCatchingCancellable {
            val now = env.nowMs()
            env.ensureBridgeStarted()
            val enqueued = env.planAndEnqueue(now)
            val hasDue = enqueued > 0 || env.hasDue(now)
            if (hasDue || env.hasPropagationNode()) {
                env.pump(now, if (hasDue) PUMP_WINDOW_DUE_MS else PUMP_WINDOW_IDLE_MS)
                env.flushPlanNotifications(env.nowMs())
                TickOutcome.PUMPED
            } else {
                TickOutcome.IDLE
            }
        }.onFailure { PLog.w(TAG, it) { "Exchange tick failed" } }.getOrDefault(TickOutcome.FAILED)
    }

    private val lock = Any()

    /** UI je vidět. Čte a zapisuje se jen pod [lock]. */
    private var visible = false
    private var job: Job? = null

    /** Přijatá žádost o brzký krok. Čte a zapisuje se jen pod [lock], aby se při konci smyčky neztratila. */
    private var tickRequested = false
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val lastTickWallMs = AtomicLong(0L)

    /** Čas posledního kroku na hodinách elapsedRealtime; přežívá restart smyčky (otočení obrazovky nespustí další krok). */
    @Volatile private var lastTickElapsedMs: Long? = null

    /** `true` až po úspěšném startu úložiště; do té doby smyčka žádné požadavky nepřebírá. */
    @Volatile private var ready = false
    @Volatile private var appContextRef: Context? = null

    /** UI drží smyčku při životě, dokud nezavolá [release]. Opakované volání je bezpečné. */
    fun acquire(context: Context) {
        appContextRef = context.applicationContext
        synchronized(lock) {
            visible = true
            ensureJobLocked()
        }
        wake.trySend(Unit)
    }

    fun release() {
        synchronized(lock) { visible = false }
        wake.trySend(Unit)
    }

    fun isActive(): Boolean = synchronized(lock) { visible && job != null }

    /**
     * Požádá o brzký krok (nová data k odeslání). Vrací `false`, když smyčka v tomto procesu neběží nebo ještě
     * nemá připravené úložiště; volající pak práci předá WorkManageru.
     */
    fun signal(): Boolean {
        val accepted = synchronized(lock) {
            // Po neúspěšném startu (obnova klíče) smyčku zkusit znovu, požadavek ale zatím nepřebírat.
            if (visible) ensureJobLocked()
            val running = visible && job != null && ready
            if (running) tickRequested = true
            running
        }
        if (accepted) wake.trySend(Unit)
        return accepted
    }

    private fun ensureJobLocked() {
        if (job != null) return
        val appContext = appContextRef ?: return
        job = scope.launch { run(appContext) }
    }

    /** `true`, dokud smyčka v tomto procesu prokazatelně tiká; periodický [ShareWorker] pak její práci nezdvojuje. */
    fun hasFreshHeartbeat(nowMs: Long): Boolean = ExchangeCadence.heartbeatFresh(lastTickWallMs.get(), nowMs)

    private suspend fun run(appContext: Context) {
        val services = (appContext as Pulse4App).services
        // Poškozený nebo zamčený klíč: bez úložiště neběžíme; další acquire / signal po obnově smyčku spustí znovu.
        if (!services.awaitStartupReady()) {
            synchronized(lock) { job = null }
            return
        }
        ready = true
        val env = ServicesEnv(services)
        // Dokud je vidět UI, zůstává síť mostu zapnutá (příjem v reálném čase). Potom ji most po krátké lhůtě
        // zastaví (BridgeNetworkUsage) a práci převezme WorkManager.
        val usage = services.bridgeNetworkUsage
        usage.acquire()
        try {
            runCatchingCancellable { env.ensureBridgeStarted() }
            runLoop(appContext, env)
        } finally {
            usage.release()
        }
    }

    private suspend fun runLoop(appContext: Context, env: Env) {
        var nextTickAt = ExchangeCadence.firstTickAt(SystemClock.elapsedRealtime(), lastTickElapsedMs)
        // Přijatá žádost, kterou ještě žádný krok neobsloužil.
        var owed = false
        while (true) {
            var requested = false
            val running = synchronized(lock) {
                requested = tickRequested
                tickRequested = false
                if (!visible) {
                    job = null
                    ready = false
                    lastTickWallMs.set(0L)
                }
                visible
            }
            if (requested) owed = true
            if (!running) break
            val now = SystemClock.elapsedRealtime()
            if (requested) nextTickAt = ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs, nextTickAt)
            if (now >= nextTickAt) {
                tick(env)
                owed = false
                val end = SystemClock.elapsedRealtime()
                lastTickElapsedMs = end
                lastTickWallMs.set(System.currentTimeMillis())
                nextTickAt = ExchangeCadence.nextTickAt(end)
            } else {
                withTimeoutOrNull(nextTickAt - now) { wake.receive() }
            }
        }
        // Žádost přijatá před zavřením UI se nesmí ztratit: převezme ji WorkManager.
        if (owed) runCatchingCancellable { Scheduler.enqueueShare(appContext, manual = false, expedited = true) }
    }

    /** Produkční napojení na služby (všechna volání jsou blokující; smyčka běží na IO vlákně). */
    private class ServicesEnv(private val sl: ServiceLocator) : Env {
        override fun nowMs() = System.currentTimeMillis()
        override fun manualNetwork() = sl.settings.networkMode == NetworkMode.MANUAL
        override fun ensureBridgeStarted() {
            sl.transport
            sl.bridge.ensureStarted()
        }
        override fun planAndEnqueue(nowMs: Long) = sl.shareService.planAndEnqueue(nowMs)
        override fun hasDue(nowMs: Long) = sl.outbox.due(nowMs, localPeers = sl.bridge.localPeerHashes()).isNotEmpty()
        override fun hasPropagationNode() = sl.settings.propagationNode.isNotBlank()
        override fun pump(nowMs: Long, windowMs: Long) {
            sl.transport.pump(nowMs, windowMs = windowMs)
        }
        override fun flushPlanNotifications(nowMs: Long) {
            sl.shareService.flushPlanNotifications(nowMs)
        }
    }

    private const val TAG = "ExchangeLoop"
    private const val PUMP_WINDOW_DUE_MS = 10_000L
    private const val PUMP_WINDOW_IDLE_MS = 3_000L
}
