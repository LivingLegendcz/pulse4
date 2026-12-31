package app.pulse4.android.di

import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.HeardMailbox

/**
 * Schránka, kterou si uživatel může nastavit; [contactName] = používá ji kontakt, `null` = sama se ohlásila v síti.
 * [server] = běží přímo na tomto přidaném serveru; `null` = neběží, nebo to nejde poznat. [answered] = při posledním hledání k ní vedla cesta; jen takovou jde doporučit.
 */
data class FoundMailbox(
    val hash: String,
    val contactName: String?,
    val name: String? = null,
    val hops: Int? = null,
    val server: String? = null,
    val answered: Boolean = false,
)

/**
 * Schránky, které jde nabídnout uživateli bez vlastní: ty, které používají jeho kontakty (dají se hned ověřit), a ty,
 * které se samy ohlásily, zatímco byl telefon připojený. Žádná se nenastaví sama.
 */
class MailboxFinder(
    private val settings: Settings,
    /** Jméno kontaktu a jeho schránky. */
    private val ofContacts: () -> List<Pair<String, List<String>>>,
    private val reachable: (hashes: Collection<String>, maxWaitMs: Long) -> List<String>,
    private val heard: () -> List<HeardMailbox>,
    /** Servery, které má uživatel přidané (`host:port`); schránky na nich mají přednost. */
    val servers: () -> Set<String>,
    private val apply: () -> Unit,
) {
    /** Nic neposílá: co už je známo. Ohlášené se pamatují i po ukončení aplikace. */
    fun known(): List<FoundMailbox> {
        remember(heard())
        val own = servers()
        val heard = stored().map { FoundMailbox(it.hash, null, it.name, it.hops.takeIf { hops -> hops != UNKNOWN_HOPS }, it.server?.takeIf(own::contains)) }
        val contacts = ofContacts().flatMap { (name, hashes) ->
            hashes.map { hash -> (heard.firstOrNull { it.hash == hash } ?: FoundMailbox(hash, null)).copy(contactName = name) }
        }
        return (contacts + heard).distinctBy { it.hash }
    }

    /**
     * Ověří přes server, ke kterým schránkám vede cesta, a do [maxWaitMs] čeká, jestli se ohlásí nějaká další. První
     * je ta nejvhodnější: ozvala se a běží na přidaném serveru, jinak ji používá kontakt, jinak ta nejblíž. Schránka kontaktu bez odpovědi se vynechá.
     */
    fun search(maxWaitMs: Long): List<FoundMailbox> {
        val deadline = System.currentTimeMillis() + maxWaitMs
        // Když se už nějaká ohlásila, na ostatní se čeká jen chvíli: jedna zaniklá nesmí zdržet celý výběr.
        val answered = reachable(known().map { it.hash }, if (heard().isEmpty()) maxWaitMs else minOf(maxWaitMs, SHORT_WAIT_MS)).toSet()
        while (answered.isEmpty() && heard().isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        val live = answered + heard().map { it.hash }
        return known().map { it.copy(answered = it.hash in live) }
            .filter { it.answered || it.contactName == null }
            .sortedWith(compareBy({ !it.answered }, { it.server == null }, { it.contactName == null }, { it.hops ?: UNKNOWN_HOPS }))
    }

    fun use(mailbox: FoundMailbox) {
        settings.addMailbox(mailbox.hash, mailbox.contactName ?: mailbox.name)
        settings.put(KEY, "")
        apply()
    }

    /** Řádek „adresa,vzdálenost,server,název“; do verze 0.2.23 to byly jen adresy oddělené mezerou. */
    private fun stored(): List<HeardMailbox> = STORED.findAll(settings.getRaw(KEY).orEmpty()).map { row ->
        val (hash, hops, server, name) = row.destructured
        HeardMailbox(hash, hops.toIntOrNull() ?: UNKNOWN_HOPS, name.ifEmpty { null }, server.ifEmpty { null })
    }.toList()

    private fun remember(found: List<HeardMailbox>) {
        val before = stored()
        val next = (found + before).sortedBy { it.server == null }.distinctBy { it.hash }.take(MAX_REMEMBERED)
        if (next != before) settings.put(KEY, next.joinToString("\n") { "${it.hash},${it.hops},${it.server.orEmpty()},${it.name.orEmpty()}" })
    }

    companion object {
        /** Ohlášené schránky; jen v tomto telefonu, do zálohy nepatří. */
        const val KEY = "mailbox.heard"
        const val SEARCH_MS = 12_000L
        private const val MAX_REMEMBERED = 4
        private const val POLL_MS = 250L
        private const val SHORT_WAIT_MS = 5_000L
        private const val UNKNOWN_HOPS = Int.MAX_VALUE
        private val STORED = Regex("([0-9a-f]{32})(?:,(\\d+),([^,\\n]*),(.*))?")
    }
}
