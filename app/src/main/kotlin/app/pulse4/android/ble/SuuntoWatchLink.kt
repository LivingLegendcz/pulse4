package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.suunto.ble.SuuntoGatt
import app.pulse4.suunto.ble.SuuntoTransport
import java.util.UUID
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** Hledání a spojení s hodinkami Suunto. Hodinky drží jediné spárování: buď s Pulse4, nebo s aplikací Suunto. */
@SuppressLint("MissingPermission") // hledání až po ověření HeartRateScanner.canScan, spojení po BlePermissions.granted
internal object SuuntoWatchLink {
    private val SERVICE: UUID = UUID.fromString(SuuntoGatt.SERVICE)
    private val WRITE: UUID = UUID.fromString(SuuntoGatt.WRITE)
    private val NOTIFY: UUID = UUID.fromString(SuuntoGatt.NOTIFY)
    private const val SCAN_MS = 30_000L
    private const val ASKS_ITSELF_MS = 8_000L
    private const val STEP_MS = 250L
    private const val SETTLE_MS = 1_000L

    class Found(val device: BluetoothDevice, val model: String)

    /** První hodinky v dosahu. Jen při přidávání na obrazovce; na pozadí se čte rovnou ze známé adresy. */
    suspend fun find(context: Context): Found? {
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val seen = Channel<Result<Found>>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val model = SuuntoGatt.modelName(result.scanRecord?.deviceName ?: result.device.name)
                val offers = result.scanRecord?.serviceUuids.orEmpty().any { it.uuid == SERVICE }
                if (model != null || offers) seen.trySend(Result.success(Found(result.device, model ?: "Suunto")))
            }
            override fun onScanFailed(errorCode: Int) {
                seen.trySend(Result.failure(BleException(tr("Hledání hodinek selhalo (chyba $errorCode)", "Looking for the watch failed (error $errorCode)"))))
            }
        }
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try {
            return withTimeoutOrNull(SCAN_MS) { seen.receive().getOrThrow() }
        } finally {
            runCatchingCancellable { scanner.stopScan(callback) }
        }
    }

    /**
     * Otevře spojení a předá ho [block] spolu s místem, kam se má napojit příjem oznámení. Ztráta spojení [block] ihned
     * přeruší. Párovat smí jen [interactive] čtení, kód na hodinkách musí někdo opsat.
     */
    suspend fun <T> use(context: Context, device: BluetoothDevice, interactive: Boolean, block: suspend (SuuntoTransport, listen: ((ByteArray) -> Unit) -> Unit) -> T): T {
        val client = BleGattClient(context, device)
        try {
            client.connect(requireBond = !interactive)
            if (SERVICE !in client.discoverServices()) throw BleException(tr("Tyto hodinky Suunto Pulse4 číst neumí", "Pulse4 cannot read this Suunto watch"))
            // Hodinky si o párování řeknou samy hned po spojení a do jeho konce nic jiného nepřijmou.
            if (interactive && device.bondState != BluetoothDevice.BOND_BONDED) pair(client, device)
            client.requireBonded()
            client.enableNotifications(SERVICE, NOTIFY, GarminGatt.CCCD)
            return coroutineScope {
                var listener: (ByteArray) -> Unit = {}
                val pump = launch { for ((uuid, value) in client.notifications) if (uuid == NOTIFY) listener(value) }
                try {
                    block(
                        { data -> data.toList().chunked(client.mtu - ATT_OVERHEAD).forEach { client.write(SERVICE, WRITE, it.toByteArray()) } },
                        { listener = it },
                    )
                } finally {
                    pump.cancel()
                }
            }
        } finally {
            client.close()
        }
    }

    private suspend fun pair(client: BleGattClient, device: BluetoothDevice) {
        withTimeoutOrNull(ASKS_ITSELF_MS) { while (device.bondState == BluetoothDevice.BOND_NONE) delay(STEP_MS) }
        client.awaitBond()
        delay(SETTLE_MS) // než se spojení zašifruje
    }

    private const val ATT_OVERHEAD = 3
}
