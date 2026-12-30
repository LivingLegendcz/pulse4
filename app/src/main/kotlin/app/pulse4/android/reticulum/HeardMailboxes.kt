package app.pulse4.android.reticulum

import app.pulse4.sync.ContactMailboxes
import java.security.MessageDigest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Schránka, která se sama ohlásila v síti; [hops] = jak daleko od serveru je. */
data class HeardMailbox(val hash: String, val hops: Int)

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
        return known.size < MAX && known.none { it.hash == destination } && packet.size >= start + NAME_HASH.size &&
            NAME_HASH.indices.all { packet[start + it] == NAME_HASH[it] }
    }

    fun note(announce: ParsedRnsAnnounce, hops: Int) {
        val info = LxmfCodec.parsePropagationAnnounceAppData(announce.appData) ?: return
        val hash = announce.destinationHash.lowercase()
        if (!info.isUsable() || !ContactMailboxes.isValidHash(hash)) return
        synchronized(this) { _found.value = (_found.value.filter { it.hash != hash } + HeardMailbox(hash, hops)).sortedBy { it.hops } }
    }

    fun clear() {
        _found.value = emptyList()
    }

    private companion object {
        const val MAX = 8
        const val HEADER_2_FLAG = 0x40
        const val HEADER_1_BYTES = 19
        const val HEADER_2_BYTES = 35
        const val PUBLIC_KEY_BYTES = 64
        val NAME_HASH: ByteArray = MessageDigest.getInstance("SHA-256").digest("lxmf.propagation".toByteArray()).copyOf(10)
    }
}
