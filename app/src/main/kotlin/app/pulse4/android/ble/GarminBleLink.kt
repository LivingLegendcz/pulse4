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
class GarminBleLink private constructor(
    private val client: BleGattClient,
    private val rxUuid: java.util.UUID,
    private val txUuid: java.util.UUID,
    scope: CoroutineScope,
) : GattLink {
    private val rx = Channel<ByteArray>(RX_BUFFER) // omezeno; zdroj (BleGattClient) má vlastní horní mez

    override val incoming: ReceiveChannel<ByteArray> get() = rx

    override val maxWriteSize: Int get() = (client.mtu - ATT_OVERHEAD).coerceAtLeast(MIN_WRITE)

    init {
        scope.launch {
            try {
                for ((uuid, value) in client.notifications) if (uuid == rxUuid) rx.send(value)
                rx.close()
            } catch (e: BleException) {
                rx.close(e)
            }
        }
    }

    override suspend fun write(packet: ByteArray) = client.write(GarminGatt.SERVICE_V2, txUuid, packet, noResponse = true)

    companion object {
        private const val RX_BUFFER = 256
        private const val ATT_OVERHEAD = 3
        private const val MIN_WRITE = 20
        private const val WANTED_MTU = 247

        /**
         * Připojí se jen k hodinkám s dokončeným párováním (šifrovaný bond), ověří transport a zapne notifikace.
         * Vybere první dostupný pár charakteristik V2 (2810/2820, případně 2811/2821 nebo 2812/2822).
         * Bond se kontroluje před spojením, po průzkumu služeb (před první výměnou dat) a hlídá se po celou dobu.
         */
        suspend fun open(client: BleGattClient, scope: CoroutineScope): GarminBleLink {
            client.connect(requireBond = true)
            val services = client.discoverServices()
            client.requireBonded()
            when (GarminGatt.transportOf(services)) {
                GarminGatt.Transport.V2_MULTILINK -> Unit
                GarminGatt.Transport.V1_UNSUPPORTED, GarminGatt.Transport.V0_UNSUPPORTED ->
                    throw BleException("Tyto hodinky používají starší Garmin protokol, který pulse4 zatím neumí")
                GarminGatt.Transport.NOT_GARMIN -> throw BleException("Zařízení nenabízí Garmin službu (je spárované s Garmin Connect?)")
            }
            val (rxChar, txChar) = GarminGatt.V2_PAIRS.firstOrNull { (r, t) ->
                client.hasCharacteristic(GarminGatt.SERVICE_V2, r) && client.hasCharacteristic(GarminGatt.SERVICE_V2, t)
            } ?: throw BleException("Garmin služba V2 neobsahuje žádný známý pár RX/TX charakteristik")
            client.requestMtu(WANTED_MTU)
            client.enableNotifications(GarminGatt.SERVICE_V2, rxChar, GarminGatt.CCCD)
            return GarminBleLink(client, rxChar, txChar, scope)
        }
    }
}
