package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable

/**
 * Co aplikace umí přijmout (I-09): verze drátového formátu a druhy zpráv, pro které má obsluhu. Kontakty si je
 * posílají zprávou [Kinds.CAPABILITIES].
 *
 * Dřív o sobě aplikace nevěděly nic. Zprávu nového druhu starší verze odmítla jako neznámé schéma, odesílatel ji
 * odložil jako odmítnutou (A-05) a tam zůstala i poté, co si příjemce aplikaci aktualizoval: zpráva se nedoručila
 * nikdy a po týdnu zmizela z fronty. Teď se odložená zpráva vrátí do fronty, jakmile příjemce oznámí, že jejímu
 * druhu rozumí, a zprávu druhu, který příjemce podle oznámených schopností nezná, aplikace vůbec neposílá.
 *
 * @property seen otisk schopností příjemce, které odesílatel zná (`null` = žádné); příjemce podle něj pozná, že
 *   odesílatel jeho aktuální schopnosti nemá, a pošle mu je
 */
@Serializable
data class PeerCapabilities(val wire: Int, val kinds: List<String>, val seen: String? = null) {
    val fingerprint: String get() = CapabilityExchange.fingerprint(wire, kinds)
}

/** Zpráva se schopnostmi, její obsluha a pomocné funkce; evidenci vede [PeerCapabilityBook]. */
object CapabilityExchange {
    const val OBJECT_TYPE = "capabilities"
    const val OBJECT_ID = "self"
    const val MAX_KINDS = 256
    const val MAX_KIND_LENGTH = 64
    private const val FINGERPRINT_CHARS = 16

    /** Vlastní schopnosti podle obsluh příjemce; [Kinds.ACK] zpracovává příjemce sám, mimo obsluhy. */
    fun own(handledKinds: Collection<String>): PeerCapabilities =
        PeerCapabilities(Wire.VERSION, (handledKinds + Kinds.ACK + Kinds.CAPABILITIES).toSortedSet().toList())

    /** Krátký otisk schopností; nezávisí na pořadí druhů. */
    fun fingerprint(wire: Int, kinds: Collection<String>): String =
        Wire.sha256Hex("$wire|${kinds.toSortedSet().joinToString(",")}".toByteArray(Charsets.UTF_8)).take(FINGERPRINT_CHARS)

    /** Schopnosti z payloadu; `null` pro neplatný nebo přerostlý obsah. */
    fun decode(payload: String): PeerCapabilities? =
        runCatchingCancellable { Wire.json.decodeFromString(PeerCapabilities.serializer(), payload) }.getOrNull()?.takeIf(::isValid)

    /** Schopnosti, které nese položka fronty vytvořená [outboxItem]; `null`, když ji nejde přečíst. */
    fun announcedBy(item: OutboxItem): PeerCapabilities? = Wire.decode(item.wire)?.let { decode(it.payload) }

    private fun isValid(c: PeerCapabilities): Boolean =
        c.wire >= 1 && c.kinds.size <= MAX_KINDS && c.kinds.all { it.isNotBlank() && it.length <= MAX_KIND_LENGTH } &&
            (c.seen?.length ?: 0) <= MAX_KIND_LENGTH

    /**
     * Položka fronty s vlastními schopnostmi [own] pro [recipient]; [seen] je otisk jeho schopností, které známe.
     * [version] určuje pořadí oznámení u příjemce a bere se z [PeerCapabilityBook.nextOwnVersion], aby neklesla ani
     * po posunu hodin telefonu zpět.
     */
    fun outboxItem(
        builder: MessageBuilder,
        recipient: String,
        own: PeerCapabilities,
        seen: String?,
        nowMs: Long,
        version: Long = nowMs,
    ): OutboxItem {
        val payload = Wire.json.encodeToString(PeerCapabilities.serializer(), own.copy(seen = seen))
        val msg = builder.build(recipient, Kinds.CAPABILITIES, OBJECT_TYPE, OBJECT_ID, version, payload, nowMs)
        return OutboxItem(
            eventId = msg.envelope.eventId, recipient = recipient, kind = Kinds.CAPABILITIES, objectType = OBJECT_TYPE,
            objectId = OBJECT_ID, objectVersion = version, grantId = null, wire = Wire.encode(msg), createdAtMs = nowMs,
        )
    }

