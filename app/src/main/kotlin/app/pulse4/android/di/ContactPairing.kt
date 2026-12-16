package app.pulse4.android.di

import app.pulse4.android.data.ContactDao
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.ReticulumBridge
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.ContactHello
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.sync.PairingRequest
import app.pulse4.sync.PairingRequests
import app.pulse4.sync.RejectReason
import app.pulse4.sync.StrangerMessage
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Vlastní identita pro pozdrav kontaktu: adresa, veřejný klíč a zobrazované jméno. */
data class PairingSelf(val id: String, val pub: String, val name: String)

/** Výsledek uložení kontaktu z QR kódu nebo z přijaté žádosti o spárování. */
sealed interface PairingOutcome {
    data class Saved(val address: String, val name: String) : PairingOutcome

    /** Adresa v kódu neodpovídá klíči (poškozený nebo podvržený kód). */
    data object AddressMismatch : PairingOutcome

    /** Naskenovaný kód je kód tohoto telefonu. */
    data object OwnCode : PairingOutcome

    /** Žádost už není v seznamu (vyřízená jinde, odmítnutá). */
    data object NoLongerPending : PairingOutcome
}

/**
 * Oboustranné párování kontaktů (H2-01). Párování QR kódem je jednostranné: kdo naskenuje, zná klíč druhé strany, ale
 * druhá strana jeho zprávy bez jeho klíče nepřijme. Proto:
 *  - přidání kontaktu (QR kód nebo přijatá žádost) pošle druhé straně pozdrav s vlastním klíčem a jménem a zruší čekání
 *    fronty na ni (co pro ni leželo v prodlevě nebo na uzlu, jde hned znovu);
 *  - pozdrav od neznámého odesílatele se ukáže jako žádost o spárování s otiskem klíče a přijme ho jen uživatel;
 *  - ostatní zprávy od neznámých se dál zahazují (audit H-7), zůstane jen omezená stopa „kdo se ozval“;
 *  - pozdrav od známého kontaktu potvrzuje, že nás druhá strana spárovala: čekající zprávy pro ni jdou hned znovu.
 * Seznam žádostí je jen v tomto telefonu (nastavení mimo zálohu).
 */
