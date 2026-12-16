package app.pulse4.android.reticulum

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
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
import app.pulse4.ui.ProtocolStatus

/**
 * Výměna schopností s kontakty v aplikaci (I-09). Vlastní schopnosti jsou druhy zpráv, pro které má příjemce
 * obsluhu ([handledKinds]); pošlou se každému kontaktu, který aktuální verzi ještě nemá (nový kontakt, aktualizace
 * aplikace, kontakt oznámil, že je nezná). Přijaté schopnosti kontaktu vrátí do fronty zprávy, které dřív odmítl jako
 * neznámé, a zprávy druhů, které kontakt podle oznámených schopností nezná, se mu neposílají.
 *
 * Evidence leží v nastavení pod [KEY] (identity kontaktů a jejich druhy zpráv, mimo zálohu).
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
     */
    fun advertise(selfId: String, nowMs: Long): Int {
        val contacts = db.contacts().allNow().map { it.identity }
        if (contacts.isEmpty()) return 0
        val waiting = outbox.inFlight().filter { it.kind == Kinds.CAPABILITIES && it.state in OPEN_STATES }.mapTo(HashSet()) { it.recipient }
        val builder = MessageBuilder(selfId)
        return book.toAdvertise(contacts, own).count { (peer, seen) ->
            peer !in waiting && outbox.enqueue(CapabilityExchange.outboxItem(builder, peer, own, seen, nowMs)) is EnqueueResult.Queued
        }
    }

    /** Zprávy druhů, které příjemce podle oznámených schopností nezná, odloží do jeho aktualizace. */
    fun parkUnsupported(nowMs: Long): Int {
        val announced = book.announcedKinds()
        if (announced.isEmpty()) return 0
        return outbox.parkUnsupported(nowMs) { recipient, kind -> announced[recipient]?.let { kind in it } }
    }

    /** Potvrzení nebo odmítnutí naší zprávy se schopnostmi (ostatní potvrzení se přeskočí). */
    fun onAck(from: String, ack: Ack) {
        if (ack.status == Ack.Status.NEED_SNAPSHOT) return
        book.onAck(from, ack, outbox.find(ack.refEventId))
    }

    companion object {
        /** Klíč nastavení s evidencí schopností kontaktů (obsahuje identity kontaktů). */
        const val KEY = "peer.capabilities"

        /** Počty pro zprávu o stavu, bez identit; čte databázi, proto mimo hlavní vlákno. */
        fun status(db: AppDatabase, settings: Settings): ProtocolStatus {
            val contacts = db.contacts().allNow().map { it.identity }
            val summary = PeerCapabilityBook(load = { settings.getRaw(KEY) }, save = {}).summary(contacts)
            return ProtocolStatus(contacts.size, summary.announced, summary.legacy, db.outbox().countAwaitingPeerUpgrade())
        }
    }
}
