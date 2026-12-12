package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import android.bluetooth.BluetoothManager
import android.content.Context
import app.pulse4.android.ble.BleException
import app.pulse4.android.ble.BleGattClient
import app.pulse4.android.ble.BlePermissions
import app.pulse4.android.data.toRow
import app.pulse4.ble.hr.BodySensorLocation
import app.pulse4.ble.hr.HeartRateGatt
import app.pulse4.ble.hr.HeartRateMeasurement
import app.pulse4.ble.hr.HrvProgress
import app.pulse4.ble.hr.HrvSession
import app.pulse4.ble.hr.HrvSessionMapper
import app.pulse4.ble.hr.HrvSessionResult
import app.pulse4.domain.Provider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Stav ranního měření pro UI. */
sealed interface HrvTestState {
    data object Idle : HrvTestState
    data class Connecting(val name: String?) : HrvTestState
    data class Measuring(val progress: HrvProgress, val location: BodySensorLocation?) : HrvTestState
    data class Done(val result: HrvSessionResult, val saved: Int) : HrvTestState
    data class Failed(val message: String) : HrvTestState
}

/**
 * Ranní měření HRV se standardním Bluetooth senzorem tepu (hrudní pás, Garmin/Polar/Coros v režimu „vysílat tep“).
 * Výsledek se uloží jako HRV (rMSSD) a průměrný tep s [Provider.BLE_SENSOR].
 */
class HrvTestService(private val context: Context, private val sl: ServiceLocator) {
    private val _state = MutableStateFlow<HrvTestState>(HrvTestState.Idle)
    val state: StateFlow<HrvTestState> get() = _state

    var address: String?
        get() = sl.settings.getRaw(K_ADDRESS)?.takeIf { it.isNotBlank() }
        private set(v) = sl.settings.put(K_ADDRESS, v ?: "")

    var sensorName: String?
        get() = sl.settings.getRaw(K_NAME)?.takeIf { it.isNotBlank() }
        private set(v) = sl.settings.put(K_NAME, v ?: "")

    fun remember(address: String, name: String?) {
        this.address = address
        sensorName = name
    }

    fun forget() {
        address = null
        sensorName = null
    }

    suspend fun measure(durationMs: Long = HrvSession.DEFAULT_DURATION_MS): HrvTestState = withContext(Dispatchers.IO) {
        val final = precondition()?.let { HrvTestState.Failed(it) } ?: run {
            val adapter = requireNotNull(context.getSystemService(BluetoothManager::class.java)?.adapter)
            _state.value = HrvTestState.Connecting(sensorName)
            val client = BleGattClient(context, adapter.getRemoteDevice(requireNotNull(address)))
            try {
                save(record(client, durationMs))
            } catch (e: BleException) {
                HrvTestState.Failed("Spojení se senzorem selhalo: ${e.message}")
            } finally {
                client.close()
            }
        }
        _state.value = final
        final
    }

    private fun precondition(): String? {
        val adapter = context.getSystemService(BluetoothManager::class.java)?.adapter
        return when {
            address == null -> "Senzor není spárovaný."
            !BlePermissions.granted(context) -> "Chybí oprávnění „Zařízení v okolí“."
            adapter == null || !adapter.isEnabled -> "Bluetooth je vypnutý."
            else -> null
        }
    }

    private suspend fun record(client: BleGattClient, durationMs: Long): HrvSessionResult {
        client.connect()
        client.discoverServices()
        if (!client.hasService(HeartRateGatt.SERVICE)) throw BleException("Zařízení nenabízí standardní službu tepu")
        val location = runCatchingCancellable { client.read(HeartRateGatt.SERVICE, HeartRateGatt.BODY_SENSOR_LOCATION) }.getOrNull()?.let(BodySensorLocation::parse)
        client.enableNotifications(HeartRateGatt.SERVICE, HeartRateGatt.MEASUREMENT, HeartRateGatt.CCCD)
        val session = HrvSession(durationMs)
        // Rezerva 60 s na výpadky kontaktu; měření se pak vyhodnotí z toho, co je.
        withTimeoutOrNull(durationMs + GRACE_MS) {
            var finished = false
            while (!finished) {
                val (uuid, value) = client.notifications.receiveCatching().getOrNull() ?: break
                val m = if (uuid == HeartRateGatt.MEASUREMENT) HeartRateMeasurement.parse(value) else null
                if (m != null) {
                    val p = session.onMeasurement(m, System.currentTimeMillis())
                    _state.value = HrvTestState.Measuring(p, location)
                    finished = p.finished
                }
            }
        }
        return session.result()
    }

    private fun save(result: HrvSessionResult): HrvTestState {
        val obs = HrvSessionMapper.toObservations(result, Provider.BLE_SENSOR, sl.settings.accountId, sl.settings.zoneId, sensorName)
        if (obs.isNotEmpty()) sl.db.observations().upsert(obs.map { it.toRow() })
        return if (result.hrv == null) {
            HrvTestState.Failed("Málo čistých úderů pro výpočet HRV. Zkontrolujte, že je pás navlhčený a dobře přiléhá.")
        } else {
            HrvTestState.Done(result, obs.size)
        }
    }

    fun reset() {
        _state.value = HrvTestState.Idle
    }

    private companion object {
        const val K_ADDRESS = "hrSensor.address"
        const val K_NAME = "hrSensor.name"
        const val GRACE_MS = 60_000L
    }
}
