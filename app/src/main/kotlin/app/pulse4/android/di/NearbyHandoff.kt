package app.pulse4.android.di

import app.pulse4.android.ble.NearbyAdvert
import app.pulse4.android.ble.NearbyRadio
import app.pulse4.android.ble.NearbyRadioError
import app.pulse4.android.reticulum.LanPairKey
import app.pulse4.android.reticulum.NearbyBusyException
import app.pulse4.android.reticulum.NearbyChannel
import app.pulse4.android.reticulum.NearbyExchangeStats
import app.pulse4.android.reticulum.NearbyHandshake
import app.pulse4.android.reticulum.NearbyLink
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.random.Random
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

enum class NearbyPhase { IDLE, PREPARING, SEARCHING, VERIFYING, EXCHANGING, FINISHED }

/** Výsledek předání jednomu kontaktu. */
data class NearbyPeerResult(val contactId: String, val stats: NearbyExchangeStats)

data class NearbyState(
    val phase: NearbyPhase = NearbyPhase.IDLE,
    /** S kým se právě předává. */
    val current: String? = null,
    val results: List<NearbyPeerResult> = emptyList(),
    /** V dosahu je telefon s předáním, který není mezi kontakty. */
    val strangerSeen: Boolean = false,
    /** Kontakt je v dosahu, ale spojení se opakovaně nepovedlo. */
    val connectionTrouble: Boolean = false,
    val error: NearbyRadioError? = null,
) {
    val running: Boolean get() = phase != NearbyPhase.IDLE && phase != NearbyPhase.FINISHED
}

/**
 * Předání dat přes Bluetooth: oba lidé otevřou předání a telefony se najdou, vzájemně ověří a vymění si, co na sebe
 * čeká. Stačí jednou i pro víc lidí u stolu, telefony se vystřídají.
 *
 * Běží jen na výslovný pokyn a jen dokud je obrazovka otevřená, nejdéle [SEARCH_LIMIT_MS] od posledního předání.
 * Na pozadí se nikdy nic nehledá ani nevysílá, takže předání nestojí baterii, když se nepoužívá.
 */
