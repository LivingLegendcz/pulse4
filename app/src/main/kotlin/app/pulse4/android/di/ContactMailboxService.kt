package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Mailbox
import app.pulse4.android.data.NetworkRestriction
import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.ContactMailboxes
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Kdo má jakou schránku. Zpráva se má uložit tam, odkud si ji příjemce vyzvedává, a ne do schránky odesílatele;
 * k tomu si kontakty adresy svých schránek navzájem řeknou:
 *  - při párování je první schránka v párovacím kódu;
 *  - po každé změně seznamu (a novému kontaktu) odejde zpráva [Kinds.CONTACT_MAILBOX].
 *
 * Schránky kontaktů slouží jen k odesílání jim. Do vlastního seznamu uživatele se nikdy nepřidávají.
 */
class ContactMailboxService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    /** Předá schránky kontaktu transportu (`ReticulumBridge.setContactMailboxes`). */
    private val register: (contact: String, mailboxes: List<String>) -> Unit,
    /** Zprávy pro kontakt čekají na odeslání do nové schránky. */
    private val onQueued: () -> Unit = {},
) {
    @Serializable
    internal data class Received(val mailboxes: List<String>, val version: Long)

    @Serializable
    internal data class Sent(val version: Long, val eventId: String, val atMs: Long, val done: Boolean = false)

    @Serializable
    internal data class State(
        val own: List<String> = emptyList(),
        val ownVersion: Long = 0L,
        val received: Map<String, Received> = emptyMap(),
        val sent: Map<String, Sent> = emptyMap(),
    )

    private val lock = Any()
    private val changed = ConcurrentHashMap.newKeySet<String>()

    /**
     * Čtení a zápis stavu vcelku. Obsluha přijaté zprávy běží uvnitř databázové transakce, proto se i jinde bere
     * nejdřív transakce a teprve pak zámek; v opačném pořadí by na sebe obě strany čekaly.
     */
    private fun <T> exclusively(block: () -> T): T =
        db().runInTransaction(java.util.concurrent.Callable { synchronized(lock) { block() } })

    private fun load(): State =
        settings.getRaw(KEY)?.let { raw -> runCatchingCancellable { json.decodeFromString<State>(raw) }.getOrNull() } ?: State()

    private fun save(state: State) = settings.put(KEY, json.encodeToString(state))

    fun mailboxesOf(contact: String): List<String> = load().received[contact]?.mailboxes.orEmpty()

    /** Schránka do vlastního párovacího kódu. */
    fun ownForPairingCode(): String? = advertised(settings.mailboxes).firstOrNull()

    /**
     * Spouští se před každou synchronizací: předá transportu známé schránky kontaktů a kontaktům, které ještě nemají
     * platný seznam našich schránek, ho zařadí do fronty.
     */
    fun maintain(nowMs: Long = System.currentTimeMillis()) {
        val contacts = db().contacts().allNow().map { it.identity }
        val self = selfId()
        val messages = ArrayList<OutboxItem>()
        val state = exclusively {
            val before = load()
            val own = advertised(settings.mailboxes)
            val version = if (own == before.own) before.ownVersion else maxOf(nowMs, before.ownVersion + 1)
            val sent = HashMap<String, Sent>()
            for (contact in contacts) {
                val last = before.sent[contact]?.let(::withDeliveryState)
                val nothingToSay = version == 0L || (last == null && own.isEmpty())
                if (nothingToSay || (last != null && isCurrent(last, version, nowMs))) {
                    last?.let { sent[contact] = it }
                    continue
                }
                val item = message(self, contact, own, version, nowMs)
                messages += item
                sent[contact] = Sent(version, item.eventId, nowMs)
            }
            val known = contacts.toSet()
            State(own, version, before.received.filterKeys { it in known }, sent).also { if (it != before) save(it) }
        }
        // Neodeslaný starší seznam se nahradí, platí jen poslední.
        messages.forEach(outbox::enqueueReplacing)
        for ((contact, received) in state.received) register(contact, received.mailboxes)
    }

    private fun withDeliveryState(sent: Sent): Sent =
        if (!sent.done && deliveryState(sent) == DeliveryState.ACKED) sent.copy(done = true) else sent

    /**
     * Kontakt aktuální seznam má, je na cestě, nebo čeká na aktualizaci jeho aplikace (pak se do fronty vrátí sám,
     * viz `PeerCapabilityExchange`). Ztracený se po [RETRY_MS] pošle znovu.
     */
    private fun isCurrent(sent: Sent, version: Long, nowMs: Long): Boolean =
        sent.version == version && (sent.done || nowMs - sent.atMs < RETRY_MS || deliveryState(sent) in WAITING)

    private fun deliveryState(sent: Sent): DeliveryState? =
        db().outbox().find(sent.eventId)?.let { row -> runCatchingCancellable { DeliveryState.valueOf(row.state) }.getOrNull() }

    private fun message(self: String, contact: String, own: List<String>, version: Long, nowMs: Long): OutboxItem {
        val wire = MessageBuilder(self).build(
            recipient = contact,
            kind = Kinds.CONTACT_MAILBOX,
            objectType = ContactMailboxes.OBJECT_TYPE,
            objectId = ContactMailboxes.OBJECT_ID,
            objectVersion = version,
            payload = ContactMailboxes(own).encode(),
            nowMs = nowMs,
        )
        return OutboxItem(
            eventId = wire.envelope.eventId, recipient = contact, kind = Kinds.CONTACT_MAILBOX,
            objectType = ContactMailboxes.OBJECT_TYPE, objectId = ContactMailboxes.OBJECT_ID, objectVersion = version,
            grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
        )
    }

    /**
     * Kontakt [contact] se právě uložil, nebo nás spároval on. V jeho telefonu můžeme být noví (odebral si nás a přidal
     * znovu), proto mu při další synchronizaci odejde náš seznam znovu, i když ho dřív potvrdil. [mailbox] je schránka
     * z jeho párovacího kódu, pokud ji kód nesl.
     */
    fun onPaired(contact: String, mailbox: String?) {
        if (mailbox == null) {
            exclusively { load().let { if (contact in it.sent) save(it.copy(sent = it.sent - contact)) } }
            return
        }
        val next = exclusively {
            val state = load().let { it.copy(sent = it.sent - contact) }
            val known = state.received[contact]
            // Kód je čerstvější než dřívější zpráva; její verze zůstává, aby ji další zpráva nahradila.
            val received = Received((listOf(mailbox) + known?.mailboxes.orEmpty()).distinct().take(ContactMailboxes.MAX), known?.version ?: 0L)
            save(state.copy(received = state.received + (contact to received)))
            received
        }
        register(contact, next.mailboxes)
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.CONTACT_MAILBOX to KindHandler { env, payload, _, _ ->
            val parsed = ContactMailboxes.parse(payload)
            if (parsed == null || env.objectVersion <= 0L) {
                HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            } else {
                store(env.author, Received(parsed.mailboxes, env.objectVersion))
            }
        },
    )

    private fun store(contact: String, received: Received): HandlerResult = synchronized(lock) {
        val state = load()
        val known = state.received[contact]
        if (known != null && received.version <= known.version) return HandlerResult.Stale
        save(state.copy(received = state.received + (contact to received)))
        if (known?.mailboxes.orEmpty() != received.mailboxes) changed += contact
        HandlerResult.Applied
    }

    /** Po zapsání přijaté zprávy (mimo transakci): co leží v dřívější schránce, se nabídne nové. */
    fun afterReceive(nowMs: Long = System.currentTimeMillis()) {
        val contacts = changed.toList()
        if (contacts.isEmpty()) return
        changed.removeAll(contacts.toSet())
        var waiting = 0
        for (contact in contacts) {
            register(contact, mailboxesOf(contact))
            waiting += outbox.requeuePermanentFailures(nowMs, recipient = contact) + outbox.redepositStored(nowMs, contact)
        }
        if (waiting > 0) runCatchingCancellable { onQueued() }
    }

    companion object {
        /** Patří k identitě: jde do zálohy identity (ne nastavení) a při změně klíče kontaktu ji upraví `IdentityRemap`. */
        const val KEY = "connection.contactMailboxes"
        internal const val RETRY_MS = 7L * 24 * 3600 * 1000
        private val WAITING = setOf(DeliveryState.QUEUED, DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.REJECTED_BY_PEER)
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        /**
         * Změna identity [oldId] na [newId] v uloženém stavu [raw]; `null`, když se nic nemění. Při podepsané změně
         * ([sameApp]) běží za novým klíčem stejná aplikace, takže její schránky platí dál (novější oznámení vyhrává).
         * Jinak může jít o jiný telefon bez schránky, který by nic neoznámil: schránky se zapomenou. Náš seznam se
         * protistraně pošle znovu; při změně vlastní identity ([own]) všem.
         */
        internal fun remap(raw: String?, oldId: String, newId: String, sameApp: Boolean, own: Boolean): String? {
            val state = raw?.let { runCatchingCancellable { json.decodeFromString<State>(it) }.getOrNull() } ?: return null
            val moved = listOfNotNull(state.received[newId], state.received[oldId]?.takeIf { sameApp }).maxByOrNull { it.version }
            val received = state.received - oldId + (moved?.let { mapOf(newId to it) } ?: emptyMap())
            val next = state.copy(received = received, sent = if (own) emptyMap() else state.sent - oldId - newId)
            val touched = own || oldId in state.received || oldId in state.sent
            return json.encodeToString(next).takeIf { touched && next != state }
        }

        /**
         * Co se oznamuje kontaktům: zapnuté schránky v pořadí uživatele, ale ty omezené na jeden druh sítě až na konec,
         * protože se z nich vyzvedává jen někdy.
         */
        internal fun advertised(mailboxes: List<Mailbox>): List<String> =
            mailboxes.filter { it.enabled }.sortedBy { it.network != NetworkRestriction.ANY }.map { it.hash }.take(ContactMailboxes.MAX)
    }
}
