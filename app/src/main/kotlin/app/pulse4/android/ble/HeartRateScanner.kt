package app.pulse4.android.ble

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.HeartRateGatt
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Vlastní hledání pásu nebo hodinek pro ranní HRV (Android 12+, oprávnění „Zařízení v okolí“ s neverForLocation).
 *
 * Proč ne jen systémový dialog CompanionDeviceManageru: ten ukazuje jen zařízení, která právě vysílají reklamu se službou
 * 0x180D, a když nic nenajde, točí se bez vysvětlení. Hodinky připojené přes Garmin Connect nebo pás už jednou spárovaný
 * reklamu často nevysílají. Tady se proto k výsledkům hledání přidají i zařízení připojená a spárovaná s telefonem
 * a obrazovka po vypršení času poradí, co zkusit ([HrDeviceSearch.tips]).
 */
@SuppressLint("MissingPermission") // start() běží až po udělení BLUETOOTH_SCAN a BLUETOOTH_CONNECT (canScan)
class HeartRateScanner(context: Context) {
    private val ctx = context.applicationContext
    private val manager get() = ctx.getSystemService(BluetoothManager::class.java)
    private val found = LinkedHashMap<String, HrCandidate>()
    private val _candidates = MutableStateFlow<List<HrCandidate>>(emptyList())
    val candidates: StateFlow<List<HrCandidate>> get() = _candidates
    private val devices = HashMap<String, BluetoothDevice>()
    private var callback: ScanCallback? = null

    /** Objekt zařízení k adrese z [candidates] (zná typ adresy, takže první připojení je spolehlivější). */
    fun deviceFor(address: String): BluetoothDevice? = synchronized(found) { devices[address.uppercase()] }

    fun isBluetoothOn(): Boolean = runCatchingCancellable { manager?.adapter?.isEnabled == true }.getOrDefault(false)

    /** Spustí hledání; [anyDevice] = bez filtru služby. Vrací false, když hledat nejde (vypnutý Bluetooth, oprávnění). */
    fun start(anyDevice: Boolean): Boolean {
        stop()
        synchronized(found) { found.clear(); devices.clear() }
        publish()
        val adapter = manager?.adapter ?: return false
        if (!isBluetoothOn() || !canScan(ctx)) return false
        addKnownDevices()
        val scanner = adapter.bluetoothLeScanner ?: return false
        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) = onResult(result)
            override fun onBatchScanResults(results: MutableList<ScanResult>) = results.forEach(::onResult)
            override fun onScanFailed(errorCode: Int) = PLog.w(TAG) { "hledání selhalo: $errorCode" }
        }
        val filters = if (anyDevice) emptyList() else listOf(ScanFilter.Builder().setServiceUuid(ParcelUuid(HeartRateGatt.SERVICE)).build())
        val settings = ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build()
        return runCatchingCancellable { scanner.startScan(filters, settings, cb) }
            .onSuccess { callback = cb }
            .onFailure { PLog.w(TAG, it) { "startScan" } }
            .isSuccess
    }

    fun stop() {
        val cb = callback ?: return
        callback = null
        runCatchingCancellable { manager?.adapter?.bluetoothLeScanner?.stopScan(cb) }
    }

    private fun onResult(r: ScanResult) {
        val uuids = r.scanRecord?.serviceUuids.orEmpty()
        val source = if (ParcelUuid(HeartRateGatt.SERVICE) in uuids) HrCandidateSource.ADVERTISES_HR else HrCandidateSource.OTHER_NEARBY
        add(r.device, r.scanRecord?.deviceName, source, r.rssi)
    }

    /** Zařízení, která už telefon zná: připojená přes GATT (hodinky s Garmin Connect) a spárovaná BLE nebo dual. */
    private fun addKnownDevices() {
        val m = manager ?: return
        runCatchingCancellable { m.getConnectedDevices(BluetoothProfile.GATT) }.getOrNull().orEmpty()
            .forEach { add(it, null, HrCandidateSource.CONNECTED, null) }
        runCatchingCancellable { m.adapter.bondedDevices }.getOrNull().orEmpty()
            .filter { it.type == BluetoothDevice.DEVICE_TYPE_LE || it.type == BluetoothDevice.DEVICE_TYPE_DUAL }
            .forEach { add(it, null, HrCandidateSource.BONDED, null) }
    }

    private fun add(device: BluetoothDevice, advertisedName: String?, source: HrCandidateSource, rssi: Int?) {
        val name = advertisedName ?: runCatchingCancellable { device.name }.getOrNull()
        val key = device.address.uppercase()
        synchronized(found) {
            devices[key] = device
            found["$key|${source.name}"] = HrCandidate(device.address, name, source, rssi)
        }
        publish()
    }

    private fun publish() {
        _candidates.value = HrDeviceSearch.merge(synchronized(found) { found.values.toList() })
    }

    companion object {
        private const val TAG = "HrScan"

        /** Vlastní hledání jen od Androidu 12: starší verze by chtěly oprávnění k poloze, tam zůstává systémový dialog. */
        fun isAvailable(): Boolean = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S

        val permissions: Array<String> =
            if (isAvailable()) arrayOf(Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

        fun canScan(ctx: Context): Boolean =
            isAvailable() && permissions.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
    }
}
