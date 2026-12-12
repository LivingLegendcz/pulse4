package app.pulse4.android.ble

import app.pulse4.domain.runCatchingCancellable
import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothProfile
import android.bluetooth.BluetoothStatusCodes
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeout

/** Chyba Bluetooth spojení (odpojení, odmítnutá operace, vypršení času). */
class BleException(message: String) : RuntimeException(message)

object BlePermissions {
    /** Android 12+: BLUETOOTH_CONNECT je runtime oprávnění. Skenování dělá CompanionDeviceManager, BLUETOOTH_SCAN ani poloha netřeba. */
    val runtime: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    fun granted(ctx: Context): Boolean = runtime.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
}

/**
 * Tenká korutinová vrstva nad [BluetoothGatt]. Android dovolí jen jednu GATT operaci naráz, proto jsou všechny
 * operace serializované přes [opMutex] a každá čeká na svůj callback. Notifikace jdou do [notifications] v pořadí
 * příchodu, odpojení kanál uzavře.
 *
 * Všechna volání předpokládají udělené BLUETOOTH_CONNECT; [connect] ho ověří a jinak skončí [BleException].
 */
@SuppressLint("MissingPermission") // oprávnění ověřuje connect() přes BlePermissions.granted()
@Suppress("TooManyFunctions") // jedna funkce na GATT operaci
class BleGattClient(private val context: Context, private val device: BluetoothDevice) {
    private var gatt: BluetoothGatt? = null
    private val opMutex = Mutex()
    @Volatile private var pending: CompletableDeferred<Any?>? = null
    private val connected = CompletableDeferred<Unit>()

    val notifications = Channel<Pair<UUID, ByteArray>>(Channel.UNLIMITED)

    @Volatile var mtu: Int = DEFAULT_MTU
        private set

    @Volatile var isConnected: Boolean = false
        private set

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                isConnected = false
                val err = BleException("Spojení ukončeno (stav $status)")
                connected.completeExceptionally(err)
                pending?.completeExceptionally(err)
                notifications.close()
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) { pending?.complete(status) }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            pending?.complete(status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) { pending?.complete(status) }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) { pending?.complete(status) }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            pending?.complete(if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Android 12 a starší")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) pending?.complete(if (status == BluetoothGatt.GATT_SUCCESS) c.value else null)
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            notifications.trySend(c.uuid to value)
        }

        @Deprecated("Android 12 a starší")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) notifications.trySend(c.uuid to (c.value?.copyOf() ?: ByteArray(0)))
        }
    }

    @Suppress("ThrowsCount")
    suspend fun connect(timeoutMs: Long = CONNECT_TIMEOUT_MS) {
        if (!BlePermissions.granted(context)) throw BleException("Chybí oprávnění „Zařízení v okolí“ (BLUETOOTH_CONNECT)")
        gatt = device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw BleException("Nelze otevřít GATT spojení")
        try {
            withTimeout(timeoutMs) { connected.await() }
        } catch (@Suppress("SwallowedException") e: kotlinx.coroutines.TimeoutCancellationException) {
            close()
            throw BleException("Hodinky/senzor nejsou v dosahu (${timeoutMs / MS_PER_S} s)")
        }
    }

    suspend fun discoverServices(): List<UUID> {
        val g = requireGatt()
        val status = op { g.discoverServices() } as Int
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException("Průzkum služeb selhal (stav $status)")
        return g.services.map { it.uuid }
    }

    /** Vyšší MTU = méně paketů při stahování souborů. Odmítnutí není chyba, zůstane výchozí 23. */
    suspend fun requestMtu(wanted: Int): Int {
        val g = requireGatt()
        runCatchingCancellable { op { g.requestMtu(wanted) } }
        return mtu
    }

    @Suppress("ThrowsCount")
    suspend fun enableNotifications(service: UUID, characteristic: UUID, cccd: UUID) {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        if (!g.setCharacteristicNotification(c, true)) throw BleException("Nelze zapnout notifikace pro $characteristic")
        val d = c.getDescriptor(cccd) ?: throw BleException("Charakteristika $characteristic nemá CCCD")
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val status = op {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeDescriptor(d, value) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                d.value = value
                @Suppress("DEPRECATION")
                g.writeDescriptor(d)
            }
        } as Int
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException("Zápis CCCD selhal (stav $status)")
    }

    suspend fun write(service: UUID, characteristic: UUID, value: ByteArray, noResponse: Boolean = true) {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        val type = if (noResponse) BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE else BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
        val status = op {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                g.writeCharacteristic(c, value, type) == BluetoothStatusCodes.SUCCESS
            } else {
                @Suppress("DEPRECATION")
                c.writeType = type
                @Suppress("DEPRECATION")
                c.value = value
                @Suppress("DEPRECATION")
                g.writeCharacteristic(c)
            }
        } as Int
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException("Zápis selhal (stav $status)")
    }

    suspend fun read(service: UUID, characteristic: UUID): ByteArray? {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        return op { g.readCharacteristic(c) } as? ByteArray
    }

    fun hasService(uuid: UUID): Boolean = gatt?.getService(uuid) != null

    /** Párování (bond). Garmin hodinky ho vyžadují pro šifrované spojení; zobrazí kód na hodinkách. Stav ověřit záznamem. */
    fun ensureBond(): Boolean = device.bondState == BluetoothDevice.BOND_BONDED || device.createBond()

    fun close() {
        isConnected = false
        runCatchingCancellable { gatt?.disconnect() }
        runCatchingCancellable { gatt?.close() }
        gatt = null
        notifications.close()
    }

    private fun requireGatt(): BluetoothGatt = gatt ?: throw BleException("GATT není připojený")

    private fun characteristic(service: UUID, characteristic: UUID): BluetoothGattCharacteristic =
        requireGatt().getService(service)?.getCharacteristic(characteristic) ?: throw BleException("Chybí charakteristika $characteristic")

    private suspend fun op(start: () -> Boolean): Any? = opMutex.withLock {
        val d = CompletableDeferred<Any?>()
        pending = d
        try {
            if (!start()) throw BleException("Bluetooth operaci odmítl systém")
            withTimeout(OP_TIMEOUT_MS) { d.await() }
        } finally {
            pending = null
        }
    }

    companion object {
        const val DEFAULT_MTU = 23
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val OP_TIMEOUT_MS = 10_000L
        private const val MS_PER_S = 1000
    }
}
