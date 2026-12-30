package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.Locale

/** Obsah párovacího kódu: veřejný klíč a co je potřeba ke spojení – nikdy soukromý klíč. Adresa se počítá z klíče. */
data class PairingPayload(
    val pub: String,
    val name: String,
    /**
     * Pozvánka ([Pairing.newInvite]): náhodná hodnota, kterou zná jen ten, kdo tento kód viděl. Kdo si podle kódu
     * uloží kontakt, vrátí ji v pozdravu ([ContactHelloPayload.t]); majitel kódu tak pozná žádost od někoho, komu kód
     * sám ukázal, od žádosti cizího telefonu, který zná jen jeho adresu ze sítě. Není to klíč ani tajemství, které by
     * něco odemykalo: žádost i s pozvánkou přijme jen uživatel po porovnání otisku.
     */
    val t: String? = null,
    /** Schránka, do které mi má druhá strana ukládat zprávy; `null` = žádnou nemám. */
    val mailbox: String? = null,
    /**
     * Propojovací server, přes který je majitel kódu dostupný mimo společnou Wi-Fi ([RelayAddress], `server:port`);
     * `null` = žádný nepoužívá. Je to jen nabídka: druhý telefon se k němu připojí, až ji člověk potvrdí.
     */
    val relay: String? = null,
)

/** Proč kód nejde použít; text k němu má aplikace ve svých řetězcích. */
enum class PairingError { TOO_LONG, UNREADABLE, INCOMPLETE, OLD_VERSION, UNSUPPORTED_VERSION, BAD_NAME }

sealed interface PairingResult {
    data class Ok(val payload: PairingPayload, val fingerprint: String) : PairingResult
    data class Invalid(val error: PairingError) : PairingResult
}

/**
 * Párovací kód je text `PULSE4:` a za ním Base32 (velká písmena a číslice, proto malý QR kód a nic, co by aplikace na
 * zprávy změnila). Uvnitř jsou bajty: verze a příznaky, klíč (64), pozvánka (8), schránka (16), server (délka, jméno,
 * port), jméno a kontrolní součet. Pozvánka, schránka a server jen s příznakem.
 */
// Čísla v převodu jsou počty bitů Base32 a posuny v hlavičce popsané nahoře.
@Suppress("MagicNumber", "TooManyFunctions")
object Pairing {
    const val FORMAT = 1
    const val MAX_CHARS = 1024
    const val PREFIX = "PULSE4:"
    private const val KEY_BYTES = 64
    private const val INVITE_BYTES = 8
    private const val MAILBOX_BYTES = 16
    private const val CHECK_BYTES = 2
    private const val HAS_INVITE = 1
    private const val HAS_MAILBOX = 2
    private const val HAS_RELAY = 4
    private const val ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private val INVITE = Regex("[A-Za-z0-9_-]{10}[AEIMQUYcgkosw048]")
    private val SPACE = Regex("\\s+")

    fun encode(p: PairingPayload): String {
        val invite = cleanInvite(p.t)?.let(Base64.getUrlDecoder()::decode)
        val mailbox = cleanMailbox(p.mailbox)?.chunked(2)?.map { it.toInt(16).toByte() }?.toByteArray()
        val relay = p.relay?.let(RelayAddress::parse)
        val flags = (if (invite != null) HAS_INVITE else 0) or (if (mailbox != null) HAS_MAILBOX else 0) or (if (relay != null) HAS_RELAY else 0)
        val body = ByteArrayOutputStream()
        body.write((FORMAT shl 4) or flags)
        body.write(Base64.getDecoder().decode(p.pub))
        invite?.let(body::write)
        mailbox?.let(body::write)
        relay?.let {
            body.write(it.host.length)
            body.write(it.host.toByteArray(Charsets.US_ASCII))
            body.write(it.port shr 8)
            body.write(it.port)
        }
        body.write(p.name.toByteArray(Charsets.UTF_8))
        return PREFIX + base32(body.toByteArray().let { it + check(it) })
    }

    private fun check(body: ByteArray): ByteArray = MessageDigest.getInstance("SHA-256").digest(body).copyOf(CHECK_BYTES)

    private fun base32(bytes: ByteArray): String = buildString {
        var bits = 0
        var held = 0
        for (b in bytes) {
            held = (held shl 8) or (b.toInt() and 0xFF)
            bits += 8
            while (bits >= 5) {
                bits -= 5
                append(ALPHABET[(held shr bits) and 31])
            }
            held = held and ((1 shl bits) - 1)
        }
        if (bits > 0) append(ALPHABET[(held shl (5 - bits)) and 31])
    }

    private fun fromBase32(text: String): ByteArray? {
        val out = ByteArrayOutputStream()
        var bits = 0
        var held = 0
        for (c in text) {
            val value = ALPHABET.indexOf(c).takeIf { it >= 0 } ?: return null
            held = (held shl 5) or value
            bits += 5
            if (bits >= 8) {
                bits -= 8
                out.write(held shr bits)
                held = held and ((1 shl bits) - 1)
            }
        }
        return out.toByteArray()
    }

    /**
     * Vlastní párovací kód. Jméno v něm je [ownName]: v nastavení nemá žádnou mez a kód s delším jménem, než kolik
     * přijímající telefon dovolí, dřív nešel naskenovat vůbec (protistrana viděla jen „neplatné jméno“).
     *
     * @param relay propojovací server, který tento telefon používá; `null`, když žádný nemá nebo je jen na místní Wi-Fi
     */
    fun ownCode(pub: String, name: String, invite: String?, mailbox: String? = null, relay: RelayAddress? = null): String =
        encode(PairingPayload(pub, ownName(name, pub), cleanInvite(invite), cleanMailbox(mailbox), shareableRelay(relay)?.toString()))

