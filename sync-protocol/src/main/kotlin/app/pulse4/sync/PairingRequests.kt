package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Jedna žádost o spárování (H2-01): ověřený pozdrav s klíčem odesílatele, nebo jen stopa, že se ozval neznámý
 * odesílatel. Zprávy samotné se nedrží (audit H-7); po spárování je odesílatel pošle znovu.
 */
@Serializable
data class PairingRequest(
    val address: String,
    /** Klíč a jméno z ověřeného pozdravu; bez nich žádost přijmout nejde (zbývá naskenovat QR kód). */
    val pub: String? = null,
    val name: String? = null,
    /** Druhy zpráv, které odesílatel poslal a které čekají na spárování; jen jeho tvrzení. */
    val kinds: List<String> = emptyList(),
    val firstSeenMs: Long,
    val lastSeenMs: Long,
    val count: Int = 1,
) {
    val verified: Boolean get() = pub != null
    val fingerprint: String? get() = pub?.let(Pairing::fingerprint)
}

/**
 * Omezený seznam žádostí o spárování v tomto telefonu. Ověřené pozdravy mají přednost před stopami neznámých
 * odesílatelů, takže je záplava nepodepsaných zpráv nevytlačí. Odmítnutá adresa se už znovu neukazuje; spárovat se
 * s ní jde dál QR kódem.
 */
@Serializable
data class PairingRequests(
    val requests: List<PairingRequest> = emptyList(),
    val declined: List<String> = emptyList(),
) {
    enum class Change {
        /** Nový ověřený pozdrav (nebo stopa, která se pozdravem ověřila): uživatel může žádost přijmout. */
        NEW_REQUEST,

        /** První stopa neznámého odesílatele. */
        NEW_TRACE,

        /** Další zpráva od odesílatele, o kterém už seznam ví. */
        UPDATED,

        /** Odmítnutá adresa, nebo stopa, na kterou už v seznamu není místo. */
        IGNORED,
    }

    val pending: List<PairingRequest> get() = requests.filter { it.verified }
    val traces: List<PairingRequest> get() = requests.filterNot { it.verified }

    fun record(msg: StrangerMessage, nowMs: Long): Pair<PairingRequests, Change> {
        val address = msg.address.lowercase()
        val existing = requests.firstOrNull { it.address == address }
        if (address in declined || existing?.let { repeats(it, msg, nowMs) } == true) return this to Change.IGNORED
        val seen = (existing ?: PairingRequest(address, firstSeenMs = nowMs, lastSeenMs = nowMs))
            .copy(lastSeenMs = nowMs, count = minOf((existing?.count ?: 0) + 1, MAX_COUNT))
        val (entry, change) = when (msg) {
            is StrangerMessage.Hello ->
                seen.copy(pub = msg.pub, name = msg.name) to if (existing?.verified == true) Change.UPDATED else Change.NEW_REQUEST
            is StrangerMessage.Unknown ->
                seen.copy(kinds = withKind(seen.kinds, msg.kind)) to if (existing == null) Change.NEW_TRACE else Change.UPDATED
        }
        val next = copy(requests = bounded(listOf(entry) + requests.filterNot { it.address == address }))
        return next to if (next.requests.any { it.address == address }) change else Change.IGNORED
    }

    private fun withKind(kinds: List<String>, kind: String?): List<String> = kind?.let { (kinds - it + it).takeLast(MAX_KINDS) } ?: kinds

    /** Stejná zpráva od téhož odesílatele krátce po předchozí nic nového neříká; zápis se vynechá (záplava zpráv). */
    private fun repeats(existing: PairingRequest, msg: StrangerMessage, nowMs: Long): Boolean {
        val same = when (msg) {
            is StrangerMessage.Hello -> existing.pub == msg.pub && existing.name == msg.name
            is StrangerMessage.Unknown -> msg.kind == null || msg.kind in existing.kinds
        }
        return same && nowMs - existing.lastSeenMs in 0 until REPEAT_WINDOW_MS
    }

    /** Žádost vyřízená spárováním (přijetí nebo QR kód): zmizí a adresa přestane být odmítnutá. */
    fun paired(address: String): PairingRequests {
        val a = address.lowercase()
        return copy(requests = requests.filterNot { it.address == a }, declined = declined - a)
    }

    /** Skrytá stopa: zmizí, ale adresa se neblokuje (u stopy není ověřená a mohla by patřit někomu jinému). */
    fun dismiss(address: String): PairingRequests = copy(requests = requests.filterNot { it.address == address.lowercase() })

    fun decline(address: String): PairingRequests {
        val a = address.lowercase()
        return copy(requests = requests.filterNot { it.address == a }, declined = (declined - a + a).takeLast(MAX_DECLINED))
    }

    fun encode(): String = Wire.json.encodeToString(this)

    companion object {
        const val MAX_REQUESTS = 12
        const val MAX_TRACES = 5
        const val MAX_DECLINED = 64
        const val MAX_KINDS = 6
        private const val MAX_COUNT = 9_999

        /** Opakování téže zprávy do minuty se nezapisuje. */
        const val REPEAT_WINDOW_MS = 60_000L

        fun decode(raw: String?): PairingRequests =
            raw?.let { runCatchingCancellable { Wire.json.decodeFromString<PairingRequests>(it) }.getOrNull() } ?: PairingRequests()

        private fun bounded(all: List<PairingRequest>): List<PairingRequest> {
            val verified = all.filter { it.verified }.sortedByDescending { it.lastSeenMs }.take(MAX_REQUESTS)
            val traces = all.filterNot { it.verified }.sortedByDescending { it.lastSeenMs }
                .take(minOf(MAX_TRACES, MAX_REQUESTS - verified.size))
            return verified + traces
        }
    }
}
