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
import app.pulse4.domain.tr
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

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
        BluetoothDevice.BOND_BONDING -> BleException(tr(
            "Párování s hodinkami ještě není dokončené (potvrďte kód na hodinkách)",
            "Pairing with the watch is not finished yet (confirm the code on the watch)",
        ))
        else -> BleException(tr(
            "Hodinky nejsou spárované s telefonem; spojení by nebylo šifrované",
            "The watch is not paired with the phone; the connection would not be encrypted",
        ))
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

    @Volatile private var signal: CompletableDeferred<Int?>? = null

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

        override fun onReadRemoteRssi(g: BluetoothGatt, rssi: Int, status: Int) {
            signal?.complete(rssi.takeIf { status == BluetoothGatt.GATT_SUCCESS })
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
            fail(BleException(tr(
                "Zařízení posílá data rychleji, než je lze zpracovat; spojení ukončeno",
                "The device sends data faster than it can be processed; connection ended",
            )))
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
        if (!BlePermissions.granted(context)) throw BleException(tr(
            "Chybí oprávnění „Zařízení v okolí“ (BLUETOOTH_CONNECT)",
            "The “Nearby devices” permission is missing (BLUETOOTH_CONNECT)",
        ))
        if (requireBond) {
            BondPolicy.require(device.bondState)
            watchBondLoss()
        }
        @Suppress("DEPRECATION") // Android 17 přidává přetížení s BluetoothGattConnectionSettings; minSdk 28 vyžaduje tuto variantu.
        gatt = device.connectGatt(context, whenAvailable, callback, BluetoothDevice.TRANSPORT_LE)
            ?: throw BleException(tr("Nelze otevřít GATT spojení", "The GATT connection cannot be opened"))
        try {
            withTimeout(timeoutMs) { connected.await() }
        } catch (@Suppress("SwallowedException") e: kotlinx.coroutines.TimeoutCancellationException) {
            close()
            throw BleException(tr("Hodinky/senzor nejsou v dosahu (${timeoutMs / MS_PER_S} s)", "The watch/sensor is out of range (${timeoutMs / MS_PER_S} s)"))
        }
    }

    /**
     * Síla signálu zařízení v dBm; `null` = telefon ji teď nezměřil. Měří telefon sám, zařízení o tom neví, a na rozdíl od
     * ostatních operací nemusí čekat ve frontě.
     */
    suspend fun signal(): Int? {
        val answer = CompletableDeferred<Int?>().also { signal = it }
        return if (requireGatt().readRemoteRssi()) withTimeoutOrNull(SIGNAL_TIMEOUT_MS) { answer.await() } else null
    }

    suspend fun discoverServices(): List<UUID> {
        val g = requireGatt()
        val status = op(GattOpKind.DISCOVER_SERVICES) { g.discoverServices() } as Int
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException(tr("Průzkum služeb selhal (stav $status)", "Service discovery failed (status $status)"))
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
    suspend fun enableNotifications(service: UUID, characteristic: UUID, cccd: UUID, on: Boolean = true) {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        if (!g.setCharacteristicNotification(c, on)) throw BleException(tr(
            "Nelze zapnout notifikace pro $characteristic",
            "Notifications for $characteristic cannot be turned on",
        ))
        val d = c.getDescriptor(cccd) ?: throw BleException(tr("Charakteristika $characteristic nemá CCCD", "Characteristic $characteristic has no CCCD"))
        val value = if (on) BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE else BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE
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
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException(tr("Zápis CCCD selhal (stav $status)", "Writing the CCCD failed (status $status)"))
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
        if (status != BluetoothGatt.GATT_SUCCESS) throw BleException(tr("Zápis selhal (stav $status)", "Writing failed (status $status)"))
    }

    suspend fun read(service: UUID, characteristic: UUID): ByteArray? {
        val g = requireGatt()
        val c = characteristic(service, characteristic)
        return op(GattOpKind.READ_CHARACTERISTIC, characteristic) { g.readCharacteristic(c) } as? ByteArray
    }

    fun characteristics(service: UUID): List<UUID> = gatt?.getService(service)?.characteristics.orEmpty().map { it.uuid }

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
            if (device.bondState != BluetoothDevice.BOND_BONDING && !device.createBond()) throw BleException(tr("Systém odmítl zahájit párování", "The system refused to start pairing"))
            val state = withTimeoutOrNull(timeoutMs) { result.await() }
                ?: throw BleException(tr("Párování nebylo dokončeno do ${timeoutMs / MS_PER_S} s", "Pairing was not finished within ${timeoutMs / MS_PER_S} s"))
            BondPolicy.require(state)
        } finally {
            runCatchingCancellable { context.unregisterReceiver(receiver) }
        }
    }

    /** Zrušení bondu během spojení (uživatel hodinky odebral) = okamžitý konec, data dál neproudí. */
    private fun watchBondLoss() {
        val receiver = bondReceiver { state ->
            if (state != BluetoothDevice.BOND_BONDED) {
                fail(BleException(tr("Párování s hodinkami bylo zrušeno během spojení", "Pairing with the watch was cancelled during the connection")))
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

    private fun requireGatt(): BluetoothGatt = gatt ?: throw BleException(tr("GATT není připojený", "GATT is not connected"))

    private fun characteristic(service: UUID, characteristic: UUID): BluetoothGattCharacteristic =
        requireGatt().getService(service)?.getCharacteristic(characteristic) ?: throw BleException(tr("Chybí charakteristika $characteristic", "Characteristic $characteristic is missing"))

    private suspend fun op(kind: GattOpKind, target: UUID? = null, start: () -> Boolean): Any? = ops.run(kind, target, start)

    companion object {
        const val DEFAULT_MTU = 23
        const val CONNECT_TIMEOUT_MS = 20_000L
        const val OP_TIMEOUT_MS = 10_000L
        private const val SIGNAL_TIMEOUT_MS = 2_000L
        const val BOND_TIMEOUT_MS = 90_000L
        /** Při MTU 247 je to přes 0,5 MB nezpracovaných dat; běžná synchronizace čeká na potvrzení každé části. */
        const val MAX_PENDING_NOTIFICATIONS = 2048
        private const val MS_PER_S = 1000

        /** GATT_CONN_TIMEOUT, obecná chyba navázání a GATT_CONNECTION_TIMEOUT: protějšek se neozval. */
        private val NOT_REACHED = setOf(8, 133, 147)

        /** Stav zůstává v textu kvůli Diagnostice. */
        fun disconnectText(status: Int): String =
            if (status in NOT_REACHED) tr(
                "zařízení neodpovědělo, nejspíš je mimo dosah telefonu (stav $status).",
                "the device did not respond, it is probably out of the phone's range (status $status).",
            ) else tr("Spojení ukončeno (stav $status)", "Connection ended (status $status)")
    }
}