    /** Server z domácí sítě se do kódu nepíše: druhý telefon by se na něj odjinud nepřipojil. */
    private fun shareableRelay(relay: RelayAddress?): RelayAddress? = relay?.takeUnless { it.onlyAtHome }

    /**
     * Jméno, pod kterým se telefon představuje v kódu i v pozdravu: jeden řádek, nejvýš tolik znaků, kolik přijme
     * i starší verze ([ContactHello.cleanName]). Kdyby z něj nic nezbylo (samé neviditelné znaky), je to otisk klíče;
     * prázdné jméno by protistrana odmítla.
     */
    fun ownName(name: String, pub: String): String = ContactHello.cleanName(name).ifEmpty { fingerprint(pub) }

    /** Přečte kód z QR i vložený ze zprávy: zalomení, mezery ani malá písmena nevadí. */
    fun parse(text: String): PairingResult {
        if (text.length > MAX_CHARS) return PairingResult.Invalid(PairingError.TOO_LONG)
        val code = text.replace(SPACE, "").uppercase(Locale.ROOT)
        if (code.startsWith("{") && "\"PUB\"" in code) return PairingResult.Invalid(PairingError.OLD_VERSION)
        val bytes = code.takeIf { it.startsWith(PREFIX) }?.let { fromBase32(it.removePrefix(PREFIX)) }
        if (bytes == null || bytes.isEmpty()) return PairingResult.Invalid(PairingError.UNREADABLE)
        // Verze před součtem: novější tvar může počítat součet jinak a člověk má slyšet, že má aplikaci aktualizovat.
        if ((bytes[0].toInt() and 0xFF) shr 4 != FORMAT) return PairingResult.Invalid(PairingError.UNSUPPORTED_VERSION)
        val body = bytes.copyOf(maxOf(0, bytes.size - CHECK_BYTES))
        if (!check(body).contentEquals(bytes.copyOfRange(body.size, bytes.size))) return PairingResult.Invalid(PairingError.INCOMPLETE)
        return runCatchingCancellable { read(ByteBuffer.wrap(body)) }.getOrElse { PairingResult.Invalid(PairingError.UNREADABLE) }
    }

    private fun read(body: ByteBuffer): PairingResult {
        fun next(size: Int) = ByteArray(size).also(body::get)
        val flags = body.get().toInt()
        val pub = Base64.getEncoder().encodeToString(next(KEY_BYTES))
        val invite = if (flags and HAS_INVITE != 0) Base64.getUrlEncoder().withoutPadding().encodeToString(next(INVITE_BYTES)) else null
        val mailbox = if (flags and HAS_MAILBOX != 0) next(MAILBOX_BYTES).joinToString("") { "%02x".format(it) } else null
        val relay = if (flags and HAS_RELAY != 0) {
            val host = next(body.get().toInt() and 0xFF).toString(Charsets.US_ASCII)
            // Neplatná nebo domácí adresa kód neznehodnotí, jen se nenabídne.
            shareableRelay(RelayAddress.of(host, body.short.toInt() and 0xFFFF))?.toString()
        } else {
            null
        }
        // Jméno si píše protistrana sama a aplikace ho ukazuje vedle otisku klíče: zalomení ani řídicí znaky v něm
        // nesmí zůstat (jméno „X⏎Otisk klíče: …“ by na kartě kontaktu předstíralo další řádek s cizím otiskem).
        val name = ContactHello.cleanName(next(body.remaining()).toString(Charsets.UTF_8))
        if (name.isEmpty()) return PairingResult.Invalid(PairingError.BAD_NAME)
        return PairingResult.Ok(PairingPayload(pub, name, invite, mailbox, relay), fingerprint(pub))
    }

    /** Otisk k nezávislému porovnání osobně nebo jiným kanálem (např. telefonem): `ab12 cd34 ef56 7890 …`. */
    fun fingerprint(pubB64: String): String =
        Wire.sha256Hex(Base64.getDecoder().decode(pubB64)).take(24).chunked(4).joinToString(" ")

    /** Adresu tvrzenou v kódu musí potvrdit transportní vrstva z veřejného klíče; jinak se kontakt nepřijme. */
    fun addressMatches(claimed: String, derivedByTransport: String) = claimed.equals(derivedByTransport, ignoreCase = true)

    /** Nová pozvánka do párovacího kódu: 64 náhodných bitů, base64url bez výplně. */
    fun newInvite(random: SecureRandom = SecureRandom()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(INVITE_BYTES).also(random::nextBytes))

    /** Pozvánka v podobě, v jaké ji vydává [newInvite]; cokoli jiného (cizí text, příliš dlouhé) je `null`. */
    fun cleanInvite(raw: String?): String? = raw?.takeIf(INVITE::matches)

    private fun cleanMailbox(raw: String?): String? = raw?.lowercase()?.takeIf(ContactMailboxes::isValidHash)

    /** Porovnání pozvánek v konstantním čase (odesílatel nesmí pozvánku hádat podle doby odpovědi). */
    fun sameInvite(a: String?, b: String?): Boolean =
        a != null && b != null && MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
