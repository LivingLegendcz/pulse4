package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.CircleMemberKeys
import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Group
import app.pulse4.sync.Ack
import app.pulse4.sync.CapabilityExchange
import app.pulse4.sync.EnqueueResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OPEN_STATES
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.PeerCapabilities
import app.pulse4.sync.PeerCapabilityBook
import app.pulse4.sync.Wire
import app.pulse4.ui.ProtocolStatus

/**
 * Výměna schopností s kontakty v aplikaci (I-09). Vlastní schopnosti jsou druhy zpráv, pro které má příjemce
 * obsluhu ([handledKinds]); pošlou se každému kontaktu, který aktuální verzi ještě nemá (nový kontakt, aktualizace
 * aplikace, kontakt oznámil, že je nezná). Přijaté schopnosti kontaktu vrátí do fronty zprávy, které dřív odmítl jako
 * neznámé, a zprávy druhů, které kontakt podle oznámených schopností nezná, se mu neposílají.
 *
 * Totéž platí pro členy společných kruhů, se kterými se telefon nikdy nespároval a jejichž klíč předal správce
 * (review H2-V01, [peers]): data sdílená do kruhu jim chodí stejně jako kontaktům, takže i u nich musí zpráva
 * neznámého druhu počkat na aktualizaci jejich aplikace, a ne skončit odmítnutá.
 *
 * Evidence leží v nastavení pod [KEY] (identity kontaktů a členů kruhů a jejich druhy zpráv, mimo zálohu).
 */
internal class PeerCapabilityExchange(
    private val settings: Settings,
    private val db: AppDatabase,
    private val outbox: OutboxManager,
    private val handledKinds: () -> Set<String>,
) {
    val book = PeerCapabilityBook(load = { settings.getRaw(KEY) }, save = { settings.put(KEY, it) })

    private val own: PeerCapabilities by lazy { CapabilityExchange.own(handledKinds()) }

    /** Obsluha příchozích schopností pro mapu obsluh příjemce. */
    fun handler(): KindHandler = CapabilityExchange.handler(book, { own }) { peer, kinds, nowMs ->
        outbox.requeueRejectedByPeer(peer, kinds, nowMs)
    }

    /**
     * Zařadí vlastní schopnosti pro kontakty, které je ještě nemají. Kontaktu, kterému už nějaká zpráva se schopnostmi
     * čeká ve frontě, se další nepřidává. Vrací počet zařazených zpráv.
     *
     * Evidence se při tom zbaví identit, které už nejsou kontakty, i když žádný kontakt nezbyl (dřív v ní identita
     * posledního odebraného kontaktu zůstala, dokud nepřibyl jiný).
     */
    fun advertise(selfId: String, nowMs: Long): Int {
        val candidates = book.toAdvertise(peers(selfId), own)
        val targets = if (candidates.isEmpty()) candidates else waitingRecipients().let { waiting -> candidates.filter { it.first !in waiting } }
        if (targets.isEmpty()) return 0
        val builder = MessageBuilder(selfId)
        val version = book.nextOwnVersion(nowMs)
        return targets.count { (peer, seen) ->
            outbox.enqueue(CapabilityExchange.outboxItem(builder, peer, own, seen, nowMs, version)) is EnqueueResult.Queued
        }
    }

    /**
     * S kým se schopnosti vyměňují: kontakty a členové společných kruhů, jejichž klíč předal správce. Člen, se kterým
     * telefon už žádný kruh nesdílí (jeho klíč se ještě chvíli drží kvůli úklidu), mezi ně nepatří: přijímá od nás
     * už jen odebrání sdílených dat a zprávu se schopnostmi by odmítl.
     */
    private fun peers(selfId: String): List<String> {
        val contacts = db.contacts().allNow().map { it.identity }
        val keyed = CircleMemberKeys.decode(settings.getRaw(CircleMemberKeys.KEY)).map { it.identity }.filter { it !in contacts }
        if (keyed.isEmpty()) return contacts
        val circles = db.grants().groupsNow().mapNotNull { row ->
            runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), row.json) }.getOrNull()
        }
        return contacts + keyed.filter { id -> circles.any { CircleMemberKeys.shareCircle(it, id, selfId) } }
    }

    /** Kontakty, kterým už zpráva se schopnostmi čeká ve frontě nebo je na cestě. */
    private fun waitingRecipients(): Set<String> =
        outbox.inFlight().filter { it.kind == Kinds.CAPABILITIES && it.state in OPEN_STATES }.mapTo(HashSet()) { it.recipient }

    /**
     * Zprávy druhů, které příjemce podle oznámených schopností nezná, odloží do jeho aktualizace. Jen druhy, které
     * sama aplikace mezi schopnostmi oznamuje: druh zpracovaný mimo obsluhy příjemce v oznámení žádné verze není,
     * takže jeho nepřítomnost u kontaktu nic neříká a zpráva se pošle jako dřív.
     */
    fun parkUnsupported(nowMs: Long): Int {
        val announced = book.announcedKinds()
        if (announced.isEmpty()) return 0
        val advertised = own.kinds.toSet()
        return outbox.parkUnsupported(nowMs) { recipient, kind ->
            if (kind in advertised) announced[recipient]?.let { kind in it } else null
        }
    }

    /**
     * Odpověď kontaktu na naši zprávu: na zprávu se schopnostmi, nebo odmítnutí jiné zprávy jako neznámého druhu
     * (ostatní odpovědi evidence přeskočí, viz [PeerCapabilityBook.onAck]).
     */
    fun onAck(from: String, ack: Ack) {
        book.onAck(from, ack, outbox.find(ack.refEventId))
    }

    companion object {
        /** Klíč nastavení s evidencí schopností kontaktů (obsahuje identity kontaktů). */
        const val KEY = "peer.capabilities"

        /** Počty a druhy čekajících zpráv pro zprávu o stavu, bez identit; čte databázi, proto mimo hlavní vlákno. */
        fun status(db: AppDatabase, settings: Settings): ProtocolStatus {
            val contacts = db.contacts().allNow().map { it.identity }
            val summary = PeerCapabilityBook(load = { settings.getRaw(KEY) }, save = {}).summary(contacts)
            return ProtocolStatus(contacts.size, summary.announced, summary.legacy, db.outbox().kindsAwaitingPeerUpgrade().groupingBy { it }.eachCount())
        }
    }
}