    /**
     * Obsluha příchozích schopností: zapíše je do [book] a předá [onSupported] druhy, kterým kontakt rozumí, aby se
     * mohly vrátit do fronty zprávy, které dřív odmítl jako neznámé. Starší zpráva než uložená je zastaralá.
     */
    fun handler(
        book: PeerCapabilityBook,
        own: () -> PeerCapabilities,
        onSupported: (peer: String, kinds: Set<String>, nowMs: Long) -> Unit,
    ): KindHandler = KindHandler { env, payload, _, nowMs ->
        val caps = decode(payload)
        when {
            caps == null -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            !book.onReceived(env.author, caps, env.objectVersion, own(), nowMs) -> HandlerResult.Stale
            else -> {
                // Starší zpráva se schopnostmi se znovu neposílá: výměna pošle aktuální.
                onSupported(env.author, caps.kinds.toSet() - Kinds.CAPABILITIES, nowMs)
                HandlerResult.Applied
            }
        }
    }
}

/**
 * Co aplikace ví o schopnostech svých kontaktů a které vlastní schopnosti už kontakt má. Stav je jeden JSON, který
 * čte [load] a zapisuje [save] (v aplikaci jedna položka nastavení, mimo zálohu: po obnově se schopnosti vymění
 * znovu).
 */
class PeerCapabilityBook(private val load: () -> String?, private val save: (String) -> Unit) {
    @Serializable
    private data class Peer(
        val wire: Int? = null,
        val kinds: List<String>? = null,
        /** Verze (čas odeslání) posledních přijatých schopností; starší zpráva je nepřepíše. */
        val version: Long = 0,
        /** Kontakt odmítl naše schopnosti jako neznámý druh zprávy: jeho verze aplikace výměnu schopností nezná. */
        val legacy: Boolean = false,
        /** Otisk vlastních schopností, které kontakt prokazatelně zpracoval (potvrdil, odmítl jako neznámé, uvedl). */
        val handled: String? = null,
    )

    /** [ownVersion] je verze naposledy odeslaných vlastních schopností ([nextOwnVersion]). */
    @Serializable
    private data class State(val peers: Map<String, Peer> = emptyMap(), val ownVersion: Long = 0)

    /** Souhrn pro zprávu o stavu: kolik kontaktů schopnosti oznámilo, kolik má starší verzi a o kolika nevíme. */
    data class Summary(val announced: Int, val legacy: Int, val unknown: Int)

    /** `true` / `false` podle oznámených schopností; `null`, když je kontakt (zatím) neoznámil. */
    @Synchronized
    fun supports(peer: String, kind: String): Boolean? = read().peers[peer]?.kinds?.let { kind in it }

    /** Oznámené druhy zpráv všech kontaktů, které je oznámily (jedno čtení pro průchod celou frontou). */
    @Synchronized
    fun announcedKinds(): Map<String, Set<String>> =
        read().peers.mapNotNull { (id, peer) -> peer.kinds?.let { id to it.toSet() } }.toMap()

    /** Kontakt má verzi aplikace bez výměny schopností (naši zprávu se schopnostmi odmítl jako neznámou). */
    @Synchronized
    fun isLegacy(peer: String): Boolean = read().peers[peer]?.legacy == true

    /**
     * Přijaté schopnosti [caps] kontaktu [peer] ve verzi [version]. Vrací `false` pro zprávu starší, než jakou už
     * známe. Když kontakt neuvádí naše aktuální schopnosti [own] jako známé, pošlou se mu znovu ([toAdvertise]).
     *
     * Totéž oznámení podruhé (příjem se po chybě databáze opakuje) se bere jako platné, aby se zprávy čekající na
     * aktualizaci kontaktu vrátily do fronty i tehdy. Uložené verzi, která je proti hodinám tohoto telefonu
     * ([nowMs]) daleko v budoucnosti, se nevěří: kontakt měl špatně nastavený čas a po jeho opravě by už žádné jeho
     * oznámení neprošlo.
     */
    @Synchronized
    fun onReceived(peer: String, caps: PeerCapabilities, version: Long, own: PeerCapabilities, nowMs: Long): Boolean {
        val state = read()
        val current = state.peers[peer] ?: Peer()
        val trusted = current.version <= nowMs + MAX_CLOCK_AHEAD_MS
        val repeated = trusted && version == current.version && caps.wire == current.wire && caps.kinds == current.kinds
        val newer = !trusted || version > current.version
        if (newer) {
            val handled = if (caps.seen == own.fingerprint) own.fingerprint else null
            write(state.with(peer, current.copy(wire = caps.wire, kinds = caps.kinds, version = version, legacy = false, handled = handled)))
        }
        return newer || repeated
    }

