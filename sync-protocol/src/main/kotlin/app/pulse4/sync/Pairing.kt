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
    /** Schránka, do které mi má druhá strana ukládat zprávy; `null` = žádnou nemám. Starší verze pole přeskočí. */
    val mailbox: String? = null,
    /**
     * Propojovací server, přes který je majitel kódu dostupný mimo společnou Wi-Fi ([RelayAddress], `server:port`);
     * `null` = žádný nepoužívá. Je to jen nabídka: druhý telefon se k němu připojí, až ji člověk potvrdí. Starší
     * verze pole ignorují.
     */
    val relay: String? = null,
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
    private const val INVITE_BYTES = 16
    private val INVITE = Regex("[A-Za-z0-9_-]{16,64}")
    private val ADDRESS = Regex("[0-9a-f]{32}")

    fun encode(p: PairingPayload): String = Wire.json.encodeToString(p)

    /**
     * Vlastní párovací kód. Jméno v něm je [ownName]: v nastavení nemá žádnou mez a kód s delším jménem, než kolik
     * přijímající telefon dovolí, dřív nešel naskenovat vůbec (protistrana viděla jen „neplatné jméno“).
     *
     * @param relay propojovací server, který tento telefon používá; `null`, když žádný nemá nebo je jen na místní Wi-Fi
     */
    fun ownCode(pub: String, address: String, name: String, invite: String?, mailbox: String? = null, relay: RelayAddress? = null): String =
        encode(PairingPayload(FORMAT, pub, address, ownName(name, pub), cleanInvite(invite), cleanMailbox(mailbox), shareableRelay(relay)?.toString()))

    /** Server z domácí sítě se do kódu nepíše: druhý telefon by se na něj odjinud nepřipojil. */
    private fun shareableRelay(relay: RelayAddress?): RelayAddress? = relay?.takeUnless { it.onlyAtHome }

    /**
     * Jméno, pod kterým se telefon představuje v kódu i v pozdravu: jeden řádek, nejvýš tolik znaků, kolik přijme
     * i starší verze ([ContactHello.cleanName]). Kdyby z něj nic nezbylo (samé neviditelné znaky), je to otisk klíče;
     * prázdné jméno by protistrana odmítla.
     */
    fun ownName(name: String, pub: String): String = ContactHello.cleanName(name).ifEmpty { fingerprint(pub) }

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
        // Delší jméno se zkrátí, kód se kvůli němu neodmítá: starší verze ho do svého kódu píše celé a člověk
        // s dlouhým jménem by se s ní nespároval. Délku celého kódu hlídá [MAX_CHARS].
        val name = ContactHello.cleanName(p.name)
        if (name.isEmpty()) return PairingResult.Invalid(PairingError.BAD_NAME)
        // Vadná adresa schránky také ne: zprávy pak půjdou jako kontaktu, který schránku neoznámil.
        // Poškozená pozvánka kód neznehodnotí: spárovat jde i bez ní, jen žádost u protistrany nebude mít přednost.
        // Totéž platí pro server: neplatná nebo domácí adresa se jen nenabídne.
        val relay = shareableRelay(p.relay?.let(RelayAddress::parse))?.toString()
        return PairingResult.Ok(p.copy(name = name, t = cleanInvite(p.t), mailbox = cleanMailbox(p.mailbox), relay = relay), fingerprint(p.pub))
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

    private fun cleanMailbox(raw: String?): String? = raw?.lowercase()?.takeIf(ContactMailboxes::isValidHash)

    /** Porovnání pozvánek v konstantním čase (odesílatel nesmí pozvánku hádat podle doby odpovědi). */
    fun sameInvite(a: String?, b: String?): Boolean =
        a != null && b != null && MessageDigest.isEqual(a.toByteArray(Charsets.UTF_8), b.toByteArray(Charsets.UTF_8))
}
