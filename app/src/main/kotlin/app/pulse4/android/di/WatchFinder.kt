package app.pulse4.android.di

import android.os.SystemClock
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminChannelBusyException
import app.pulse4.garmin.ble.GarminProtocolException
import app.pulse4.garmin.ble.WatchControl
import app.pulse4.garmin.ble.WatchDeclinedException
import app.pulse4.ui.SignalRadar
import app.pulse4.ui.SignalReading
import app.pulse4.ui.SignalTrack
import app.pulse4.withings.watch.WppException
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.withContext

/** Upozorní na hodinky zvukem nebo vibrací; zrušení je utiší. */
fun interface Ringer {
    suspend fun ring(onRinging: () -> Unit)
}

/** Měří sílu signálu, dokud spojení drží. */
internal suspend fun measureSignal(client: BleGattClient, onSignal: (Int) -> Unit) {
    while (true) {
        val dbm = client.signal()
        if (!client.isConnected) throw BleException(tr("Hodinky jsou mimo dosah", "The watch is out of range"))
        dbm?.let(onSignal)
        delay(SIGNAL_STEP_MS)
    }
}

/**
 * Rozezvoní hodinky jejich vlastním hledáním. Když ho odmítnou, zkusí standardní profil Bluetooth „Find Me“ (služba
 * 0x1802), pokud ho zařízení nabízí.
 */
class WatchRinger(private val control: WatchControl?, private val client: BleGattClient) : Ringer {
    val standard: Boolean get() = client.hasCharacteristic(ALERT_SERVICE, ALERT_LEVEL)

    override suspend fun ring(onRinging: () -> Unit) {
        PLog.i(TAG) { "ring: own=${control != null}, Find Me 0x1802=$standard" }
        try {
            (control ?: throw WatchDeclinedException("")).ring(onRinging)
        } catch (e: WatchDeclinedException) {
            if (!standard) throw e
            try {
                client.write(ALERT_SERVICE, ALERT_LEVEL, byteArrayOf(HIGH_ALERT))
                onRinging()
                delay(WatchControl.LONGEST_S * MS_PER_S)
            } finally {
                withContext(NonCancellable) { if (client.isConnected) client.write(ALERT_SERVICE, ALERT_LEVEL, byteArrayOf(0)) }
            }
        }
    }

    private companion object {
        const val TAG = "WatchFinder"
        const val HIGH_ALERT: Byte = 2
        const val MS_PER_S = 1_000L
        val ALERT_SERVICE: UUID = UUID.fromString("00001802-0000-1000-8000-00805f9b34fb")
        val ALERT_LEVEL: UUID = UUID.fromString("00002a06-0000-1000-8000-00805f9b34fb")
    }
}

/**
 * @param signal `null` = hodinky teď nejsou slyšet
 * @param track průběh signálu, zůstává i po ztrátě spojení
 * @param quiet tyhle hodinky (teď) rozezvonit nejde, jen měřit signál
 */
data class WatchFindState(
    val searching: Boolean = true,
    val signal: SignalReading? = null,
    val track: SignalTrack? = null,
    val ringing: Boolean = false,
    val quiet: Boolean = false,
    val problem: String? = null,
)

/**
 * Hledání hodinek: síla signálu a zvonění. Běží, dokud je otevřená obrazovka hledání; ztracené spojení zkouší znovu.
 *
 * @param ready ověří, že je co a jak hledat, jinak [BleException]
 * @param find jedno spojení: hlásí sílu signálu a předá, čím hodinky rozezvonit (`null` = nejde to)
 * @param rings dá se čekat, že hodinky zvonit umějí
 */
class WatchFinder(
    private val ready: suspend () -> Unit,
    private val rings: Boolean = true,
    private val find: suspend (onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit) -> Unit,
) {
    private val _state = MutableStateFlow(WatchFindState(quiet = !rings))
    val state: StateFlow<WatchFindState> get() = _state

    private val wanted = MutableStateFlow(false)

    fun ring(on: Boolean) {
        _state.update { it.copy(problem = null, ringing = it.ringing && on) }
        wanted.value = on
    }

    /** Volat z obrazovky; zrušení hodinky utiší a spojení zavře. */
    suspend fun run() {
        val radar = SignalRadar()
        _state.value = WatchFindState(quiet = !rings)
        wanted.value = true
        try {
            withContext(Dispatchers.IO) { ready() }
        } catch (e: BleException) {
            // Chybí hodinky, oprávnění nebo souhlas rodiče: další pokusy by na tom nic nezměnily.
            _state.value = WatchFindState(searching = false, quiet = !rings, problem = e.message)
            return
        }
        while (true) {
            try {
                find({ dbm -> radar.add(dbm, SystemClock.elapsedRealtime())?.let { r -> _state.update { it.copy(searching = false, signal = r, track = radar.track) } } }, ::serve)
            } catch (e: TimeoutCancellationException) {
                PLog.i(TAG) { "find: ${e.message}" }
            } catch (e: BleException) {
                PLog.i(TAG) { "find: ${e.message}" }
            } catch (e: GarminProtocolException) {
                PLog.i(TAG) { "find: ${e.message}" }
                if (e is GarminChannelBusyException) _state.update { it.copy(problem = GarminSyncFailures.uploadMessage(e)) }
            } catch (e: WppException) {
                PLog.i(TAG) { "find: ${e.message}" }
            }
            radar.reset()
            _state.update { it.copy(searching = false, signal = null, ringing = false) }
            delay(RETRY_MS)
        }
    }

    private suspend fun serve(ringer: Ringer?): Unit {
        _state.update { it.copy(quiet = ringer == null) }
        if (ringer == null) awaitCancellation()
        wanted.collectLatest { on -> if (on) ring(ringer) }
    }

    private suspend fun ring(ringer: Ringer) {
        try {
            ringer.ring { _state.update { it.copy(ringing = true) } }
        } catch (e: GarminProtocolException) {
            PLog.i(TAG) { "ring: ${e.message}" }
            _state.update { it.copy(problem = NOT_RINGING) }
        }
        _state.update { it.copy(ringing = false) }
        wanted.value = false
    }

    private companion object {
        const val TAG = "WatchFinder"
        const val RETRY_MS = 2_000L
        val NOT_RINGING get() = tr(
            "Hodinky se rozezvonit nepodařilo. Hledejte je podle signálu.",
            "The watch could not be made to ring. Look for it by the signal.",
        )
    }
}

private const val SIGNAL_STEP_MS = 500L
