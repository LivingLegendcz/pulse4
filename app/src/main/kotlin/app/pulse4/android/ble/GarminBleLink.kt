package app.pulse4.android.ble

import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.garmin.ble.GattLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch

/**
 * [GattLink] nad skutečnými Garmin hodinkami: služba V2 (multi-link), notifikace z RX charakteristiky,
 * zápisy bez odpovědi do TX charakteristiky. Velikost zápisu se odvozuje z vyjednaného MTU.
 */
class GarminBleLink private constructor(private val client: BleGattClient, scope: CoroutineScope) : GattLink {
    private val rx = Channel<ByteArray>(Channel.UNLIMITED)

    override val incoming: ReceiveChannel<ByteArray> get() = rx

    override val maxWriteSize: Int get() = (client.mtu - ATT_OVERHEAD).coerceAtLeast(MIN_WRITE)

    init {
        scope.launch {
            for ((uuid, value) in client.notifications) if (uuid == GarminGatt.RX_NOTIFY_V2) rx.send(value)
            rx.close()
        }
    }

    override suspend fun write(packet: ByteArray) = client.write(GarminGatt.SERVICE_V2, GarminGatt.TX_WRITE_V2, packet, noResponse = true)

    companion object {
        private const val ATT_OVERHEAD = 3
        private const val MIN_WRITE = 20
        private const val WANTED_MTU = 247

        /** Připojí se, ověří transport a zapne notifikace. Vrací i nalezený typ transportu pro hlášení v UI. */
        suspend fun open(client: BleGattClient, scope: CoroutineScope): GarminBleLink {
            client.connect()
            val services = client.discoverServices()
            when (GarminGatt.transportOf(services)) {
                GarminGatt.Transport.V2_MULTILINK -> Unit
                GarminGatt.Transport.V1_UNSUPPORTED, GarminGatt.Transport.V0_UNSUPPORTED ->
                    throw BleException("Tyto hodinky používají starší Garmin protokol, který pulse4 zatím neumí")
                GarminGatt.Transport.NOT_GARMIN -> throw BleException("Zařízení nenabízí Garmin službu (je spárované s Garmin Connect?)")
            }
            client.requestMtu(WANTED_MTU)
            client.enableNotifications(GarminGatt.SERVICE_V2, GarminGatt.RX_NOTIFY_V2, GarminGatt.CCCD)
            return GarminBleLink(client, scope)
        }
    }
}
