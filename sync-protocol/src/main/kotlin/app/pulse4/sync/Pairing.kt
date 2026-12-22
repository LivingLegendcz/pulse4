package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** Obsah QR kódu: veřejná identita, adresa aplikace a verze formátu – nikdy soukromý klíč. */
@Serializable
data class PairingPayload(
    val v: Int,
    val pub: String,
    val addr: String,
    val name: String,
    /**
     * Pozvánka ([Pairing.newInvite]): náhodná hodnota, kterou zná jen ten, kdo tento kód viděl. Kdo si podle kódu
     * uloží kontakt, vrátí ji v pozdravu ([ContactHelloPayload.t]); majitel kódu tak pozná žádost od někoho, komu kód
     * sám ukázal, od žádosti cizího telefonu, který zná jen jeho adresu ze sítě. Není to klíč ani tajemství, které by
     * něco odemykalo: žádost i s pozvánkou přijme jen uživatel po porovnání otisku. Starší verze pole ignorují.
     */
    val t: String? = null,
)

/** Proč kód nejde použít; text k němu má aplikace ve svých řetězcích. */
enum class PairingError { TOO_LONG, UNREADABLE, UNSUPPORTED_VERSION, BAD_KEY, BAD_ADDRESS, BAD_NAME }

sealed interface PairingResult {
    data class Ok(val payload: PairingPayload, val fingerprint: String) : PairingResult
    data class Invalid(val error: PairingError) : PairingResult
}

object Pairing {
    const val FORMAT = 1
    const val MAX_CHARS = 1024
    private const val MAX_NAME_CHARS = 40
    private const val INVITE_BYTES = 16
    private val INVITE = Regex("[A-Za-z0-9_-]{16,64}")
    private val ADDRESS = Regex("[0-9a-f]{32}")

    fun encode(p: PairingPayload): String = Wire.json.encodeToString(p)

    fun parse(text: String): PairingResult {
        if (text.length > MAX_CHARS) return PairingResult.Invalid(PairingError.TOO_LONG)
        val p = runCatchingCancellable { Wire.json.decodeFromString<PairingPayload>(text) }.getOrNull()
            ?: return PairingResult.Invalid(PairingError.UNREADABLE)
        if (p.v != FORMAT) return PairingResult.Invalid(PairingError.UNSUPPORTED_VERSION)
        val key = runCatchingCancellable { Base64.getDecoder().decode(p.pub) }.getOrNull()
        // Reticulum veřejný klíč má přesně 64 bajtů (32B X25519 + 32B Ed25519; Audit M-13).
        if (key == null || key.size != 64) return PairingResult.Invalid(PairingError.BAD_KEY)
        if (!ADDRESS.matches(p.addr)) return PairingResult.Invalid(PairingError.BAD_ADDRESS)
        // Jméno si píše protistrana sama a aplikace ho ukazuje vedle otisku klíče: zalomení ani řídicí znaky v něm
        // nesmí zůstat (jméno „X⏎Otisk klíče: …“ by na kartě kontaktu předstíralo další řádek s cizím otiskem).
        val name = ContactHello.cleanName(p.name)
        if (name.isEmpty() || p.name.length > MAX_NAME_CHARS) return PairingResult.Invalid(PairingError.BAD_NAME)
        // Poškozená pozvánka kód neznehodnotí: spárovat jde i bez ní, jen žádost u protistrany nebude mít přednost.
        return PairingResult.Ok(p.copy(name = name, t = cleanInvite(p.t)), fingerprint(p.pub))
    }

    /** Otisk k nezávislému porovnání osobně nebo jiným kanálem (např. telefonem): `ab12 cd34 ef56 7890 …`. */
    fun fingerprint(pubB64: String): String =
        Wire.sha256Hex(Base64.getDecoder().decode(pubB64)).take(24).chunked(4).joinToString(" ")

    /** Adresu tvrzenou v kódu musí potvrdit transportní vrstva z veřejného klíče; jinak se kontakt nepřijme. */
    fun addressMatches(claimed: String, derivedByTransport: String) = claimed.equals(derivedByTransport, ignoreCase = true)

    /** Nová pozvánka do párovacího kódu: 128 náhodných bitů, base64url bez výplně. */
    fun newInvite(random: SecureRandom = SecureRandom()): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(INVITE_BYTES).also(random::nextBytes))

    /** Pozvánka v podobě, v jaké ji vydává [newInvite]; cokoli jiného (cizí text, příliš dlouhé) je `null`. */
    fun cleanInvite(raw: String?): String? = raw?.takeIf(INVITE::matches)

    /** Porovnání pozvánek v konstantním čase (odesílatel nesmí pozvánku hádat podle doby odpovědi). */
    fun sameInvite(a: String?, b: String?): Boolean =
        a != null && b != null && MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
