package app.pulse4.sync

/**
 * Propojovací server přečtený z QR kódu někoho blízkého.
 *
 * @param mailbox schránka pro nedoručené zprávy, kterou nese QR kód serveru; párovací kód ji neobsahuje
 */
data class ScannedRelay(val address: RelayAddress, val mailbox: String?)

/** Čtení serveru z obou QR kódů, které může blízký člověk ukázat: svůj párovací kód, nebo „Sdílet připojení“. */
object RelayCode {
    fun read(text: String): ScannedRelay? {
        val config = RnsNodeQr.decodeAndValidate(text.trim()).getOrNull()?.takeIf { it.transport == RnsTransportType.TCP_CLIENT }
        if (config != null) return RelayAddress.of(config.host, config.port)?.let { ScannedRelay(it, config.propagationNode?.lowercase()) }
        val pairing = Pairing.parse(text.trim()) as? PairingResult.Ok
        return pairing?.payload?.relay?.let(RelayAddress::parse)?.let { ScannedRelay(it, mailbox = null) }
    }
}
