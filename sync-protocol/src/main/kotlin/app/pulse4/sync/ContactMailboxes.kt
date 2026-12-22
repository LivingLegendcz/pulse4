package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Obsah zprávy [Kinds.CONTACT_MAILBOX]: schránky odesílatele v pořadí, v jakém do nich má kontakt ukládat. Prázdný
 * seznam = odesílatel už žádnou nemá. Pořadí zpráv určuje `objectVersion` obálky.
 */
@Serializable
data class ContactMailboxes(val mailboxes: List<String>) {
    fun encode(): String = Wire.json.encodeToString(this)

    companion object {
        const val OBJECT_TYPE = "mailbox"
        const val OBJECT_ID = "self"

        /** Víc schránek odesílatel nezkouší: každá nedostupná prodlužuje odesílání. */
        const val MAX = 4

        private val hash = Regex("[0-9a-f]{32}")

        fun isValidHash(text: String): Boolean = hash.matches(text)

        /** `null`, když zpráva nemá platný tvar. */
        fun parse(payload: String): ContactMailboxes? {
            val decoded = runCatchingCancellable { Wire.json.decodeFromString<ContactMailboxes>(payload) }.getOrNull() ?: return null
            val hashes = decoded.mailboxes.map { it.lowercase() }
            return ContactMailboxes(hashes.distinct().take(MAX)).takeIf { hashes.all(::isValidHash) }
        }
    }
}
