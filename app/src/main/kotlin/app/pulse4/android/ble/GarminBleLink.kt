package app.pulse4.android.ble

import app.pulse4.domain.tr
import app.pulse4.garmin.ble.GarminGatt
import app.pulse4.garmin.ble.GattLink
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.launch

/**
 * [GattLink] nad skutečnými Garmin hodinkami: služba V2 (multi-link), notifikace z RX charakteristiky,
 * zápisy do TX charakteristiky jejím výchozím druhem zápisu. Velikost zápisu se odvozuje z vyjednaného MTU.
 */
class GarminBleLink private constructor(
    private val client: BleGattClient,
    val rxUuid: java.util.UUID,
    private val txUuid: java.util.UUID,
    val pairLabel: String,
    /** Druh zápisu podle vlastností TX charakteristiky (některé modely zápis bez odpovědi nenabízejí). */
    private val writeNoResponse: Boolean,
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

    override suspend fun write(packet: ByteArray) = client.write(GarminGatt.SERVICE_V2, txUuid, packet, noResponse = writeNoResponse)

    companion object {
        private const val RX_BUFFER = 256
        private const val ATT_OVERHEAD = 3
        private const val MIN_WRITE = 20
        private const val WANTED_MTU = 247

        /**
         * Připojí se jen k hodinkám s dokončeným párováním (šifrovaný bond), ověří transport a zapne notifikace.
         * Páry, na kterých mluví jiná aplikace ([busy], podle notifikační charakteristiky), zkouší až nakonec.
         */
        suspend fun open(
            client: BleGattClient,
            scope: CoroutineScope,
            busy: Set<java.util.UUID> = emptySet(),
            connect: suspend BleGattClient.() -> Unit = { connect(requireBond = true) },
        ): GarminBleLink {
            client.connect()
            val services = client.discoverServices()
            client.requireBonded()
            when (GarminGatt.transportOf(services)) {
                GarminGatt.Transport.V2_MULTILINK -> Unit
                GarminGatt.Transport.V1_UNSUPPORTED, GarminGatt.Transport.V0_UNSUPPORTED ->
                    throw BleException(tr(
                        "Tyto hodinky používají starší Garmin protokol, který pulse4 zatím neumí",
                        "This watch uses an older Garmin protocol that Pulse4 does not support yet",
                    ))
                GarminGatt.Transport.NOT_GARMIN -> throw BleException(tr(
                    "Zařízení nenabízí Garmin službu (je spárované s Garmin Connect?)",
                    "The device does not offer the Garmin service (is it paired with Garmin Connect?)",
                ))
            }
            val (rxChar, txChar) = GarminGatt.V2_PAIRS.sortedBy { it.first in busy }.firstOrNull { (r, t) ->
                client.hasCharacteristic(GarminGatt.SERVICE_V2, r) && client.hasCharacteristic(GarminGatt.SERVICE_V2, t)
            } ?: throw BleException(tr(
                "Garmin služba V2 neobsahuje žádný známý pár RX/TX charakteristik",
                "The Garmin V2 service contains no known pair of RX/TX characteristics",
            ))
            val label = "${rxChar.toString().substring(4, 8)}/${txChar.toString().substring(4, 8)}"
            client.requestMtu(WANTED_MTU)
            client.enableNotifications(GarminGatt.SERVICE_V2, rxChar, GarminGatt.CCCD)
            return GarminBleLink(client, rxChar, txChar, label, client.writesWithoutResponse(GarminGatt.SERVICE_V2, txChar), scope)
        }
    }
}
