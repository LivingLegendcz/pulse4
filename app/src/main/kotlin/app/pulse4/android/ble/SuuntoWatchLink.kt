package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import app.pulse4.brand.BrandException
import app.pulse4.brand.BrandProblem
import app.pulse4.brand.BrandSource
import app.pulse4.domain.runCatchingCancellable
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
    private const val MORE_MS = 3_000L
    private const val ASKS_ITSELF_MS = 8_000L
    private const val STEP_MS = 250L
    private const val SETTLE_MS = 1_000L

    /** Hodinky v dosahu. Jen při přidávání na obrazovce; na pozadí se čte rovnou ze známé adresy. */
    suspend fun find(context: Context): List<BrandSource> {
        val scanner = adapter(context).bluetoothLeScanner ?: throw off()
        val seen = Channel<Result<BrandSource>>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                val model = SuuntoGatt.modelName(result.scanRecord?.deviceName ?: result.device.name)
                val offers = result.scanRecord?.serviceUuids.orEmpty().any { it.uuid == SERVICE }
                if (model != null || offers) seen.trySend(Result.success(BrandSource(result.device.address, model ?: "Suunto")))
            }
            override fun onScanFailed(errorCode: Int) {
                seen.trySend(Result.failure(BrandException(BrandProblem.FAILED, "scan failed $errorCode")))
            }
        }
        val found = LinkedHashMap<String, BrandSource>()
        scanner.startScan(null, ScanSettings.Builder().setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY).build(), callback)
        try {
            withTimeoutOrNull(SCAN_MS) { seen.receive().getOrThrow() }?.let { found[it.id] = it }
            // Druhé hodinky v místnosti se ozvou hned po prvních.
            if (found.isNotEmpty()) withTimeoutOrNull(MORE_MS) { for (next in seen) next.getOrNull()?.let { found[it.id] = it } }
        } finally {
            runCatchingCancellable { scanner.stopScan(callback) }
        }
        return found.values.toList()
    }

    private fun off() = BrandException(BrandProblem.NOT_FOUND, "Bluetooth is off")
    private fun adapter(context: Context): BluetoothAdapter =
        context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled } ?: throw off()

    /** [use] s důvodem selhání pro kartu. Při vypnutém Bluetooth by Android každé párování hlásil jako chybějící. */
    suspend fun read(context: Context, address: String, interactive: Boolean, block: suspend (SuuntoTransport, listen: ((ByteArray) -> Unit) -> Unit) -> Unit) {
        val adapter = adapter(context)
        val device = adapter.getRemoteDevice(address)
        try {
            use(context, device, interactive, block)
        } catch (e: BleException) {
            val unpaired = adapter.isEnabled && device.bondState != BluetoothDevice.BOND_BONDED
            throw BrandException(if (unpaired) BrandProblem.SIGN_IN else BrandProblem.NOT_FOUND, "Suunto: ${e.message}", e)
        }
    }

    /**
     * Otevře spojení a předá ho [block] spolu s místem, kam se má napojit příjem oznámení. Ztráta spojení [block] ihned
     * přeruší. Párovat smí jen [interactive] čtení, kód na hodinkách musí někdo opsat.
     */
    private suspend fun use(context: Context, device: BluetoothDevice, interactive: Boolean, block: suspend (SuuntoTransport, listen: ((ByteArray) -> Unit) -> Unit) -> Unit) {
        val client = BleGattClient(context, device)
        try {
            client.connect(requireBond = !interactive)
            if (SERVICE !in client.discoverServices()) throw BrandException(BrandProblem.UNSUPPORTED, "Suunto: no known service")
            // Hodinky si o párování řeknou samy hned po spojení a do jeho konce nic jiného nepřijmou.
            if (interactive && device.bondState != BluetoothDevice.BOND_BONDED) pair(client, device)
            client.requireBonded()
            client.enableNotifications(SERVICE, NOTIFY, GarminGatt.CCCD)
            coroutineScope {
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
