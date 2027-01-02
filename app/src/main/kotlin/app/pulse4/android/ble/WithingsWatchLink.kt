package app.pulse4.android.ble

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.ParcelUuid
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.withings.watch.WithingsWatchAdvert
import app.pulse4.withings.watch.WithingsWatchKey
import app.pulse4.withings.watch.WppChannel
import app.pulse4.withings.watch.WppLink
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Hledání hodinek Withings v okolí. Vysílají z náhodné adresy, poznají se podle klíče ([WithingsWatchKey.matches]). */
@SuppressLint("MissingPermission") // volá se až po ověření HeartRateScanner.canScan
internal object WithingsWatchScanner {
    /** [others] = kolik jiných zařízení Withings bylo poblízku. */
    class Found(val device: BluetoothDevice?, val key: WithingsWatchKey?, val others: Int)

    /** [fast] hledá naplno, když uživatel čeká; na pozadí úsporněji. */
    suspend fun find(context: Context, keys: List<WithingsWatchKey>, fast: Boolean, timeoutMs: Long): Found {
        val scanner = context.getSystemService(BluetoothManager::class.java)?.adapter?.takeIf { it.isEnabled }?.bluetoothLeScanner
            ?: throw BleException(tr("Bluetooth je vypnutý", "Bluetooth is off"))
        val service = ParcelUuid.fromString(WithingsWatchAdvert.SERVICE)
        val seen = Channel<Result<ScanResult>>(Channel.UNLIMITED)
        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) { seen.trySend(Result.success(result)) }
            override fun onScanFailed(errorCode: Int) {
                seen.trySend(Result.failure(BleException(tr("Hledání hodinek selhalo (chyba $errorCode)", "Looking for the watch failed (error $errorCode)"))))
            }
        }
        val others = HashSet<String>()
        // Filtr je nutný i kvůli pozadí: bez něj Android při zhasnutém displeji nic nehlásí.
        scanner.startScan(
            listOf(ScanFilter.Builder().setServiceData(service, ByteArray(0)).build()),
            ScanSettings.Builder().setScanMode(if (fast) ScanSettings.SCAN_MODE_LOW_LATENCY else ScanSettings.SCAN_MODE_BALANCED).build(), callback,
        )
        try {
            return withTimeoutOrNull(timeoutMs) {
                var found: Found? = null
                while (found == null) {
                    val r = seen.receive().getOrThrow()
                    val data = r.scanRecord?.getServiceData(service) ?: continue
                    val key = keys.firstOrNull { it.matches(data) }
                    if (key == null) others += r.device.address else found = Found(r.device, key, others.size)
                }
                found
            } ?: Found(null, null, others.size)
        } finally {
            runCatchingCancellable { scanner.stopScan(callback) }
        }
    }

    /**
     * Hodinky Withings, které už s telefonem spojila jiná aplikace, nejspíš Withings. Takové se neohlašují, takže je [find]
     * nenajde, a zavření aplikace Withings spojení neukončí. Android ho ale umí mezi aplikacemi sdílet.
     */
    fun linked(context: Context): List<BluetoothDevice> = runCatchingCancellable {
        context.getSystemService(BluetoothManager::class.java).getConnectedDevices(BluetoothProfile.GATT)
            .filter(::isWatch)
    }.getOrDefault(emptyList())

    fun isWatch(d: BluetoothDevice): Boolean = NAMES.any { d.name.orEmpty().startsWith(it, ignoreCase = true) }

    private val NAMES = listOf("ScanWatch", "Withings")
}

/** [WppLink] nad skutečnými hodinkami Withings, po jednom z jejich kanálů. */
internal class WithingsWatchLink private constructor(private val client: BleGattClient, private val service: UUID, private val characteristic: UUID, scope: CoroutineScope) : WppLink {
    override val incoming = Channel<ByteArray>(BleGattClient.MAX_PENDING_NOTIFICATIONS)

    private val pump = scope.launch {
        try {
            for ((uuid, value) in client.notifications) if (uuid == characteristic) incoming.send(value)
            incoming.close(BleException(BleGattClient.disconnectText(0)))
        } catch (e: BleException) {
            incoming.close(e)
        }
    }

    override suspend fun write(frame: ByteArray) {
        frame.toList().chunked(client.mtu - ATT_OVERHEAD).forEach { client.write(service, characteristic, it.toByteArray()) }
    }

    /** Po kanálu si povídá i aplikace Withings: počká se, až domluví, aby se do jejích zpráv nevstoupilo uprostřed. */
    private suspend fun awaitQuiet() = withTimeoutOrNull(BUSY_MS) {
        while (withTimeoutOrNull(QUIET_MS) { incoming.receive() } != null) Unit
    } ?: throw BleException(tr("Hodinky právě synchronizuje aplikace Withings", "The Withings app is syncing the watch right now"))

    /** Přestane poslouchat. [unsubscribe] vrátí kanál do stavu, v jakém byl; spojení totiž dál drží jiná aplikace. */
    suspend fun leave(unsubscribe: Boolean) {
        pump.cancel()
        if (unsubscribe && client.isConnected) withContext(NonCancellable) {
            runCatchingCancellable { client.enableNotifications(service, characteristic, GarminGatt.CCCD, on = false) }
        }
    }

    companion object {
        private const val ATT_OVERHEAD = 3
        private const val WANTED_MTU = 512
        private const val QUIET_MS = 1_500L
        private const val BUSY_MS = 20_000L

        /** „WITH“ v UUID služby; zbytek se liší podle modelu. */
        private const val SERVICE_MARK = "5749-5448"

        /** Kde v UUID charakteristiky je číslice kanálu. */
        private const val INDEX_AT = 7

        /** [client] už musí být spojený. [shared] = spojení drží i jiná aplikace; odběr, který si zapnula, se jen sdílí. */
        suspend fun open(client: BleGattClient, channel: WppChannel, scope: CoroutineScope, shared: Boolean = false): WithingsWatchLink {
            val service = client.discoverServices().firstOrNull { SERVICE_MARK in it.toString() }
                ?: throw BleException(tr("Zařízení nenabízí službu hodinek Withings", "The device does not offer the Withings watch service"))
            val characteristic = client.characteristics(service).firstOrNull { it.toString()[INDEX_AT] == channel.digit }
                ?: throw BleException(tr("Tyto hodinky Withings Pulse4 číst neumí", "Pulse4 cannot read this Withings watch"))
            client.requestMtu(WANTED_MTU)
            val borrowed = shared && channel == WppChannel.BONDED
            if (borrowed) client.listen(service, characteristic) else client.enableNotifications(service, characteristic, GarminGatt.CCCD)
            return WithingsWatchLink(client, service, characteristic, scope).also { if (borrowed) it.awaitQuiet() }
        }
    }
}
