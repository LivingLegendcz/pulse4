package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import app.pulse4.android.di.Ringer
import app.pulse4.android.di.WatchRinger
import app.pulse4.android.di.measureSignal
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Síla signálu hodinek, kterým Pulse4 nerozumí natolik, aby je ovládal. Když je drží aplikace výrobce, neohlašují se:
 * změří se její spojení. Jinak se měří, jak silně se hodinky samy ohlašují; nic se jim přitom neposílá.
 */
@SuppressLint("MissingPermission") // volající ověřuje HeartRateScanner.canScan
internal object WatchSignalSearch {
    private const val SILENCE_MS = 12_000L

    /** Běží, dokud jsou hodinky slyšet, potom skončí [BleException]. Zvonit umí jen standardní Find Me na otevřeném spojení. */
    suspend fun find(context: Context, isWatch: (address: String, name: String?) -> Boolean, onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit) {
        val manager = context.getSystemService(BluetoothManager::class.java)
        val linked = runCatchingCancellable { manager.getConnectedDevices(BluetoothProfile.GATT) }.getOrDefault(emptyList()).firstOrNull { isWatch(it.address, it.name) }
        if (linked == null) return listen(manager, isWatch, onSignal, ring)
        val client = BleGattClient(context, linked)
        try {
            client.connect()
            coroutineScope {
                launch { measureSignal(client, onSignal) }
                client.discoverServices()
                ring(WatchRinger(null, client).takeIf { it.standard })
            }
        } finally {
            client.close()
        }
    }

    private suspend fun listen(manager: BluetoothManager, isWatch: (String, String?) -> Boolean, onSignal: (Int) -> Unit, ring: suspend (Ringer?) -> Unit): Unit = coroutineScope {
        val scanner = manager.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val heard = Channel<Result<Int>>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            private var chosen: String? = null // druhé hodinky téže značky by signál míchaly

            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val address = result.device.address
                if (chosen?.let { it != address } ?: !isWatch(address, result.scanRecord?.deviceName ?: result.device.name)) return
                chosen = address
                heard.trySend(Result.success(result.rssi))
            }

            override fun onScanFailed(errorCode: Int) {
                heard.trySend(Result.failure(BleException(tr("Hledání hodinek selhalo (chyba $errorCode)", "Looking for the watch failed (error $errorCode)"))))
            }
        }
        launch { ring(null) }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try {
            while (true) {
                val next = withTimeoutOrNull(SILENCE_MS) { heard.receive() } ?: throw BleException(tr("Hodinky jsou mimo dosah", "The watch is out of range"))
                onSignal(next.getOrThrow())
            }
        } finally {
            runCatchingCancellable { scanner.stopScan(callback) }
        }
    }
}
