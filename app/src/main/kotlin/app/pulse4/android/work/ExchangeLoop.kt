package app.pulse4.android.work

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import app.pulse4.android.Pulse4App
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.ui.ExchangeCadence
import java.util.EnumSet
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
 * Smyčka běží jen tehdy, když proces drží v popředí některý „hostitel“: viditelné UI ([Host.UI]) nebo volitelná služba
 * živého doručování ([Host.LIVE_SERVICE]). Bez hostitele se o sdílení stará WorkManager ([ShareWorker]).
 * Importy z Garminu, Withings a Health Connect sem nepatří: ty běží vždy ve WorkManageru ([ImportWorker]), protože
 * jsou odložitelné a služba v popředí pro ně podle zásad Google Play být nesmí (revize I-04 / G-08).
 *
 * Časování je na hodinách `elapsedRealtime`, které běží i ve spánku telefonu; po probuzení se proto zmeškaný krok
 * provede hned (G-09). Jen v režimu živého doručování drží každý krok krátký částečný wakelock a ve spánku ho budí
 * [LiveDeliveryAlarm].
 */
internal object ExchangeLoop {
    enum class Host { UI, LIVE_SERVICE }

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
    private val hosts: EnumSet<Host> = EnumSet.noneOf(Host::class.java)
    private var job: Job? = null
    private val wakeLock = BoundedWakeLock(WAKELOCK_TAG)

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

    /** Hostitel drží smyčku při životě, dokud nezavolá [release]. Opakované volání je bezpečné. */
    fun acquire(host: Host, context: Context) {
        appContextRef = context.applicationContext
        synchronized(lock) {
            hosts += host
            ensureJobLocked()
        }
        wake.trySend(Unit)
    }

    fun release(host: Host) {
        synchronized(lock) { hosts -= host }
        wake.trySend(Unit)
    }

    fun isHostActive(host: Host): Boolean = synchronized(lock) { host in hosts && job != null }

    /**
     * Požádá o brzký krok (nová data k odeslání). Vrací `false`, když smyčka v tomto procesu neběží nebo ještě
     * nemá připravené úložiště; volající pak práci předá WorkManageru.
     */
    fun signal(): Boolean {
        val accepted = synchronized(lock) {
            // Po neúspěšném startu (obnova klíče) smyčku zkusit znovu, požadavek ale zatím nepřebírat.
            if (hosts.isNotEmpty()) ensureJobLocked()
            val running = hosts.isNotEmpty() && job != null && ready
            if (running) tickRequested = true
            running
        }
        if (accepted) wake.trySend(Unit)
        return accepted
    }

    /** Jen přepočítá plán (probuzení telefonu, konec Doze): zmeškaný krok se provede hned, jinak se nic neděje. */
    fun poke() {
        wake.trySend(Unit)
    }

    private fun ensureJobLocked() {
        if (job != null) return
        val appContext = appContextRef ?: return
        job = scope.launch { run(appContext) }
    }

    /**
     * Budík živého doručování ve spánku telefonu: přidrží procesor, než se smyčka probudí, a nechá ji přepočítat plán.
     * Krok proběhne jen tehdy, když je opravdu zmeškaný; při bdělém telefonu budík nic navíc nespustí.
     * Vrací `false`, když služba neběží (další budík se pak neplánuje).
     */
    fun onDozeAlarm(context: Context): Boolean {
        if (!isHostActive(Host.LIVE_SERVICE)) return false
        wakeLock.hold(context.applicationContext, ALARM_BRIDGE_WAKELOCK_MS)
        poke()
        return true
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
        // Po celou dobu, kdy smyčku drží UI nebo živé doručování, zůstává síť mostu zapnutá (příjem v reálném čase).
        // Bez hostitele ji most po krátké lhůtě zastaví (BridgeNetworkUsage) a práci převezme WorkManager.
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
        var seen: Set<Host> = emptySet()
        // Přijatá žádost, kterou ještě žádný krok neobsloužil.
        var owed = false
        while (true) {
            var requested = false
            val current: Set<Host>? = synchronized(lock) {
                requested = tickRequested
                tickRequested = false
                if (hosts.isEmpty()) {
                    job = null
                    ready = false
                    lastTickWallMs.set(0L)
                    null
                } else {
                    EnumSet.copyOf(hosts)
                }
            }
            if (requested) owed = true
            if (current == null) break
            val now = SystemClock.elapsedRealtime()
            // Přibyl hostitel (uživatel otevřel aplikaci při běžící službě): dohnat brzy, ne až za celý interval.
            if (!seen.containsAll(current)) nextTickAt = minOf(nextTickAt, ExchangeCadence.firstTickAt(now, lastTickElapsedMs))
            seen = current
            if (requested) nextTickAt = ExchangeCadence.tickAtAfterSignal(now, lastTickElapsedMs, nextTickAt)
            if (now >= nextTickAt) {
                val live = Host.LIVE_SERVICE in current
                // S viditelným UI telefon nespí; wakelock je potřeba jen pro službu se zavřenou aplikací.
                if (live) wakeLock.hold(appContext, TICK_WAKELOCK_MS)
                try {
                    tick(env)
                } finally {
                    wakeLock.release()
                }
                owed = false
                val end = SystemClock.elapsedRealtime()
                lastTickElapsedMs = end
                lastTickWallMs.set(System.currentTimeMillis())
                nextTickAt = ExchangeCadence.nextTickAt(end, uiVisible = Host.UI in current)
            } else {
                // Nic splatného (např. budík při bdělém telefonu): procesor nedržet.
                wakeLock.release()
                withTimeoutOrNull(nextTickAt - now) { wake.receive() }
            }
        }
        wakeLock.release()
        // Žádost přijatá před odchodem posledního hostitele se nesmí ztratit: převezme ji WorkManager.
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
    private const val WAKELOCK_TAG = "pulse4:exchange"
    private const val PUMP_WINDOW_DUE_MS = 10_000L
    private const val PUMP_WINDOW_IDLE_MS = 3_000L

    /** Horní mez jednoho kroku (plán + pump + schránka); po ní wakelock vyprší sám. */
    private const val TICK_WAKELOCK_MS = 60_000L

    /** Od doručení budíku do začátku kroku ve smyčce. */
    private const val ALARM_BRIDGE_WAKELOCK_MS = 10_000L
}

/**
 * Částečný wakelock s pevným časovým limitem: zapomenuté držení telefon vzhůru nenechá. Kratší žádost delší
 * držení nezkracuje (nové `acquire` s limitem by jinak předchozí limit nahradilo).
 */
internal class BoundedWakeLock(private val tag: String) {
    private var wakeLock: PowerManager.WakeLock? = null

    /** Do kdy (elapsedRealtime) wakelock drží poslední žádost. */
    private var heldUntilMs = 0L

    @Synchronized
    fun hold(appContext: Context, timeoutMs: Long) {
        runCatchingCancellable {
            val until = SystemClock.elapsedRealtime() + timeoutMs
            if (heldUntilMs >= until) return
            val lockObj = wakeLock ?: (appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, tag)
                ?.apply { setReferenceCounted(false) }
                ?.also { wakeLock = it }
            lockObj?.acquire(timeoutMs)
            heldUntilMs = until
        }.onFailure { PLog.w("BoundedWakeLock", it) { "Wakelock not available" } }
    }

    @Synchronized
    fun release() {
        runCatchingCancellable {
            heldUntilMs = 0L
            val lockObj = wakeLock
            if (lockObj?.isHeld == true) lockObj.release()
        }
    }
}
