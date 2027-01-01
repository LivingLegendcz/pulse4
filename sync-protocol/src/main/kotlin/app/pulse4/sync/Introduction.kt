package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Obsah zprávy [Kinds.CONTACT_INTRODUCTION]: prostředník seznamuje dva své kontakty. Oběma pošle [Step.ASK] jen se
 * jménem toho druhého; kdo souhlasí, vrátí svůj párovací kód ([Step.AGREE]). Až souhlasí oba, dostane každý kód toho
 * druhého ([Step.CARD]). Odmítnutí se neposílá, seznámení po [TTL_MS] samo skončí.
 */
@Serializable
data class Introduction(
    val step: Step,
    /** Náhodné označení seznámení, stejné pro oba. */
    val ref: String,
    val name: String? = null,
    val code: String? = null,
) {
    enum class Step { ASK, AGREE, CARD, CANCEL }

    fun encode(): String = Wire.json.encodeToString(this)

    /** Kód v [code]; `null`, když chybí nebo nejde přečíst. */
    fun contact(): PairingPayload? = code?.let { (Pairing.parse(it) as? PairingResult.Ok)?.payload }

    companion object {
        const val OBJECT_TYPE = "introduction"
        const val TTL_MS: Long = 30L * 24 * 3600 * 1000
        private val REF = Regex("[0-9a-f-]{36}")

        /** `null`, když zpráva nemá platný tvar nebo jí chybí, co její krok potřebuje. */
        fun parse(payload: String): Introduction? {
            val m = runCatchingCancellable { Wire.json.decodeFromString<Introduction>(payload) }.getOrNull()?.takeIf { REF.matches(it.ref) } ?: return null
            return when (m.step) {
                Step.ASK -> m.name?.let(ContactHello::cleanName)?.takeIf { it.isNotEmpty() }?.let { Introduction(m.step, m.ref, name = it) }
                Step.AGREE, Step.CARD -> Introduction(m.step, m.ref, code = m.code).takeIf { it.contact() != null }
                Step.CANCEL -> Introduction(m.step, m.ref)
            }
        }
    }
}
