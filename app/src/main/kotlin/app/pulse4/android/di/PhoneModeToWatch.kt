package app.pulse4.android.di

import android.app.NotificationManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.content.ContextCompat
import app.pulse4.android.work.BoundedWakeLock
import app.pulse4.domain.PLog
import app.pulse4.garmin.ble.PhoneModeMirror
import app.pulse4.garmin.ble.PhoneModeState
import app.pulse4.garmin.ble.WatchControl
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Režim telefonu na hodinkách: když telefon začne omezovat upozornění (Nerušit, Spánek a další režimy, které Nerušit
 * zapínají), zapne se Nerušit i na hodinkách, a po skončení se zase vypne. Který režim to je, Android jiným aplikacím
 * neřekne. Změnu hlásí jen běžící aplikaci, proto přenos potřebuje zapnuté čtení hodinek, které proces drží.
 *
 * @param reachable má teď smysl to zkoušet
 * @param returned hodinky jsou zase na dosah
 * @param pass spojí se s hodinkami a zavolá [apply]
 */
class PhoneModeToWatch(
    private val context: Context,
    sl: ServiceLocator,
    prefix: String,
    private val reachable: () -> Boolean,
    private val returned: Flow<Boolean>,
    private val pass: suspend () -> Unit,
) {
    private val mirror = PhoneModeMirror(prefix, sl.settings::getRaw, sl.settings::put)
    private val _state = MutableStateFlow<PhoneModeState?>(null)
    val state: StateFlow<PhoneModeState?> get() = _state

    private val asked = Channel<Unit>(Channel.CONFLATED)
    private val turn = Mutex()
    private val wakeLock = BoundedWakeLock("pulse4:phone-mode")
    private val changed = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            wakeLock.hold(context.applicationContext, WAKE_MS)
            asked.trySend(Unit)
        }
    }

    private fun phoneQuiet(): Boolean = when (context.getSystemService(NotificationManager::class.java)?.currentInterruptionFilter) {
        null, NotificationManager.INTERRUPTION_FILTER_ALL, NotificationManager.INTERRUPTION_FILTER_UNKNOWN -> false
        else -> true
    }

    /** Je co vyřídit, nebo se ještě neví, jestli to hodinky umí? */
    val due get() = mirror.due(phoneQuiet()) || mirror.state().run { enabled && !ready && problem == null }

    /** Zapnout a vypnout; vypnutí vrátí i to, co telefon na hodinkách zapnul. Volat mimo hlavní vlákno. */
    fun enable(on: Boolean) {
        mirror.enabled = on
        refresh()
        asked.trySend(Unit)
    }

    fun refresh() {
        _state.value = mirror.state()
    }

    fun forget() {
        mirror.forget()
        refresh()
    }

    /** Ověří volbu v hodinkách a srovná ji s telefonem přes už otevřené spojení. */
    suspend fun apply(control: WatchControl) = applying { mirror.apply(control, ::phoneQuiet) }

    /** Totéž pro hodinky, které se neovládají nabídkou, viz [PhoneModeMirror.settle]. */
    suspend fun apply(now: Boolean?, set: suspend (Boolean) -> Unit) = applying { mirror.settle(now, ::phoneQuiet, set) }

    private suspend fun applying(block: suspend () -> Unit) = turn.withLock {
        try {
            block()
        } finally {
            refresh()
        }
        PLog.i(TAG) { "phone quiet=${phoneQuiet()}, ${_state.value}" }
    }

    /** Běží po celý život procesu; bez zapnuté volby jen čeká. */
    suspend fun run(): Unit = coroutineScope {
        refresh()
        ContextCompat.registerReceiver(context, changed, IntentFilter(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            // Změna, která přišla, když byly hodinky mimo dosah, se vyřídí po jejich návratu.
            launch { returned.collect { if (it) asked.trySend(Unit) } }
            var failures = 0
            while (true) {
                val wait = RETRY_MS.getOrNull(failures - 1)
                if (wait == null) asked.receive() else withTimeoutOrNull(wait) { asked.receive() }
                delay(SETTLE_MS) // režimy telefonu se často přepnou dvakrát po sobě
                if (!reachable() || !mirror.due(phoneQuiet())) {
                    failures = 0
                    continue
                }
                wakeLock.hold(context, WAKE_MS)
                failures = try {
                    pass()
                    0
                } catch (@Suppress("TooGenericExceptionCaught") e: Exception) {
                    currentCoroutineContext().ensureActive() // vypršení lhůty smyčku neukončí, zrušení ano
                    PLog.w(TAG, e) { "phone mode not passed to the watch" }
                    failures + 1
                }
                wakeLock.release()
            }
        } finally {
            context.unregisterReceiver(changed)
        }
    }

    private companion object {
        const val TAG = "PhoneMode"
        const val SETTLE_MS = 3_000L
        const val WAKE_MS = 60_000L
        val RETRY_MS = listOf(30_000L, 2 * 60_000L, 10 * 60_000L)
    }
}
