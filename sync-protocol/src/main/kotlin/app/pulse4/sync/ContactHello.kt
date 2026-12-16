package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Obsah zprávy [Kinds.CONTACT_HELLO]: veřejný klíč a jméno odesílatele, stejné jako v jeho QR kódu. */
@Serializable
data class ContactHelloPayload(val v: Int = ContactHello.FORMAT, val pub: String, val name: String)

/** Zpráva od odesílatele, který není mezi kontakty, jak ji vyhodnotí přijímající telefon (H2-01). */
sealed interface StrangerMessage {
    /** Adresa odesílatele (lxmf.delivery, malými písmeny); u [Unknown] jen jeho tvrzení. */
    val address: String

    /** Ověřený pozdrav: podpis prošel klíčem z pozdravu a adresa odesílatele je z tohoto klíče odvozená. */
    data class Hello(override val address: String, val pub: String, val name: String) : StrangerMessage {
        val fingerprint: String get() = Pairing.fingerprint(pub)
    }

    /**
     * Jiná zpráva od neznámého odesílatele. Bez jeho klíče ji nejde ověřit ani přijmout; adresa i [kind] jsou jen
     * jeho tvrzení a slouží k nápovědě, koho naskenovat.
     */
    data class Unknown(override val address: String, val kind: String?) : StrangerMessage
}

/**
 * Pozdrav kontaktu (H2-01). Párování QR kódem je jednostranné: kdo naskenuje, má klíč druhé strany, ale druhá strana
 * jeho zprávy bez jeho klíče nepřijme. Pozdrav jí ten klíč nabídne; přijme ho jen uživatel po porovnání otisku.
 */
object ContactHello {
    const val FORMAT = 1
    const val OBJECT_TYPE = "contact"

    /** Pozdrav, který druhá strana do měsíce nevyzvedla, už nic nespáruje; u příjemce i ve frontě vyprší. */
    const val TTL_MS: Long = 30L * 24 * 3600 * 1000

    private const val PUBLIC_KEY_BYTES = 64
    private const val HALF_KEY_BYTES = 32
    private const val MAX_NAME_CHARS = 40
    private val ADDRESS = Regex("[0-9a-f]{32}")
    private val CONTROL_OR_SPACE = Regex("[\\p{Cntrl}\\s]+")

    /** Druhy zpráv, které smí uživatel vidět v nápovědě; jiný text z cizí zprávy se nezobrazí. */
    private val NAMED_KINDS = setOf(
        Kinds.FAMILY_LINK_REQUEST, Kinds.GUARDIAN_CONSENT_REQUEST, Kinds.MEMBERSHIP_UPDATE, Kinds.PROJECTION_UPSERT,
        Kinds.PLAN_PROPOSAL, Kinds.PLAN_REVISION, Kinds.SNAPSHOT_REQUEST, Kinds.ADMIN_HANDOVER_REQUEST, Kinds.CONTACT_HELLO,
    )

    /** Pozdrav kontaktu [recipient], kterého si tento telefon právě přidal (QR kód nebo přijatá žádost). */
    fun message(self: String, selfPub: String, selfName: String, recipient: String, nowMs: Long): OutboxItem {
        val payload = Wire.json.encodeToString(ContactHelloPayload(pub = selfPub, name = cleanName(selfName)))
        val msg = MessageBuilder(self).build(
            recipient, Kinds.CONTACT_HELLO, OBJECT_TYPE, self, nowMs, payload, nowMs, expiresAtMs = nowMs + TTL_MS,
        )
        val e = msg.envelope
        return OutboxItem(e.eventId, recipient, e.kind, e.objectType, e.objectId, e.objectVersion, null, Wire.encode(msg), nowMs)
    }

    /** Obsah pozdravu, nebo `null`, když nemá platný 64bajtový klíč nebo jméno. */
    fun parse(payload: String): ContactHelloPayload? =
        runCatchingCancellable { Wire.json.decodeFromString<ContactHelloPayload>(payload) }.getOrNull()
            ?.let { it.copy(name = cleanName(it.name)) }
            ?.takeIf { it.v == FORMAT && it.name.isNotEmpty() && peerKeys(it.pub) != null }