class NearbyHandoff(
    private val radio: NearbyRadio,
    /** Připraví čerstvá data ke sdílení; volá se jednou na začátku. */
    private val prepare: () -> Unit,
    private val contactKeys: () -> List<Pair<String, LanPairKey>>,
    private val exchange: (link: NearbyLink, isCancelled: () -> Boolean) -> NearbyExchangeStats,
    private val timing: Timing = Timing(),
) {
    data class Timing(
        val searchLimitMs: Long = SEARCH_LIMIT_MS,
        val handshakeLimitMs: Long = 8_000L,
        /** Po této době se připojí i strana, která má normálně čekat (druhá ji možná nevidí). */
        val takeOverMs: Long = 8_000L,
        val retryMs: Long = 1_500L,
        /** Telefon, který se tak dlouho neohlásil, už v dosahu není nebo se věnuje někomu jinému. */
        val freshMs: Long = 5_000L,
        val tickMs: Long = 250L,
    )

    private class Seen(@Volatile var peer: NearbyRadio.Peer, val firstSeenMs: Long) {
        @Volatile var lastSeenMs = System.currentTimeMillis()
        @Volatile var failures = 0
        @Volatile var notBeforeMs = 0L
    }

    private inner class Session(val token: String) : NearbyRadio.Listener {
        val seen = ConcurrentHashMap<String, Seen>()
        val done: MutableSet<String> = ConcurrentHashMap.newKeySet()
        val busy = AtomicBoolean(false)
        val wake = Channel<Unit>(Channel.CONFLATED)
        val stopped = AtomicBoolean(false)
        @Volatile var channel: NearbyChannel? = null
        @Volatile var lastProgressMs = System.currentTimeMillis()

        override fun onPeerSeen(peer: NearbyRadio.Peer) {
            val id = peer.advert.token
            if (id == token || id in done) return
            // Omezení paměti: víc telefonů naráz u jednoho stolu nebude.
            if (seen.size >= MAX_SEEN && !seen.containsKey(id)) {
                // Audit 2026-12-23 (10, finding 13): adverts that went quiet, gave up or are done make room first, so
                // a stranger's burst of adverts does not keep a real contact out for the rest of the session.
                val now = System.currentTimeMillis()
                seen.entries.removeIf { (k, v) -> k in done || v.failures >= MAX_FAILURES || now - v.lastSeenMs > timing.freshMs }
                if (seen.size >= MAX_SEEN) return
            }
            val entry = seen.getOrPut(id) { Seen(peer, System.currentTimeMillis()) }
            // Adresa Bluetooth se za běhu mění, platí poslední viděná.
            entry.peer = peer
            entry.lastSeenMs = System.currentTimeMillis()
            wake.trySend(Unit)
        }

        override fun onIncoming(channel: NearbyChannel) {
            if (stopped.get()) {
                channel.close()
                return
            }
            if (!busy.compareAndSet(false, true)) {
                scope.launch {
                    runCatchingCancellable { NearbyLink.refuseBusy(channel) }
                    delay(BUSY_LINGER_MS) // ať odpověď stihne odejít, než se spojení zavře
                    channel.close()
                }
                return
            }
            scope.launch {
                try {
                    talk(this@Session, channel, connecting = false)
                } catch (e: IOException) {
                    PLog.d(TAG) { "Příchozí spojení skončilo: ${e.message}" }
                } finally {
                    busy.set(false)
                    wake.trySend(Unit)
                }
            }
        }

        override fun onError(error: NearbyRadioError) {
            if (stopped.get()) return
            _state.update { it.copy(error = error) }
            finish(this)
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val _state = MutableStateFlow(NearbyState())
    val state: StateFlow<NearbyState> get() = _state
    private var session: Session? = null
    private var job: Job? = null

    @Synchronized
    fun start() {
        if (session != null) return
        val s = Session(NearbyLink.newToken())
        session = s
        _state.value = NearbyState(phase = NearbyPhase.PREPARING)
        job = scope.launch { run(s) }
    }

    fun stop() {
        synchronized(this) { session }?.let(::finish)
    }

    /** Zapomene výsledek po zavření obrazovky. */
    fun reset() {
        stop()
        _state.value = NearbyState()
    }

    /** Telefon vybraný v systémovém dialogu (Android 10 a 11, kde aplikace sama hledat nesmí). */
    fun connectChosen(peer: NearbyRadio.Peer) {
        val s = synchronized(this) { session } ?: return
        s.done -= peer.advert.token
        // Vybraný telefon se sám znovu nehlásí (nehledáme), proto platí po celou dobu předání.
        s.seen[peer.advert.token] = Seen(peer, 0L).apply { lastSeenMs = Long.MAX_VALUE / 2 }
        s.wake.trySend(Unit)
    }

    private fun finish(s: Session) {
        if (!s.stopped.compareAndSet(false, true)) return
        val running = synchronized(this) {
            if (session === s) session = null
            job.also { job = null }
        }
        radio.stop()
        s.channel?.close()
        running?.cancel()
        _state.update { it.copy(phase = NearbyPhase.FINISHED, current = null) }
    }

    private suspend fun run(s: Session) {
        runCatchingCancellable { prepare() }.onFailure { PLog.w(TAG, it) { "Příprava dat k předání selhala" } }
        if (s.stopped.get()) return
        s.lastProgressMs = System.currentTimeMillis()
        _state.update { it.copy(phase = NearbyPhase.SEARCHING) }
        radio.start(s.token, s)
        // stop() mohl přijít právě mezi kontrolou a spuštěním rádia; to se pak musí vypnout znovu.
        if (s.stopped.get()) {
            if (synchronized(this) { session == null }) radio.stop()
            return
        }
        while (scope.isActive && !s.stopped.get()) {
            val now = System.currentTimeMillis()
            if (!s.busy.get() && now - s.lastProgressMs > timing.searchLimitMs) break
            val next = nextCandidate(s, now)
            if (next != null && s.busy.compareAndSet(false, true)) {
                try {
                    call(s, next)
                } finally {
                    s.busy.set(false)
                }
            } else {
                withTimeoutOrNull(timing.tickMs) { s.wake.receive() }
                // Hlášení o viděném telefonu chodí mnohokrát za sekundu.
                delay(MIN_STEP_MS)
            }
        }
        finish(s)
    }

    /** Připojuje se jen jedna ze dvou stran: ta s vyšším číslem relace, nebo ta, která jako jediná umí hledat. */
    private fun nextCandidate(s: Session, now: Long): Seen? = s.seen.values.firstOrNull { c ->
        c.peer.advert.token !in s.done && c.failures < MAX_FAILURES && now >= c.notBeforeMs &&
            now - c.lastSeenMs <= timing.freshMs &&
            (shouldCall(s.token, radio.isVisible, c.peer.advert) || now - c.firstSeenMs >= timing.takeOverMs)
    }

    private fun call(s: Session, target: Seen) {
        try {
            val channel = target.peer.connect()
            // Cizí telefon už znovu neoslovovat.
            if (talk(s, channel, connecting = true) == NearbyHandshake.NotContact) s.done += target.peer.advert.token
        } catch (_: NearbyBusyException) {
            target.notBeforeMs = System.currentTimeMillis() + retryDelayMs()
        } catch (e: IOException) {
            PLog.d(TAG) { "Spojení se nepovedlo: ${e.message}" }
            target.failures++
            target.notBeforeMs = System.currentTimeMillis() + retryDelayMs()
            if (target.failures >= MAX_FAILURES) _state.update { it.copy(connectionTrouble = true) }
        }
    }

    /** Náhodný rozestup: když se oba telefony připojovaly naráz, podruhé se už netrefí do sebe. */
    private fun retryDelayMs(): Long = timing.retryMs + Random.nextLong(timing.retryMs + 1)

    /** Ověření a výměna na jednom spojení; běží vždy jen jedno ([Session.busy]). */
    private fun talk(s: Session, channel: NearbyChannel, connecting: Boolean): NearbyHandshake? {
        s.channel = channel
        try {
            if (s.stopped.get()) return null
            _state.update { it.copy(phase = NearbyPhase.VERIFYING) }
            val guard = scope.launch {
                delay(timing.handshakeLimitMs)
                channel.close()
            }
            val result = try {
                NearbyLink.handshake(channel, connecting, s.token, contactKeys())
            } finally {
                guard.cancel()
            }
            when (result) {
                NearbyHandshake.NotContact -> _state.update { it.copy(strangerSeen = true) }
                is NearbyHandshake.Verified -> exchangeWith(s, result)
            }
            return result
        } finally {
            channel.close()
            s.channel = null
            if (!s.stopped.get()) _state.update { it.copy(phase = NearbyPhase.SEARCHING, current = null) }
        }
    }

    private fun exchangeWith(s: Session, verified: NearbyHandshake.Verified) {
        val link = verified.link
        _state.update { it.copy(phase = NearbyPhase.EXCHANGING, current = link.peerHash) }
        radio.pauseDiscovery()
        try {
            val stats = exchange(link) { s.stopped.get() }
            // Přerušené předání se zkusí znovu (telefony zůstávají v seznamu), dokončené už ne.
            if (stats.completed) s.done += verified.peerToken
            _state.update { st -> st.copy(connectionTrouble = false, results = merge(st.results, NearbyPeerResult(link.peerHash, stats))) }
            if (!stats.completed && !s.stopped.get()) throw IOException("exchange interrupted")
        } finally {
            s.lastProgressMs = System.currentTimeMillis()
            if (!s.stopped.get()) radio.resumeDiscovery()
        }
    }

    companion object {
        private const val TAG = "NearbyHandoff"
        const val SEARCH_LIMIT_MS = 2L * 60_000L
        private const val MAX_FAILURES = 5
        private const val MAX_SEEN = 32
        private const val MIN_STEP_MS = 50L
        private const val BUSY_LINGER_MS = 300L

        internal fun shouldCall(ownToken: String, ownVisible: Boolean, peer: NearbyAdvert): Boolean =
            !peer.canScan || !ownVisible || ownToken > peer.token

        /** Pokračování přerušeného předání se u téhož kontaktu sčítá. */
        internal fun merge(results: List<NearbyPeerResult>, new: NearbyPeerResult): List<NearbyPeerResult> {
            val old = results.firstOrNull { it.contactId == new.contactId } ?: return results + new
            val sum = new.stats.copy(
                sent = old.stats.sent + new.stats.sent,
                delivered = old.stats.delivered + new.stats.delivered,
                received = old.stats.received + new.stats.received,
                rejected = old.stats.rejected + new.stats.rejected,
            )
            return results.map { if (it.contactId == new.contactId) NearbyPeerResult(new.contactId, sum) else it }
        }
    }
}
