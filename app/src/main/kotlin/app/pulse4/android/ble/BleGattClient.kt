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
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.ContextCompat
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout

/** Chyba Bluetooth spojení (odpojení, odmítnutá operace, vypršení času). */
class BleException(message: String) : RuntimeException(message)

/**
 * Pravidlo zabezpečení spojení s hodinkami: zdravotní data se vyměňují jen se zařízením, jehož párování (bond)
 * je dokončené. Bond znamená uložený klíč LTK, kterým Android spojení šifruje. Dokud bond není hotový (stav
 * BONDING) nebo neexistuje (NONE), linka může být nešifrovaná a synchronizace musí skončit.
 */
object BondPolicy {
    fun violation(bondState: Int): BleException? = when (bondState) {
        BluetoothDevice.BOND_BONDED -> null
        BluetoothDevice.BOND_BONDING -> BleException("Párování s hodinkami ještě není dokončené (potvrďte kód na hodinkách)")
        else -> BleException("Hodinky nejsou spárované s telefonem; spojení by nebylo šifrované")
    }

    fun require(bondState: Int) {
        violation(bondState)?.let { throw it }
    }
}

object BlePermissions {
    /** Android 12+: BLUETOOTH_CONNECT je runtime oprávnění. Skenování dělá CompanionDeviceManager, BLUETOOTH_SCAN ani poloha netřeba. */
    val runtime: Array<String> = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) arrayOf(Manifest.permission.BLUETOOTH_CONNECT) else emptyArray()

    fun granted(ctx: Context): Boolean = runtime.all { ContextCompat.checkSelfPermission(ctx, it) == PackageManager.PERMISSION_GRANTED }
}

/**
 * Tenká korutinová vrstva nad [BluetoothGatt]. Android dovolí jen jednu GATT operaci naráz, proto jsou všechny
 * operace serializované přes [GattOpRunner] a každá čeká na svůj callback. Notifikace jdou do [notifications] v pořadí
 * příchodu, odpojení kanál uzavře.
 *
 * Všechna volání předpokládají udělené BLUETOOTH_CONNECT; [connect] ho ověří a jinak skončí [BleException].
 */
@SuppressLint("MissingPermission") // oprávnění ověřuje connect() přes BlePermissions.granted()
@Suppress("TooManyFunctions") // jedna funkce na GATT operaci
class BleGattClient(private val context: Context, private val device: BluetoothDevice) {
    private var gatt: BluetoothGatt? = null
    private val ops = GattOpRunner(OP_TIMEOUT_MS, isClosed = { closed }, onStuck = ::fail)
    private val pending get() = ops.slot
    private val connected = CompletableDeferred<Unit>()
    @Volatile private var onLinked: () -> Unit = {}

    /** Omezená fronta: zahlcení notifikacemi spojení ukončí místo neomezeného růstu paměti. */
    val notifications = Channel<Pair<UUID, ByteArray>>(MAX_PENDING_NOTIFICATIONS)

    private var bondWatcher: BroadcastReceiver? = null

    @Volatile var mtu: Int = DEFAULT_MTU
        private set

    @Volatile var isConnected: Boolean = false
        private set
    @Volatile private var closed: Boolean = false