    fun peerKeys(pubB64: String): PeerKeys? = runCatchingCancellable {
        Base64.getDecoder().decode(pubB64).takeIf { it.size == PUBLIC_KEY_BYTES }
            ?.let { PeerKeys(it.copyOfRange(0, HALF_KEY_BYTES), it.copyOfRange(HALF_KEY_BYTES, PUBLIC_KEY_BYTES)) }
    }.getOrNull()

    /**
     * Vyhodnotí obálku, kterou nejde přijmout, protože odesílatel není mezi kontakty. Pozdrav, jehož podpis prošel
     * klíčem z pozdravu a jehož odesílatel má adresu odvozenou z téhož klíče, je [StrangerMessage.Hello]; cokoli jiného
     * jen [StrangerMessage.Unknown]. `null` = obálka není pro nás, je poškozená nebo nemá čitelnou adresu odesílatele.
     *
     * @param addressOf adresa (lxmf.delivery) odvozená z veřejného klíče tak, jak ji počítá transport
     */
    fun triage(
        rawJson: String,
        recipientX25519Priv32: ByteArray,
        expectedRecipients: Set<String>,
        nowMs: Long,
        addressOf: (pubB64: String) -> String,
        ratchetPrivForId: (ridHex: String) -> ByteArray? = { null },
    ): StrangerMessage? {
        val opened = E2eeCrypto.openFromUnknownSender(rawJson, recipientX25519Priv32, expectedRecipients, ratchetPrivForId) { sender, content ->
            helloOf(sender, content, nowMs, addressOf)?.let { peerKeys(it.pub) }
        }
        val address = opened?.sender?.lowercase()?.takeIf(ADDRESS::matches)
        return if (opened == null || address == null) {
            null
        } else {
            val hello = if (opened.verified) helloOf(opened.sender, opened.content, nowMs, addressOf) else null
            hello?.let { StrangerMessage.Hello(address, it.pub, it.name) } ?: StrangerMessage.Unknown(address, namedKindOf(opened.content))
        }
    }

    /**
     * Pozdrav, který transport přečetl a ověřil, protože klíč odesílatele [sender] zná (klíč člena kruhu předaný
     * správcem, kontakt v úklidu po odebrání), ale příjemce ho nepřijal, protože odesílatel není kontakt. Platný
     * pozdrav pro tento telefon ([selfIds]) s klíčem, ze kterého je adresa [sender] odvozená, se nabídne ke spárování
     * stejně jako od neznámého; cokoli jiného je `null`.
     */
    fun fromKnownSender(
        sender: String,
        content: String,
        selfIds: Set<String>,
        nowMs: Long,
        addressOf: (pubB64: String) -> String,
    ): StrangerMessage.Hello? {
        val address = sender.lowercase().takeIf(ADDRESS::matches) ?: return null
        val recipient = Wire.decode(content.toByteArray(Charsets.UTF_8))?.envelope?.recipient
        return helloOf(sender, content, nowMs, addressOf)
            ?.takeIf { recipient in selfIds }
            ?.let { StrangerMessage.Hello(address, it.pub, it.name) }
    }

    private fun namedKindOf(content: String): String? =
        Wire.decode(content.toByteArray(Charsets.UTF_8))?.envelope?.kind?.takeIf { it in NAMED_KINDS }

    private fun helloOf(sender: String, content: String, nowMs: Long, addressOf: (String) -> String): ContactHelloPayload? {
        val wire = Wire.decode(content.toByteArray(Charsets.UTF_8))
        val env = wire?.envelope
        val valid = env != null && env.kind == Kinds.CONTACT_HELLO && env.author == sender &&
            (env.expiresAtMs ?: Long.MAX_VALUE) >= nowMs && Wire.hashOf(wire.payload) == env.contentHash
        return wire?.takeIf { valid }?.let { parse(it.payload) }?.takeIf { addressOf(it.pub).equals(sender, ignoreCase = true) }
    }

    private fun cleanName(raw: String): String = raw.replace(CONTROL_OR_SPACE, " ").trim().take(MAX_NAME_CHARS)
}
