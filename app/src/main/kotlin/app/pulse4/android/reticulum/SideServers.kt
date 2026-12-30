package app.pulse4.android.reticulum

import app.pulse4.android.data.RelayServer

/** Server vedle hlavního: [server] se používá jen s kontakty [contacts] (adresa -> veřejný klíč); [routed] už přes něj i posílají. */
data class SideServer(val server: RelayServer, val contacts: Map<String, String>, val routed: Set<String>)

/**
 * Propojovací servery domluvené jen s některými kontakty. Každý má vlastní spojení (vedlejší [ReticulumBridge]), které
 * se spouští a zastavuje s hlavním, takže se všechny obejdou v jedné dávce. Server se dozví jen o kontaktech, se kterými
 * je domluvený.
 */
internal class SideServers(private val isRunning: () -> Boolean, private val create: (server: () -> RelayServer) -> ReticulumBridge) {
    private class Entry(@Volatile var plan: SideServer) {
        lateinit var bridge: ReticulumBridge
    }

    @Volatile
    private var entries: Map<String, Entry> = emptyMap()

    fun all(): List<ReticulumBridge> = entries.values.map { it.bridge }

    operator fun get(serverKey: String): ReticulumBridge? = entries[serverKey]?.bridge

    /** Vedlejší most, přes který se posílá kontaktu; `null` = přes hlavní server. */
    fun routeOf(contact: String): ReticulumBridge? = entries.values.firstOrNull { contact in it.plan.routed }?.bridge

    fun withContact(contact: String): List<ReticulumBridge> = entries.values.filter { contact in it.plan.contacts }.map { it.bridge }

    fun start() = all().forEach { it.ensureStarted() }

    fun stop() = all().forEach { it.stop() }

    fun removeContact(contact: String) {
        for (entry in entries.values) {
            if (contact in entry.plan.contacts) entry.bridge.removeContact(contact)
            entry.plan = entry.plan.let { it.copy(contacts = it.contacts - contact, routed = it.routed - contact) }
        }
    }

    /** Nahradí seznam; [mailboxesOf] = schránky kontaktu. Spojení, kterých se změna netýká, zůstanou. */
    @Synchronized
    fun apply(plans: List<SideServer>, mailboxesOf: (String) -> List<String>) {
        val before = entries
        val next = LinkedHashMap<String, Entry>()
        for (plan in plans) {
            val key = plan.server.key
            val known = before[key]
            val gone = known?.plan?.contacts?.keys.orEmpty() - plan.contacts.keys
            val entry = known?.also { it.plan = plan } ?: Entry(plan).also { e -> e.bridge = create { e.plan.server } }
            gone.forEach(entry.bridge::removeContact)
            for ((contact, pub) in plan.contacts) {
                entry.bridge.addContact(pub)
                entry.bridge.setContactMailboxes(contact, mailboxesOf(contact))
            }
            next[key] = entry
        }
        entries = next
        (before - next.keys).values.forEach { it.bridge.stop() }
        if (isRunning()) start()
    }
}
