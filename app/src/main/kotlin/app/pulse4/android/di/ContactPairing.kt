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
 *
 * Pozdrav může poslat kdokoli, kdo zná adresu a klíč tohoto telefonu ze sítě. Proto vlastní párovací kód nese
 * pozvánku ([invite]) a pozdrav ji vrací: jen žádost s platnou pozvánkou (od někoho, komu uživatel kód ukázal) se
 * ohlašuje oznámením a nejde vytlačit jinými. Odmítnutí takové žádosti pozvánku vymění, takže ten, kdo kód zneužil,
 * s ním další žádost s předností nepošle. Seznam žádostí i pozvánka jsou jen v tomto telefonu (nastavení mimo zálohu).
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
    /** Nová pozvánka do vlastního párovacího kódu. */
    private val newInvite: () -> String = { Pairing.newInvite() },
) {
    private val lock = Any()
    private val state: MutableStateFlow<PairingRequests> by lazy {
        MutableStateFlow(PairingRequests.decode(settings.getRaw(KEY)).expire(System.currentTimeMillis()))
    }
    private val inviteState: MutableStateFlow<String> by lazy {
        MutableStateFlow(Pairing.cleanInvite(settings.getRaw(KEY_INVITE)) ?: newInvite().also { settings.put(KEY_INVITE, it) })
    }

    /** Kontakty, jejichž pozdrav příjem právě zapsal, a čas vzniku toho pozdravu podle hodin odesílatele. */
    private val pairedBack = ConcurrentHashMap<String, Long>()
    private val lastResendMs = ConcurrentHashMap<String, Long>()
    private var windowStartMs = 0L
    private var windowRecords = 0
    private val contacts: ContactDao get() = contactDao()

    /** Žádosti o spárování a stopy neznámých odesílatelů (žádosti s pozvánkou, pak ostatní ověřené, pak stopy). */
    val requests: StateFlow<PairingRequests> get() = state.asStateFlow()

    /**
     * Pozvánka, kterou nese vlastní párovací kód ([app.pulse4.sync.PairingPayload.t]). Mění se, když uživatel odmítne
     * žádost, která ji použila; kód zobrazený na obrazovce se má překreslit s novou hodnotou.
     */
    val invite: StateFlow<String> get() = inviteState.asStateFlow()

    /**
     * Uloží kontakt s klíčem [pub] (QR kód, vložený text nebo přijatá žádost), pošle mu pozdrav a zruší čekání fronty
     * na něj. [claimedAddress] je adresa uvedená v kódu; musí odpovídat adrese odvozené z klíče.
     *
     * @param invite pozvánka z kódu protistrany; pozdrav ji vrátí, aby protistrana poznala, že jde o její kód
     */
    fun saveContact(
        pub: String,
        claimedAddress: String?,
        name: String,
        invite: String? = null,
        nowMs: Long = System.currentTimeMillis(),
    ): PairingOutcome {
        val me = self()
        if (pub == me.pub) return PairingOutcome.OwnCode
        // Adresa se odvodí dřív, než se klíč zapíše do transportu: podvržený kód v něm nesmí nic změnit. Dřív se klíč
        // nejdřív zaregistroval a při neshodě zase odebral, i když ho tam držel úklid po odebraném kontaktu.
        val address = runCatchingCancellable { addressOf(pub) }.getOrNull()
        if (address == null || (claimedAddress != null && !Pairing.addressMatches(claimedAddress, address))) {
            return PairingOutcome.AddressMismatch
        }
        if (address == me.id) return PairingOutcome.OwnCode
        val registered = registerKey(pub)
        return if (Pairing.addressMatches(registered, address)) {
            store(me, pub, address, ContactHello.cleanName(name).ifEmpty { Pairing.fingerprint(pub) }, invite, nowMs)
        } else {
            // Transport z klíče odvodil jinou adresu než aplikace: takový kontakt by nešel oslovit. Co se právě
            // zapsalo, se z transportu vrátí (klíč skutečného kontaktu se stejnou adresou zůstává).
            if (contacts.get(registered) == null) unregisterKey(registered)
            PairingOutcome.AddressMismatch
        }
    }

    private fun store(me: PairingSelf, pub: String, address: String, name: String, invite: String?, nowMs: Long): PairingOutcome {
        contacts.upsert(ContactRow(address, name, pub, Pairing.fingerprint(pub), nowMs))
        update { it.paired(address, nowMs) }
        resendWaiting(address, nowMs, userAction = true)
        // Opakované uložení téhož kontaktu neposílá další pozdrav vedle toho, který ještě neodešel.
        outbox.enqueueReplacing(ContactHello.message(me.id, me.pub, me.name, address, nowMs, invite))
        runCatchingCancellable { onQueued() }
        return PairingOutcome.Saved(address, name)
    }

    /** Uživatel porovnal otisk a žádost přijal: kontakt se uloží stejně jako z QR kódu. */
    fun accept(address: String, nowMs: Long = System.currentTimeMillis()): PairingOutcome {
        val request = requests.value.pending.firstOrNull { it.address == address.lowercase() }
        val pub = request?.pub ?: return PairingOutcome.NoLongerPending
        return saveContact(pub, request.address, request.name ?: Pairing.fingerprint(pub), nowMs = nowMs)
    }

    /**
     * Odmítnutí ověřené žádosti: další pozdravy od této adresy se neukážou (QR kódem se spárovat jde dál). Nesla-li
     * žádost pozvánku z vlastního kódu, pozvánka se vymění: kdo kód má a poslal nechtěnou žádost, s ním další žádost
     * s předností nepošle (ani z jiné adresy).
     */
    fun decline(address: String) {
        val invited = synchronized(lock) {
            val request = state.value.requests.firstOrNull { it.address == address.lowercase() }
            update { it.decline(address) }
            request?.invited == true
        }
        if (invited) rotateInvite()
    }

    private fun rotateInvite() = synchronized(lock) {
        val next = newInvite()
        settings.put(KEY_INVITE, next)
        inviteState.value = next
    }

    /** Skrytí stopy neznámého odesílatele. Adresa není ověřená, takže se neblokuje (mohla by patřit někomu jinému). */
    fun dismiss(address: String) = update { it.dismiss(address) }

    /** Z transportu (`ReticulumBridge.onUnknownSender`): zpráva od odesílatele mimo kontakty, sama se zahodila. */
    fun onUnknownSender(msg: StrangerMessage, nowMs: Long = System.currentTimeMillis()) {
        if (contacts.get(msg.address) != null) return
        val invited = msg is StrangerMessage.Hello && Pairing.sameInvite(msg.invite, inviteState.value)
        val (change, entry) = synchronized(lock) {
            // Záplava zpráv od mnoha neznámých adres nesmí zahltit zápisy: nejvýš [MAX_RECORDS_PER_MINUTE] za minutu.
            // Pozdrav s platnou pozvánkou se do limitu nepočítá (záplava cizích zpráv ho nesmí zahodit); takových
            // žádostí je nejvýš [PairingRequests.MAX_REQUESTS] a další se nezapisují.
            if (!invited && !withinRate(nowMs)) return
            val (next, change) = state.value.record(msg, nowMs, invited)
            if (next != state.value) store(next)
            change to next.requests.firstOrNull { it.address == msg.address }
        }
        if (change != PairingRequests.Change.IGNORED && entry != null) runCatchingCancellable { onRequestChanged(change, entry) }
    }

    private fun withinRate(nowMs: Long): Boolean {
        if (nowMs - windowStartMs !in 0 until RATE_WINDOW_MS) {
            windowStartMs = nowMs
            windowRecords = 0
        }
        return ++windowRecords <= MAX_RECORDS_PER_MINUTE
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
        Kinds.CONTACT_HELLO to KindHandler { env, payload, _, _ ->
            val hello = ContactHello.parse(payload)
            val contact = contacts.get(env.author)
            if (hello == null || contact == null || contact.publicKeyB64 != hello.pub) {
                HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            } else {
                // Uvnitř transakce příjmu se jen poznamená; fronta se volá až po jejím zapsání ([afterReceive]).
                pairedBack.merge(env.author, env.createdAtMs, ::maxOf)
                HandlerResult.Applied
            }
        },
    )

    /**
     * Po zapsání přijaté zprávy (mimo transakci): uklidit žádosti spárovaných, zapamatovat si jejich pozdrav jako
     * vyřízený a hned odeslat, co pro ně čeká (i to, co uzel smazal, dokud nás neznali).
     */
    fun afterReceive(nowMs: Long = System.currentTimeMillis()) {
        val greeted = HashMap(pairedBack)
        if (greeted.isEmpty()) return
        greeted.forEach { (address, at) -> pairedBack.remove(address, at) }
        update { greeted.entries.fold(it) { acc, (address, at) -> acc.paired(address, nowMs).helloHandled(address, at, nowMs) } }
        val resent = greeted.keys.count { resendWaiting(it, nowMs, userAction = false) }
        if (resent > 0) runCatchingCancellable { onQueued() }
    }

    /**
     * Co pro [address] čeká v telefonu nebo leží na uzlu, jde hned znovu. Z podnětu protistrany (její pozdrav) nejvýš
     * jednou za [RESEND_MIN_INTERVAL_MS]: kontakt, který posílá pozdravy dokola, tím nevynutí opakované nahrávání
     * všeho, co pro něj na uzlu leží.
     */
    private fun resendWaiting(address: String, nowMs: Long, userAction: Boolean): Boolean {
        if (!userAction) {
            // Jen podněty protistrany se navzájem brzdí; vlastní uložení kontaktu těsně předtím její první pozdrav nezdrží.
            val last = lastResendMs[address]
            if (last != null && nowMs - last in 0 until RESEND_MIN_INTERVAL_MS) return false
            lastResendMs[address] = nowMs
        }
        outbox.sendWaitingNow(address, nowMs, forgetDeposit)
        return true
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

        /** Pozvánka vlastního párovacího kódu; jen v tomto telefonu, do zálohy nastavení nepatří. */
        const val KEY_INVITE = "pairing.invite"
        const val MAX_RECORDS_PER_MINUTE = 20
        const val RESEND_MIN_INTERVAL_MS = 5 * 60_000L
        private const val RATE_WINDOW_MS = 60_000L
    }
}

/** Co pro protistranu čeká v telefonu nebo leží na uzlu, jde hned znovu (bez prodlevy z dob, kdy nás neznala). */
private fun OutboxManager.sendWaitingNow(address: String, nowMs: Long, forgetDeposit: (eventId: String, recipient: String) -> Unit) {
    resetBackoffFor(address, nowMs)
    redepositStored(nowMs, address) { forgetDeposit(it.eventId, it.recipient) }
}
