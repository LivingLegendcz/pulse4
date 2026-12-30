package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.os.Build
import android.os.SystemClock
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.physio.HeartRateGatt
import app.pulse4.physio.HeartRateMeasurement
import app.pulse4.physio.HeartRateMeasurementParser
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/** Stav spojení se zařízením Heart Rate profilu. */
sealed interface HrConnectionState {
    data object Idle : HrConnectionState
    /** Hodinky zrovna čte synchronizace aplikace; spojí se hned po ní. */
    data object WaitingForWatch : HrConnectionState
    data object Connecting : HrConnectionState
    data object DiscoveringServices : HrConnectionState
    data class Connected(val deviceName: String?, val batteryPercent: Int? = null) : HrConnectionState
    data class Disconnected(val reason: String?) : HrConnectionState
    data class Failed(val reason: String) : HrConnectionState
}

/** Odkud ranní měření bere tep a časy mezi údery. */
interface HrSource {
    val state: StateFlow<HrConnectionState>
    val measurements: SharedFlow<HeartRateMeasurement>

    fun connect(device: PickedHrDevice)
    fun close()

    /** Ukončí spojení s čitelným důvodem chyby (např. vypršení času připojování). */
    fun failWithReason(reason: String)
}

/**
 * Tenký GATT klient pro standardní Heart Rate Service (0x180D): připojí se, zapne notifikace
 * Heart Rate Measurement (0x2A37) a parsuje je v [HeartRateMeasurementParser]. Po zapnutí notifikací
 * jednou přečte stav baterie (0x180F/0x2A19), pokud ji zařízení nabízí.
 *
 * Volající odpovídá za oprávnění (Android 12+: BLUETOOTH_CONNECT). Callbacky GATT běží na binder
 * vlákně; ven jdou jen přes thread-safe [StateFlow] / [SharedFlow].
 */
