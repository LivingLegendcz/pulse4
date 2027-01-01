package app.pulse4.android.di

import app.pulse4.domain.AppLanguage
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.WatchChange
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchDeclinedException
import app.pulse4.garmin.ble.WatchScreen
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** @param error obrazovka se nenačetla; [notice] jen změna neprošla a obrazovka platí dál */
data class WatchSettingsState(val screen: WatchScreen? = null, val loading: Boolean = true, val error: String? = null, val notice: String? = null)

/**
 * Prohlížení nastavení hodinek. Spojení drží otevřené jen po dobu používání: po chvíli nečinnosti ho pustí, aby vedle něj
 * mohlo běžet stahování, a při dalším klepnutí se připojí znovu. Volat z jednoho vlákna ([scope] obrazovky).
 *
 * @param control spojení s hodinkami, viz [GarminDirectService.control]
 */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) // Channel.isEmpty
class WatchSettingsSession(private val scope: CoroutineScope, private val control: suspend (suspend (WatchControl) -> Unit) -> Unit) {
    private val _state = MutableStateFlow(WatchSettingsState())
    val state: StateFlow<WatchSettingsState> get() = _state

    private val path = ArrayDeque(listOf(WatchScreen.ROOT))
    private val jobs = Channel<suspend (WatchControl) -> Unit>(Channel.UNLIMITED)
    private var runner: Job? = null

    private val language get() = if (AppLanguage.english) "en_US" else "cs_CZ"

    fun open(screen: Int) {
        path.addLast(screen)
        reload()
    }

    /** @return `false` = už je otevřená úvodní obrazovka */
    fun back(): Boolean {
        if (path.size == 1) return false
        path.removeLast()
        reload()
        return true
    }

    fun reload() {
        val id = path.last()
        _state.update { WatchSettingsState(screen = it.screen?.takeIf { s -> s.id == id }) }
        enqueue { load(it) }
    }

    fun change(entry: Int, change: WatchChange) {
        val id = path.last()
        _state.update { it.copy(loading = true, notice = null) }
        enqueue { control ->
            var refused = false
            try {
                if (control.change(id, entry, change) && path.size > 1 && path.last() == id) path.removeLast()
            } catch (_: WatchDeclinedException) {
                refused = true
            }
            // Co opravdu platí, řeknou hodinky: po každé změně se obrazovka načte znovu.
            load(control)
            if (refused) _state.update { it.copy(notice = REFUSED) }
        }
    }

    /** Jiná práce přes totéž spojení; druhé by na něj muselo čekat. */
    fun alongside(job: suspend (WatchControl) -> Unit) = enqueue(job)

    private suspend fun load(control: WatchControl) {
        val id = path.last()
        val screen = control.screen(id, language)
        if (path.last() == id) _state.value = WatchSettingsState(screen, loading = false)
    }

    private fun enqueue(job: suspend (WatchControl) -> Unit) {
        jobs.trySend(job)
        if (runner?.isActive != true) connect()
    }

    private fun connect() {
        runner = scope.launch {
            try {
                control { c -> launch { serve(c) }.join() }
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                fail(e)
            }
        }
        // Klepnutí, které přišlo, když se spojení zrovna zavíralo.
        runner?.invokeOnCompletion { e -> if (e == null) scope.launch { if (runner?.isActive != true && !jobs.isEmpty) connect() } }
    }

    /** Běží ve vlákně obrazovky; spojení samotné má vlastní. */
    private suspend fun serve(control: WatchControl) {
        while (true) {
            val job = withTimeoutOrNull(IDLE_MS) { jobs.receive() } ?: return
            if (!control.connected) {
                jobs.trySend(job)
                return
            }
            try {
                job(control)
            } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                fail(e)
            }
        }
    }

    private fun fail(e: Exception) {
        val text = if (e is WatchDeclinedException) e.message else GarminSyncFailures.uploadMessage(e)
        // Čekající klepnutí patřila obrazovce, která se nenačetla.
        do { val old = jobs.tryReceive() } while (old.isSuccess)
        _state.update { it.copy(loading = false, error = text ?: throw e) }
    }

    private companion object {
        const val IDLE_MS = 60_000L
        val REFUSED get() = tr("Hodinky změnu nepřijaly.", "The watch did not accept the change.")
    }
}