    /**
     * Kontakty z [contacts], kterým je potřeba poslat vlastní schopnosti [own], každý s otiskem jeho schopností, které
     * známe (pole `seen`). Záznamy identit, které už nejsou kontakty, se při tom zahodí.
     */
    @Synchronized
    fun toAdvertise(contacts: Collection<String>, own: PeerCapabilities): List<Pair<String, String?>> {
        val state = read()
        val kept = state.peers.filterKeys { it in contacts }
        if (kept.size != state.peers.size) write(state.copy(peers = kept))
        return contacts.distinct().filter { kept[it]?.handled != own.fingerprint }.map { id ->
            id to kept[id]?.let { peer -> peer.kinds?.let { CapabilityExchange.fingerprint(peer.wire ?: Wire.VERSION, it) } }
        }
    }

    /**
     * Verze pro další zprávu s vlastními schopnostmi: čas [nowMs], ale vždy vyšší než minule. Po posunu hodin zpět by
     * jinak kontakty nová oznámení zahazovaly jako zastaralá a dál by se řídily starými schopnostmi.
     */
    @Synchronized
    fun nextOwnVersion(nowMs: Long): Long {
        val state = read()
        val version = maxOf(nowMs, state.ownVersion + 1)
        write(state.copy(ownVersion = version))
        return version
    }

    /**
     * Odpověď kontaktu [from] na naši zprávu [item].
     *
     * Na zprávu se schopnostmi: jakákoli odpověď znamená, že ji kontakt zpracoval, a stejné schopnosti se mu znovu
     * neposílají (pošlou se až změněné, nebo když o ně požádá polem `seen`). Dřív se po odmítnutí z jiného důvodu než
     * „neznámý druh“ posílaly znovu při každé synchronizaci. Odmítnutí neznámého druhu navíc říká, že kontakt má verzi
     * aplikace bez výměny schopností.
     *
     * Na jinou zprávu: když kontakt odmítne jako neznámý druh, který sám oznámil, jeho oznámení přestalo platit
     * (vrátil se ke starší verzi, nebo odmítnutí vzniklo ještě před aktualizací a dorazilo až po oznámení). Oznámení
     * se zapomene a vlastní schopnosti se mu pošlou znovu bez pole `seen`: aktuální verze odpoví novým oznámením, které
     * odmítnutou zprávu vrátí do fronty, starší verze neodpoví a zprávy dál čekají na její aktualizaci.
     */
    @Synchronized
    fun onAck(from: String, ack: Ack, item: OutboxItem?) {
        if (item == null || item.recipient != from) return
        val unknownKind = ack.status == Ack.Status.REJECTED && ack.reason == RejectReason.UNKNOWN_SCHEMA.name
        if (item.kind != Kinds.CAPABILITIES && !unknownKind) return
        val state = read()
        val current = state.peers[from] ?: Peer()
        val next = if (item.kind == Kinds.CAPABILITIES) {
            CapabilityExchange.announcedBy(item)?.let { sent -> current.copy(legacy = current.legacy || unknownKind, handled = sent.fingerprint) }
        } else {
            current.takeIf { it.kinds?.contains(item.kind) == true }?.copy(wire = null, kinds = null, handled = null)
        }
        if (next != null) write(state.with(from, next))
    }

    @Synchronized
    fun summary(contacts: Collection<String>): Summary {
        val peers = read().peers
        val ids = contacts.toSet()
        val announced = ids.count { peers[it]?.kinds != null }
        val legacy = ids.count { id -> peers[id]?.let { it.kinds == null && it.legacy } == true }
        return Summary(announced, legacy, ids.size - announced - legacy)
    }

    private fun read(): State = load()?.let { raw ->
        runCatchingCancellable { Wire.json.decodeFromString(State.serializer(), raw) }.getOrNull()
    } ?: State()

    private fun write(state: State) = save(Wire.json.encodeToString(State.serializer(), state))

    private fun State.with(peer: String, value: Peer) = copy(peers = peers + (peer to value))

    companion object {
        /** O kolik smí uložená verze oznámení předbíhat hodiny telefonu, aby se jí ještě věřilo ([onReceived]). */
        const val MAX_CLOCK_AHEAD_MS: Long = 24L * 3600 * 1000
    }
}