@SuppressLint("MissingPermission")
class HeartRateBleClient(context: Context) : HrSource {
    private val appContext = context.applicationContext
    private val _state = MutableStateFlow<HrConnectionState>(HrConnectionState.Idle)
    override val state: StateFlow<HrConnectionState> get() = _state
    private val _measurements = MutableSharedFlow<HeartRateMeasurement>(
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    override val measurements: SharedFlow<HeartRateMeasurement> get() = _measurements

    @Volatile private var gatt: BluetoothGatt? = null
    @Volatile private var deviceName: String? = null
    @Volatile private var closedByUser = false

    /** Bluetooth adaptér je k dispozici a zapnutý. */
    fun isBluetoothEnabled(): Boolean =
        appContext.getSystemService(BluetoothManager::class.java)?.adapter?.isEnabled == true

    override fun connect(device: PickedHrDevice) = if (device.device != null) connect(device.device, device.name) else connect(device.address, device.name)

    private fun connect(address: String, name: String?) {
        val adapter = appContext.getSystemService(BluetoothManager::class.java)?.adapter
        if (adapter == null) {
            _state.value = HrConnectionState.Failed(tr("Telefon nemá Bluetooth.", "This phone has no Bluetooth."))
            return
        }
        val device = runCatchingCancellable { adapter.getRemoteDevice(address) }.getOrNull()
        if (device == null) {
            _state.value = HrConnectionState.Failed(tr("Neplatná adresa zařízení, vyberte ho znovu.", "Invalid device address, choose the device again."))
            return
        }
        connect(device, name)
    }

    private fun connect(device: BluetoothDevice, name: String?) {
        close()
        closedByUser = false
        if (!isBluetoothEnabled()) {
            _state.value = HrConnectionState.Failed(tr("Bluetooth je vypnutý. Zapněte ho a zkuste to znovu.", "Bluetooth is off. Turn it on and try again."))
            return
        }
        deviceName = name ?: runCatchingCancellable { device.name }.getOrNull()
        _state.value = HrConnectionState.Connecting
        gatt = try {
            // Android 17 přidává connectGatt(BluetoothGattConnectionSettings, …); minSdk 28 potřebuje tuto variantu.
            @Suppress("DEPRECATION")
            device.connectGatt(appContext, false, callback, BluetoothDevice.TRANSPORT_LE)
        } catch (e: SecurityException) {
            PLog.w("HrBle", e) { "connectGatt bez oprávnění" }
            _state.value = HrConnectionState.Failed(tr("Chybí oprávnění pro Bluetooth (Zařízení v okolí).", "The Bluetooth permission (Nearby devices) is missing."))
            null
        }
    }

    override fun close() {
        closedByUser = true
        val g = gatt
        gatt = null
        if (g != null) {
            runCatchingCancellable { g.disconnect() }
            runCatchingCancellable { g.close() }
        }
        _state.value = HrConnectionState.Idle
    }

    override fun failWithReason(reason: String) {
        val g = gatt
        if (g != null) {
            fail(g, reason)
        } else {
            closedByUser = true
            _state.value = HrConnectionState.Failed(reason)
        }
    }

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (g !== gatt) return
            when (newState) {
                BluetoothProfile.STATE_CONNECTED -> {
                    _state.value = HrConnectionState.DiscoveringServices
                    runCatchingCancellable { g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
                    if (!g.discoverServices()) fail(g, tr("Nepodařilo se zjistit služby zařízení.", "Could not find out the device's services."))
                }
                BluetoothProfile.STATE_DISCONNECTED -> {
                    runCatchingCancellable { g.close() }
                    gatt = null
                    if (!closedByUser) {
                        _state.value = HrConnectionState.Disconnected(
                            if (status == BluetoothGatt.GATT_SUCCESS) null else tr("Spojení přerušeno (kód $status).", "Connection lost (code $status)."),
                        )
                    }
                }
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            if (g !== gatt) return
            val ch = g.getService(HeartRateGatt.SERVICE)?.getCharacteristic(HeartRateGatt.MEASUREMENT)
            if (status != BluetoothGatt.GATT_SUCCESS || ch == null) {
                fail(g, tr(
                    "Zařízení nenabízí službu Heart Rate (0x180D). U hodinek zapněte režim vysílání tepu.",
                    "The device does not offer the Heart Rate service (0x180D). On a watch, turn on heart rate broadcasting.",
                ))
                return
            }
            val cccd = ch.getDescriptor(HeartRateGatt.CCCD)
            if (!g.setCharacteristicNotification(ch, true) || cccd == null) {
                fail(g, tr("Nepodařilo se zapnout notifikace tepu.", "Could not turn on heart rate notifications."))
                return
            }
            if (!writeDescriptor(g, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)) {
                fail(g, tr("Nepodařilo se zapnout notifikace tepu.", "Could not turn on heart rate notifications."))
            }
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            if (g !== gatt || d.uuid != HeartRateGatt.CCCD) return
            if (status != BluetoothGatt.GATT_SUCCESS) {
                fail(g, tr("Zařízení odmítlo zapnout notifikace (kód $status).", "The device refused to turn on notifications (code $status)."))
                return
            }
            _state.value = HrConnectionState.Connected(deviceName)
            g.getService(HeartRateGatt.BATTERY_SERVICE)?.getCharacteristic(HeartRateGatt.BATTERY_LEVEL)?.let { battery ->
                runCatchingCancellable { g.readCharacteristic(battery) }
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
            handleChanged(g, ch, value)
        }

        @Deprecated("Android 12 a starší")
        override fun onCharacteristicChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                handleChanged(g, ch, ch.value ?: return)
            }
        }

        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            handleRead(g, ch, value, status)
        }

        @Deprecated("Android 12 a starší")
        override fun onCharacteristicRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                @Suppress("DEPRECATION")
                handleRead(g, ch, ch.value ?: return, status)
            }
        }
    }

    private fun handleChanged(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray) {
        if (g !== gatt || ch.uuid != HeartRateGatt.MEASUREMENT) return
        // Čas příchodu hned v callbacku: zpracování může zaostat a ranní HRV podle něj hledá chybějící údery (F-02).
        val receivedAtMs = SystemClock.elapsedRealtime()
        HeartRateMeasurementParser.parse(value)?.let { _measurements.tryEmit(it.copy(receivedAtMs = receivedAtMs)) }
    }

    private fun handleRead(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
        if (g !== gatt || ch.uuid != HeartRateGatt.BATTERY_LEVEL || status != BluetoothGatt.GATT_SUCCESS || value.isEmpty()) return
        val pct = (value[0].toInt() and 0xFF).takeIf { it in 0..100 }
        val cur = _state.value
        if (cur is HrConnectionState.Connected) _state.value = cur.copy(batteryPercent = pct)
    }

    private fun writeDescriptor(g: BluetoothGatt, d: BluetoothGattDescriptor, value: ByteArray): Boolean =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            d.value = value
            @Suppress("DEPRECATION")
            g.writeDescriptor(d)
        }

    private fun fail(g: BluetoothGatt, reason: String) {
        PLog.w("HrBle") { reason }
        _state.value = HrConnectionState.Failed(reason)
        closedByUser = true
        runCatchingCancellable { g.disconnect() }
        runCatchingCancellable { g.close() }
        if (gatt === g) gatt = null
    }
}
