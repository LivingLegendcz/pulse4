package app.pulse4.android.reticulum

import app.pulse4.sync.ContactMailboxes
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Schránka, která se sama ohlásila v síti; [hops] = jak daleko od serveru je, [name] = jak ji nazval provozovatel.
 * [server] (`host:port`) = běží přímo na tomto serveru. Pozná se to z počtu skoků 0: rnsd ho každému přijatému paketu
 * zvýší a výjimku má jen program na stejném počítači. Naopak to neplatí, server smí počet skoků svých programů zakrýt.
 */
data class HeardMailbox(val hash: String, val hops: Int, val name: String? = null, val server: String? = null)

/** Název z ohlášení (`PN_META_NAME`); píše ho cizí člověk, proto jen jeden krátký řádek viditelných znaků. */
internal fun LxmfPropagationNodeInfo.displayName(): String? {
    val raw = metadata.entries.firstOrNull { (it.key as? Number)?.toInt() == 1 }?.value
    val text = (raw as? ByteArray)?.toString(Charsets.UTF_8) ?: raw as? String
    return text?.map { if (it.isWhitespace()) ' ' else it }?.filterNot { it.isISOControl() || it.category == CharCategory.FORMAT }
        ?.joinToString("")?.trim()?.take(HeardMailboxes.MAX_NAME)?.ifEmpty { null }
}

/** Přijímá schránka zprávy a stačí telefon na práci, kterou za uložení chce? */
internal fun LxmfPropagationNodeInfo.isUsable(): Boolean = acceptingMessages && minimumStampCost <= LxmfStamper.MAX_ACCEPTABLE_STAMP_COST

/**
 * Schránky, jejichž ohlášení přes server prošlo. Zeptat se serveru na schránku Reticulum neumí a lxmd se ve výchozím
 * nastavení ohlašuje jen při startu a pak po šesti hodinách, proto se poslouchá průběžně, dokud uživatel žádnou nemá.
 */
internal class HeardMailboxes {
    private val _found = MutableStateFlow<List<HeardMailbox>>(emptyList())
    val found: StateFlow<List<HeardMailbox>> get() = _found

    /** Stojí za to ověřovat podpis tohoto ohlášení? Jméno cíle je v paketu čitelné, takže ostatní nic nestojí. */
    fun wants(packet: ByteArray, destination: String): Boolean {
        val start = (if (packet[0].toInt() and HEADER_2_FLAG != 0) HEADER_2_BYTES else HEADER_1_BYTES) + PUBLIC_KEY_BYTES
        val known = _found.value
        val before = known.firstOrNull { it.hash == destination }
        // Schránku přímo na serveru uživatele nesmí vytlačit cizí ani to, že se dřív ozvala oklikou.
        val news = if (packet[1].toInt() == 0) before?.server == null else before == null && known.size < MAX
        return news && packet.size >= start + NAME_HASH.size &&
            NAME_HASH.indices.all { packet[start + it] == NAME_HASH[it] }
    }

    fun note(announce: ParsedRnsAnnounce, hops: Int, server: String?) {
        val info = LxmfCodec.parsePropagationAnnounceAppData(announce.appData) ?: return
        val hash = announce.destinationHash.lowercase()
        if (!info.isUsable() || !ContactMailboxes.isValidHash(hash)) return
        val heard = HeardMailbox(hash, hops, info.displayName(), server.takeIf { hops == 0 })
        synchronized(this) { _found.value = (_found.value + heard).sortedBy { it.hops }.distinctBy { it.hash } }
    }

    fun clear() {
        _found.value = emptyList()
    }

    companion object {
        const val MAX_NAME = 40
        private const val MAX = 8
        private const val HEADER_2_FLAG = 0x40
        private const val HEADER_1_BYTES = 19
        private const val HEADER_2_BYTES = 35
        private const val PUBLIC_KEY_BYTES = 64
        private val NAME_HASH: ByteArray = MessageDigest.getInstance("SHA-256").digest("lxmf.propagation".toByteArray()).copyOf(10)
    }
}
