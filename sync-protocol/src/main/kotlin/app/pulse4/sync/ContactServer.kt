package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Obsah zprávy [Kinds.CONTACT_SERVER]: domluva dvou kontaktů na propojovacím serveru jen pro ně dva.
 *
 * [Step.OFFER] a odpověď jdou dosavadním serverem. Zkouška [Step.TEST] jde jen přes nový: kdo ji dostane, ví, že cesta
 * k němu funguje, a řekne to protějšku v [heard]. Teprve pak protějšek začne přes nový server posílat ostatní data.
 */
@Serializable
data class ContactServer(
    val step: Step,
    /** `host:port` */
    val server: String,
    /** Verze nabídky, ke které zpráva patří. */
    val ref: Long,
    /** Schránka dosažitelná přes tento server, kterou si příjemce může přidat. */
    val mailbox: String? = null,
    /** Zkouška od příjemce už dorazila. */
    val heard: Boolean = false,
    /** Odesílatel už má přechod hotový, další zkoušku nepotřebuje. */
    val done: Boolean = false,
) {
    enum class Step { OFFER, ACCEPT, DECLINE, TEST }

    fun encode(): String = Wire.json.encodeToString(this)

    companion object {
        const val OBJECT_TYPE = "server"
        const val OBJECT_ID = "pair"

        /** `null`, když zpráva nemá platný tvar nebo server není dosažitelný z internetu. */
        fun parse(payload: String): ContactServer? {
            val decoded = runCatchingCancellable { Wire.json.decodeFromString<ContactServer>(payload) }.getOrNull() ?: return null
            val address = RelayAddress.parse(decoded.server)?.takeUnless { it.onlyAtHome } ?: return null
            val mailbox = decoded.mailbox?.lowercase()?.takeIf(ContactMailboxes::isValidHash)
            return decoded.copy(server = address.toString(), mailbox = mailbox).takeIf { it.ref > 0L }
        }
    }
}
