package app.pulse4.android.di

import app.pulse4.android.data.Settings
import app.pulse4.android.data.usesGateway
import app.pulse4.android.reticulum.HeardMailbox

/**
 * Schránka, kterou si uživatel může nastavit; [contactName] = používá ji kontakt, `null` = sama se ohlásila v síti.
 * [server] = běží přímo na tomto přidaném serveru; `null` = neběží, nebo to nejde poznat. [answered] = při posledním hledání se ozvala.
 */
data class FoundMailbox(
    val hash: String,
    val contactName: String?,
    val name: String? = null,
    val hops: Int? = null,
    val server: String? = null,
    val answered: Boolean = true,
)

/** Výsledek hledání; [connected] = `false`: telefon se nepřipojil k žádnému serveru, takže o schránkách nic neví. */
data class MailboxSearch(val connected: Boolean, val boxes: List<FoundMailbox>)

/**
 * Schránky, které jde nabídnout uživateli bez vlastní: ty, které používají jeho kontakty (dají se hned ověřit), a ty,
 * které se samy ohlásily, zatímco byl telefon připojený. Sama se nastaví jen ta, která patří k serveru vybranému spolu
 * s ní ([adopt]).
 */
class MailboxFinder(
    private val settings: Settings,
    /** Jméno kontaktu a jeho schránky. */
    private val ofContacts: () -> List<Pair<String, List<String>>>,
    /** Připojí telefon k serveru; `false` = nepovedlo se. */
    private val connect: () -> Boolean,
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

    /** Schránky zapsané u přidaných serverů. Jednou poznaná se nabízí hned, i když se zrovna neozývá. */
    fun onServers(): List<FoundMailbox> = known().filter { it.server != null }

    /**
     * Připojí se, ověří přes server, ke kterým schránkám vede cesta, a do [maxWaitMs] čeká, jestli se ohlásí nějaká
     * další. První je ta nejvhodnější: běží na přidaném serveru, jinak ji používá kontakt, jinak ta nejblíž. Cizí
     * schránka, která se neozvala, se vynechá: nedá se poznat, čí je a jestli ještě funguje.
     */
    fun search(maxWaitMs: Long): MailboxSearch {
        if (!connect()) return MailboxSearch(connected = false, onServers().map { it.copy(answered = false) })
        val deadline = System.currentTimeMillis() + maxWaitMs
        // Když se už nějaká ohlásila, na ostatní se čeká jen chvíli: jedna zaniklá nesmí zdržet celý výběr.
        val answered = reachable(known().map { it.hash }, if (heard().isEmpty()) maxWaitMs else minOf(maxWaitMs, SHORT_WAIT_MS)).toSet()
        while (answered.isEmpty() && heard().isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        val live = answered + heard().map { it.hash }
        val boxes = known().map { it.copy(answered = it.hash in live) }.filter { it.answered || it.server != null }.sortedWith(compareBy({ it.server == null }, { !it.answered }, { it.contactName == null }, { it.hops ?: UNKNOWN_HOPS }))
        return MailboxSearch(connected = true, boxes)
    }

    /**
     * Server a jeho schránka jsou pro uživatele jedna volba: u tlačítka, kterým server potvrdil, stálo, že se schránka
     * na něm začne používat také. Platí, dokud si schránku sám neodebere.
     */
    fun followServer(follow: Boolean = true) = settings.put(KEY_FOLLOW, follow.toString())

    /**
     * Začne používat schránku, která běží na hlavním serveru, pokud si ji uživatel vybral spolu s ním ([followServer]) a
     * žádnou jinou nemá. Nejdřív ji vyzkouší: blízcí by jinak ukládali zprávy tam, odkud si je telefon nevyzvedne.
     */
    fun adopt(works: (hash: String) -> Boolean): FoundMailbox? = synchronized(adopting) {
        fun wanted() = settings.getRaw(KEY_FOLLOW) == "true" && settings.mailboxes.isEmpty() && settings.networkMode.usesGateway
        if (!wanted()) return null
        val main = settings.relayServers.firstOrNull { it.enabled }?.key
        // Zkouška trvá i půl minuty a uživatel mohl mezitím rozhodnout jinak.
        onServers().firstOrNull { it.server == main && works(it.hash) }?.takeIf { wanted() }?.also(::use)
    }

    private val adopting = Any()

    fun use(mailbox: FoundMailbox) {
        settings.addMailbox(mailbox.hash, mailbox.contactName ?: mailbox.name)
        // Cizí už nejsou potřeba; ty na přidaných serverech zůstanou u nich zapsané.
        store(onServers().map { HeardMailbox(it.hash, 0, it.name, it.server) })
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
        if (next != before) store(next)
    }

    private fun store(rows: List<HeardMailbox>) =
        settings.put(KEY, rows.joinToString("\n") { "${it.hash},${it.hops},${it.server.orEmpty()},${it.name.orEmpty()}" })

    companion object {
        /** Ohlášené schránky; jen v tomto telefonu, do zálohy nepatří. */
        const val KEY = "mailbox.heard"

        /** Používat i schránku, která běží na vybraném serveru? */
        const val KEY_FOLLOW = "mailbox.with.server"
        const val SEARCH_MS = 12_000L
        private const val MAX_REMEMBERED = 4
        private const val POLL_MS = 250L
        private const val SHORT_WAIT_MS = 5_000L
        private const val UNKNOWN_HOPS = Int.MAX_VALUE
        private val STORED = Regex("([0-9a-f]{32})(?:,(\\d+),([^,\\n]*),(.*))?")
    }
}