class ContactPairingService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val contactDao: () -> ContactDao,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val self: () -> PairingSelf,
    /** Zaregistruje klíč v transportu a vrátí z něj odvozenou adresu (`ReticulumBridge.addContact`). */
    private val registerKey: (pubB64: String) -> String,
    private val unregisterKey: (address: String) -> Unit,
    /** Ve frontě je něco k odeslání hned (pozdrav, zprávy pro nově spárovaný kontakt). */
    private val onQueued: () -> Unit = {},
    /**
     * Zahodí hotový vklad položky pro schránku (`ReticulumBridge.purgeDepositCache`): kopii, kterou protistrana smazala,
     * když nás neznala, uzel znovu nepřijme; nový vklad má nové šifrování a jiný identifikátor.
     */
    private val forgetDeposit: (eventId: String, recipient: String) -> Unit = { _, _ -> },
    /** Nová nebo změněná žádost či stopa; místo pro upozornění (H2-03). */
    private val onRequestChanged: (PairingRequests.Change, PairingRequest) -> Unit = { _, _ -> },
    /** Adresa (lxmf.delivery) odvozená z veřejného klíče, bez registrace v transportu. */
    private val addressOf: (pubB64: String) -> String = { ReticulumBridge.derivePrimaryDeliveryHash(it) },
) {
    private val lock = Any()
    private val state: MutableStateFlow<PairingRequests> by lazy {
        MutableStateFlow(PairingRequests.decode(settings.getRaw(KEY)))
    }
    private val pairedBack = ConcurrentHashMap.newKeySet<String>()
    private var windowStartMs = 0L
    private var windowRecords = 0
    private val contacts: ContactDao get() = contactDao()

    /** Žádosti o spárování a stopy neznámých odesílatelů, nejnovější první (ověřené žádosti před stopami). */
    val requests: StateFlow<PairingRequests> get() = state.asStateFlow()

    /**
     * Uloží kontakt s klíčem [pub] (QR kód, vložený text nebo přijatá žádost), pošle mu pozdrav a zruší čekání fronty
     * na něj. [claimedAddress] je adresa uvedená v kódu; musí odpovídat adrese odvozené z klíče.
     */
    fun saveContact(pub: String, claimedAddress: String?, name: String, nowMs: Long = System.currentTimeMillis()): PairingOutcome {
        val me = self()
        if (pub == me.pub) return PairingOutcome.OwnCode
        val address = registerKey(pub)
        return if (claimedAddress != null && !Pairing.addressMatches(claimedAddress, address)) {
            if (contacts.get(address) == null) unregisterKey(address)
            PairingOutcome.AddressMismatch
        } else {
            store(me, pub, address, name, nowMs)
        }
    }

    private fun store(me: PairingSelf, pub: String, address: String, name: String, nowMs: Long): PairingOutcome {
        contacts.upsert(ContactRow(address, name, pub, Pairing.fingerprint(pub), nowMs))
        update { it.paired(address) }
        outbox.sendWaitingNow(address, nowMs, forgetDeposit)
        outbox.enqueue(ContactHello.message(me.id, me.pub, me.name, address, nowMs))
        runCatchingCancellable { onQueued() }
        return PairingOutcome.Saved(address, name)
    }

    /** Uživatel porovnal otisk a žádost přijal: kontakt se uloží stejně jako z QR kódu. */
    fun accept(address: String, nowMs: Long = System.currentTimeMillis()): PairingOutcome {
        val request = requests.value.pending.firstOrNull { it.address == address.lowercase() }
        val pub = request?.pub ?: return PairingOutcome.NoLongerPending
        return saveContact(pub, request.address, request.name ?: Pairing.fingerprint(pub), nowMs)
    }

    /** Odmítnutí ověřené žádosti: další pozdravy od této adresy se neukážou (QR kódem se spárovat jde dál). */
    fun decline(address: String) = update { it.decline(address) }

    /** Skrytí stopy neznámého odesílatele. Adresa není ověřená, takže se neblokuje (mohla by patřit někomu jinému). */
    fun dismiss(address: String) = update { it.dismiss(address) }

    /** Z transportu (`ReticulumBridge.onUnknownSender`): zpráva od odesílatele mimo kontakty, sama se zahodila. */
    fun onUnknownSender(msg: StrangerMessage, nowMs: Long = System.currentTimeMillis()) {
        if (contacts.get(msg.address) != null) return
        val (change, entry) = synchronized(lock) {
            // Záplava zpráv od mnoha neznámých adres nesmí zahltit zápisy: nejvýš [MAX_RECORDS_PER_MINUTE] za minutu.
            if (nowMs - windowStartMs !in 0 until RATE_WINDOW_MS) {
                windowStartMs = nowMs
                windowRecords = 0
            }
            if (++windowRecords > MAX_RECORDS_PER_MINUTE) return
            val (next, change) = state.value.record(msg, nowMs)
            if (change != PairingRequests.Change.IGNORED) store(next)
            change to next.requests.firstOrNull { it.address == msg.address }
        }
        if (change != PairingRequests.Change.IGNORED && entry != null) runCatchingCancellable { onRequestChanged(change, entry) }
    }

    /**
     * Z transportu: zprávu přečetl (klíč odesílatele [source] zná, třeba klíč člena kruhu předaný správcem nebo kontakt
     * v úklidu po odebrání), příjemce ji ale odmítl, protože odesílatel není kontakt. Pozdrav se ukáže jako žádost
     * o spárování s otiskem jako od neznámého; nic se nepřijme samo a ostatní zprávy se zahodí jako dřív.
     */
    fun onRefusedHello(source: String, content: String, nowMs: Long = System.currentTimeMillis()) {
        ContactHello.fromKnownSender(source, content, setOf(self().id), nowMs, addressOf)?.let { onUnknownSender(it, nowMs) }
    }

    /** Obsluha pozdravu od známého kontaktu: druhá strana nás spárovala. */
    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.CONTACT_HELLO to KindHandler { env, payload, _, nowMs ->
            val hello = ContactHello.parse(payload)
            val contact = contacts.get(env.author)
            if (hello == null || contact == null || contact.publicKeyB64 != hello.pub) {
                HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            } else {
                // V transakci příjmu: co pro protistranu čeká (i to, co uzel smazal, dokud nás neznala), jde hned znovu.
                outbox.sendWaitingNow(env.author, nowMs, forgetDeposit)
                pairedBack += env.author
                HandlerResult.Applied
            }
        },
    )

    /** Po zapsání přijaté zprávy (mimo transakci): uklidit žádosti spárovaných a hned odeslat, co pro ně čeká. */
    fun afterReceive() {
        val addresses = pairedBack.toList()
        if (addresses.isEmpty()) return
        pairedBack.removeAll(addresses.toSet())
        update { addresses.fold(it) { acc, a -> acc.paired(a) } }
        runCatchingCancellable { onQueued() }
    }

    private fun update(change: (PairingRequests) -> PairingRequests) = synchronized(lock) {
        val next = change(state.value)
        if (next != state.value) store(next)
    }

    private fun store(next: PairingRequests) {
        settings.put(KEY, next.encode())
        state.value = next
    }

    companion object {
        /** Jen v tomto telefonu: do zálohy nastavení nepatří (seznam se tvoří ze zpráv, které právě přišly). */
        const val KEY = "pairing.requests"
        const val MAX_RECORDS_PER_MINUTE = 20
        private const val RATE_WINDOW_MS = 60_000L
    }
}

/** Co pro protistranu čeká v telefonu nebo leží na uzlu, jde hned znovu (bez prodlevy z dob, kdy nás neznala). */
private fun OutboxManager.sendWaitingNow(address: String, nowMs: Long, forgetDeposit: (eventId: String, recipient: String) -> Unit) {
    resetBackoffFor(address, nowMs)
    redepositStored(nowMs, address) { forgetDeposit(it.eventId, it.recipient) }
}