    private val callback = object : BluetoothGattCallback() {
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) {
            if (newState == BluetoothProfile.STATE_CONNECTED && status == BluetoothGatt.GATT_SUCCESS) {
                isConnected = true
                onLinked()
                connected.complete(Unit)
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED || status != BluetoothGatt.GATT_SUCCESS) {
                fail(BleException(disconnectText(status)))
            }
        }

        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) {
            pending.complete(GattOpKind.DISCOVER_SERVICES, null, status)
        }

        override fun onMtuChanged(g: BluetoothGatt, newMtu: Int, status: Int) {
            // MTU platí, i když o ni nikdo nežádal (Android 14+ ji po připojení vyjedná sám); operaci dokončí jen žádost.
            if (status == BluetoothGatt.GATT_SUCCESS) mtu = newMtu
            pending.complete(GattOpKind.REQUEST_MTU, null, status)
        }

        override fun onDescriptorWrite(g: BluetoothGatt, d: BluetoothGattDescriptor, status: Int) {
            pending.complete(GattOpKind.WRITE_DESCRIPTOR, d.characteristic?.uuid, status)
        }

        override fun onCharacteristicWrite(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            pending.complete(GattOpKind.WRITE_CHARACTERISTIC, c.uuid, status)
        }

        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray, status: Int) {
            pending.complete(GattOpKind.READ_CHARACTERISTIC, c.uuid, if (status == BluetoothGatt.GATT_SUCCESS) value else null)
        }

        @Deprecated("Android 12 a starší")
        @Suppress("DEPRECATION")
        override fun onCharacteristicRead(g: BluetoothGatt, c: BluetoothGattCharacteristic, status: Int) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
                pending.complete(GattOpKind.READ_CHARACTERISTIC, c.uuid, if (status == BluetoothGatt.GATT_SUCCESS) c.value else null)
            }
        }

        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic, value: ByteArray) {
            notify(c.uuid, value)
        }

        @Deprecated("Android 12 a starší")
        @Suppress("DEPRECATION")
        override fun onCharacteristicChanged(g: BluetoothGatt, c: BluetoothGattCharacteristic) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) notify(c.uuid, c.value?.copyOf() ?: ByteArray(0))
        }
    }

    private fun notify(uuid: UUID, value: ByteArray) {
        if (!notifications.trySend(uuid to value).isSuccess && !closed) {
            fail(BleException("Zařízení posílá data rychleji, než je lze zpracovat; spojení ukončeno"))
            runCatchingCancellable { gatt?.disconnect() }
        }
    }

    private fun fail(err: BleException) {
        closed = true
        isConnected = false
        connected.completeExceptionally(err)
        pending.fail(err)
        notifications.close(err)
    }

    /**
     * @param whenAvailable nečekat jen na zařízení v dosahu: spojit se, jakmile se objeví (do [timeoutMs]).
     * @param onLinked zavolá se přímo z hlášení systému o spojení, dokud telefon ještě nemůže znovu usnout.
     */
    @Suppress("ThrowsCount")
    suspend fun connect(
        timeoutMs: Long = CONNECT_TIMEOUT_MS,
        requireBond: Boolean = false,
        whenAvailable: Boolean = false,
        onLinked: () -> Unit = {},
    ) {
        this.onLinked = onLinked
        if (!BlePermissions.granted(context)) throw BleException("Chybí oprávnění „Zařízení v okolí“ (BLUETOOTH_CONNECT)")
        if (requireBond) {
            BondPolicy.require(device.bondState)
            watchBondLoss()
        }
        @Suppress("DEPRECATION") // Android 17 přidává přetížení s BluetoothGattConnectionSettings; minSdk 28 vyžaduje tuto variantu.
        gatt = device.connectGatt(context, whenAvailable, callback, BluetoothDevice.TRANSPORT_LE)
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
        val status = op(GattOpKind.DISCOVER_SERVICES) { g.discoverServices() } as Int
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException("Průzkum služeb selhal (stav $status)")
        return g.services.map { it.uuid }
    }

    /** Vyšší MTU = méně paketů při stahování souborů. Odmítnutí není chyba, zůstane výchozí 23. */
    suspend fun requestMtu(wanted: Int): Int {
        val g = requireGatt()
        runCatchingCancellable { op(GattOpKind.REQUEST_MTU) { g.requestMtu(wanted) } }
        return mtu
    }

    /**
     * Požádá jen telefon, aby pulse4 předával notifikace charakteristiky, které si u zařízení zapnula jiná aplikace.
     * Do zařízení se nic nezapíše (na rozdíl od [enableNotifications]). `false` = zařízení charakteristiku nemá.
     */
    fun listen(service: UUID, characteristic: UUID): Boolean {
        val c = requireGatt().getService(service)?.getCharacteristic(characteristic) ?: return false
        return requireGatt().setCharacteristicNotification(c, true)
    }

    @Suppress("ThrowsCount")
    suspend fun enableNotifications(service: UUID, characteristic: UUID, cccd: UUID) {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        if (!g.setCharacteristicNotification(c, true)) throw BleException("Nelze zapnout notifikace pro $characteristic")
        val d = c.getDescriptor(cccd) ?: throw BleException("Charakteristika $characteristic nemá CCCD")
        val value = BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
        val status = op(GattOpKind.WRITE_DESCRIPTOR, characteristic) {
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
        val status = op(GattOpKind.WRITE_CHARACTERISTIC, characteristic) {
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
        return op(GattOpKind.READ_CHARACTERISTIC, characteristic) { g.readCharacteristic(c) } as? ByteArray
    }

    fun hasCharacteristic(service: UUID, characteristic: UUID): Boolean =
        gatt?.getService(service)?.getCharacteristic(characteristic) != null

    /**
     * Výchozí druh zápisu charakteristiky, jak ho určuje Android: bez odpovědi jen tehdy, když to charakteristika
     * nabízí. Modely hodinek se v tom liší, proto se druh zápisu nevnucuje.
     */
    fun writesWithoutResponse(service: UUID, characteristic: UUID): Boolean =
        (characteristic(service, characteristic).properties and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0

    /** Aktuální stav párování ověřený pravidlem [BondPolicy]; volat před výměnou dat. */
    fun requireBonded() = BondPolicy.require(device.bondState)

    /**
     * Zajistí dokončený bond: pokud chybí, vyžádá párování (hodinky zobrazí kód) a počká na výsledek.
     * Skončí [BleException], když uživatel párování odmítne, vyprší čas, nebo systém párování nedokončí.
     */
    @Suppress("ThrowsCount")
    suspend fun awaitBond(timeoutMs: Long = BOND_TIMEOUT_MS) {
        if (device.bondState == BluetoothDevice.BOND_BONDED) return
        val result = CompletableDeferred<Int>()
        val receiver = bondReceiver { state -> if (state == BluetoothDevice.BOND_BONDED || state == BluetoothDevice.BOND_NONE) result.complete(state) }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        try {
            // Stav se mohl změnit mezi první kontrolou a registrací přijímače.
            if (device.bondState == BluetoothDevice.BOND_BONDED) return
            if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) throw BleException("Systém odmítl zahájit párování")
            val state = kotlinx.coroutines.withTimeoutOrNull(timeoutMs) { result.await() }
                ?: throw BleException("Párování nebylo dokončeno do ${timeoutMs / MS_PER_S} s")
            BondPolicy.require(state)
        } finally {
            runCatchingCancellable { context.unregisterReceiver(receiver) }
        }
    }

    /** Zrušení bondu během spojení (uživatel hodinky odebral) = okamžitý konec, data dál neproudí. */
    private fun watchBondLoss() {
        val receiver = bondReceiver { state ->
            if (state != BluetoothDevice.BOND_BONDED) {
                fail(BleException("Párování s hodinkami bylo zrušeno během spojení"))
                runCatchingCancellable { gatt?.disconnect() }
            }
        }
        ContextCompat.registerReceiver(context, receiver, IntentFilter(BluetoothDevice.ACTION_BOND_STATE_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED)
        bondWatcher = receiver
    }

    private fun bondReceiver(onState: (Int) -> Unit) = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val d: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
            }
            if (d?.address.equals(device.address, ignoreCase = true)) onState(intent.getIntExtra(BluetoothDevice.EXTRA_BOND_STATE, BluetoothDevice.ERROR))
        }
    }

    fun close() {
        closed = true
        bondWatcher?.let { r -> runCatchingCancellable { context.unregisterReceiver(r) } }
        bondWatcher = null
        isConnected = false
        runCatchingCancellable { gatt?.disconnect() }
        runCatchingCancellable { gatt?.close() }
        gatt = null
        notifications.close()
    }

    private fun requireGatt(): BluetoothGatt = gatt ?: throw BleException("GATT není připojený")

    private fun characteristic(service: UUID, characteristic: UUID): BluetoothGattCharacteristic =
        requireGatt().getService(service)?.getCharacteristic(characteristic) ?: throw BleException("Chybí charakteristika $characteristic")

    private suspend fun op(kind: GattOpKind, target: UUID? = null, start: () -> Boolean): Any? = ops.run(kind, target, start)

    companion object {
        const val DEFAULT_MTU = 23
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val OP_TIMEOUT_MS = 10_000L
        const val BOND_TIMEOUT_MS = 90_000L
        /** Při MTU 247 je to přes 0,5 MB nezpracovaných dat; běžná synchronizace čeká na potvrzení každé části. */
        const val MAX_PENDING_NOTIFICATIONS = 2048
        private const val MS_PER_S = 1000

        /** GATT_CONN_TIMEOUT, obecná chyba navázání a GATT_CONNECTION_TIMEOUT: protějšek se neozval. */
        private val NOT_REACHED = setOf(8, 133, 147)

        /** Stav zůstává v textu kvůli Diagnostice. */
        fun disconnectText(status: Int): String =
            if (status in NOT_REACHED) "zařízení neodpovědělo, nejspíš je mimo dosah telefonu (stav $status)." else "Spojení ukončeno (stav $status)"
    }
}
