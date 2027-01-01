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
 * s ním další žádost s předností nepošle; stejně ji vymění odebrání kontaktu ([onContactRemoved]). Co posílá dál
 * odebraný kontakt nebo telefon, jehož stopu uživatel skryl, už stopu nezakládá. Seznam žádostí i pozvánka jsou jen
 * v tomto telefonu (nastavení mimo zálohu).
 */
class ContactPairingService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val contactDao: () -> ContactDao,
    settings: Settings,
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
    /**
     * Kontakt se právě uložil, nebo nás spároval on; protistrana o nás nemusí nic vědět, takže se jí naše schránka
     * oznámí znovu. `mailbox` je schránka z jejího kódu, pokud ji kód nesl ([ContactMailboxService.onPaired]).
     */
    private val onPaired: (address: String, mailbox: String?) -> Unit = { _, _ -> },
    /** Nová pozvánka do vlastního párovacího kódu. */
    newInvite: () -> String = { Pairing.newInvite() },
) {
    private val lock = Any()
    private val stored = StoredPairingRequests(settings)
    private val ownInvite = OwnInvite(settings, newInvite)

    /** Kontakty, jejichž pozdrav příjem právě zapsal, a čas vzniku toho pozdravu podle hodin odesílatele. */
    private val pairedBack = ConcurrentHashMap<String, Long>()
    private val peerResends = PeerResendThrottle(RESEND_MIN_INTERVAL_MS)
    private val strangerRecords = RecordRate(MAX_RECORDS_PER_MINUTE, RATE_WINDOW_MS)

    /**
     * Audit 2026-12-23 (10, finding 11): signed hellos without the invite have a budget of their own, so a flood of
     * cheap unsigned traces ([StrangerMessage.Unknown]) does not starve real pairing requests.
     */
    private val helloRecords = RecordRate(MAX_RECORDS_PER_MINUTE, RATE_WINDOW_MS)
    private val contacts: ContactDao get() = contactDao()

    /** Žádosti o spárování a stopy neznámých odesílatelů (žádosti s pozvánkou, pak ostatní ověřené, pak stopy). */
    val requests: StateFlow<PairingRequests> get() = stored.flow

    /**
     * Pozvánka, kterou nese vlastní párovací kód ([app.pulse4.sync.PairingPayload.t]). Mění se, když uživatel odmítne
     * žádost, která ji použila, nebo odebere kontakt; kód zobrazený na obrazovce se má překreslit s novou hodnotou.
     */
    val invite: StateFlow<String> get() = ownInvite.flow

    /**
     * Uloží kontakt s klíčem [pub] (QR kód, vložený text nebo přijatá žádost), pošle mu pozdrav a zruší čekání fronty
     * na něj. [claimedAddress] je adresa uvedená v kódu; musí odpovídat adrese odvozené z klíče.
     *
     * @param invite pozvánka z kódu protistrany; pozdrav ji vrátí, aby protistrana poznala, že jde o její kód
     * @param mailbox schránka z kódu protistrany; ukládá se do ní už pozdrav
     * @param checked uživatel porovnal kontrolní kód; `false` u kontaktu, který předal někdo jiný ([IntroductionService])
     */
    fun saveContact(
        pub: String,
        claimedAddress: String?,
        name: String,
        invite: String? = null,
        nowMs: Long = System.currentTimeMillis(),
        mailbox: String? = null,
        checked: Boolean = true,
    ): PairingOutcome {
        val me = self()
        // Adresa se odvodí dřív, než se klíč zapíše do transportu: podvržený kód v něm nesmí nic změnit. Dřív se klíč
        // nejdřív zaregistroval a při neshodě zase odebral, i když ho tam držel úklid po odebraném kontaktu.
        val address = runCatchingCancellable { addressOf(pub) }.getOrNull()
        return when {
            pub == me.pub || address == me.id -> PairingOutcome.OwnCode
            address == null || (claimedAddress != null && !Pairing.addressMatches(claimedAddress, address)) -> PairingOutcome.AddressMismatch
            else -> {
                val contact = ContactRow(address, ContactHello.cleanName(name).ifEmpty { Pairing.fingerprint(pub) }, pub, Pairing.fingerprint(pub), if (checked) nowMs else -nowMs)
                storeContact(me, contact, invite, mailbox, nowMs)
            }
        }
    }

    /** Zapíše ověřený kontakt (klíč do transportu, řádek do databáze), pošle mu pozdrav a hned zkusí, co pro něj čeká. */
    private fun storeContact(me: PairingSelf, contact: ContactRow, invite: String?, mailbox: String?, nowMs: Long): PairingOutcome {
        val address = contact.identity
        val registered = registerKey(contact.publicKeyB64)
        if (!Pairing.addressMatches(registered, address)) {
            // Transport z klíče odvodil jinou adresu než aplikace: takový kontakt by nešel oslovit. Co se právě
            // zapsalo, se z transportu vrátí (klíč skutečného kontaktu se stejnou adresou zůstává).
            if (contacts.get(registered) == null) unregisterKey(registered)
            return PairingOutcome.AddressMismatch
        }
        contacts.upsert(contact)
        runCatchingCancellable { onPaired(address, mailbox) }
        update { it.paired(address, nowMs) }
        // Vlastní uložení kontaktu se nebrzdí (na rozdíl od podnětů protistrany v [afterReceive]).
        outbox.sendWaitingNow(address, nowMs, forgetDeposit)
        // Opakované uložení téhož kontaktu neposílá další pozdrav vedle toho, který ještě neodešel.
        outbox.enqueueReplacing(ContactHello.message(me.id, me.pub, me.name, address, nowMs, invite))
        runCatchingCancellable { onQueued() }
        return PairingOutcome.Saved(address, contact.displayName)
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
        synchronized(lock) {
            val invited = stored.value.requests.firstOrNull { it.address == address.lowercase() }?.invited == true
            update { it.decline(address) }
            if (invited) ownInvite.rotate()
        }
    }

    /**
     * Skrytí stopy neznámého odesílatele: zmizí a další neověřené zprávy z téže adresy ji už nevrátí. Adresa není
     * ověřená, takže se neblokuje (mohla by patřit někomu jinému): žádost o spárování s klíčem z ní projde dál.
     */
    fun dismiss(address: String, nowMs: Long = System.currentTimeMillis()) = update { it.dismiss(address, nowMs) }

    /**
     * Kontakt [address] byl odebrán. Jeho telefon o tom neví a posílá dál (sdílená data, žádosti), dokud mu nedojde,
     * že nikdo neodpovídá; ty zprávy se už neukazují jako neznámý odesílatel, kterého má uživatel naskenovat. Odebraný
     * kontakt navíc zná kód tohoto telefonu, proto se vymění pozvánka: žádost, kterou by poslal podle starého kódu,
     * přijde potichu a s upozorněním, ne s oznámením. Spárovat se s ním jde dál (jeho kód, nebo nový kód tohoto telefonu).
     */
    fun onContactRemoved(address: String, nowMs: Long = System.currentTimeMillis()) {
        synchronized(lock) {
            update { it.removed(address, nowMs) }
            ownInvite.rotate()
        }
    }

    /** Z transportu (`ReticulumBridge.onUnknownSender`): zpráva od odesílatele mimo kontakty, sama se zahodila. */
    fun onUnknownSender(msg: StrangerMessage, nowMs: Long = System.currentTimeMillis()) {
        if (contacts.get(msg.address) != null) return
        val invited = msg is StrangerMessage.Hello && Pairing.sameInvite(msg.invite, ownInvite.current)
        val (change, entry) = synchronized(lock) {
            // Záplava zpráv od mnoha neznámých adres nesmí zahltit zápisy: nejvýš [MAX_RECORDS_PER_MINUTE] za minutu.
            // Pozdrav s platnou pozvánkou se do limitu nepočítá (záplava cizích zpráv ho nesmí zahodit); takových
            // žádostí je nejvýš [PairingRequests.MAX_REQUESTS] a další se nezapisují.
            val budget = if (msg is StrangerMessage.Hello) helloRecords else strangerRecords
            if (!invited && !budget.allows(nowMs)) return
            val (next, change) = stored.value.record(msg, nowMs, invited)
            stored.put(next)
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
        // Z podnětu protistrany nejvýš jednou za [RESEND_MIN_INTERVAL_MS]: kontakt, který posílá pozdravy dokola, tím
        // nevynutí opakované nahrávání všeho, co pro něj na uzlu leží.
        val resent = greeted.keys.filter { peerResends.allows(it, nowMs) }.onEach {
            runCatchingCancellable { onPaired(it, null) }
            outbox.sendWaitingNow(it, nowMs, forgetDeposit)
        }
        if (resent.isNotEmpty()) runCatchingCancellable { onQueued() }
    }

    private fun update(change: (PairingRequests) -> PairingRequests) = synchronized(lock) { stored.put(change(stored.value)) }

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

/** Seznam žádostí o spárování uložený v nastavení tohoto telefonu; zapisuje se pod zámkem služby. */
private class StoredPairingRequests(private val settings: Settings) {
    private val state: MutableStateFlow<PairingRequests> by lazy {
        MutableStateFlow(PairingRequests.decode(settings.getRaw(ContactPairingService.KEY)).expire(System.currentTimeMillis()))
    }
    val flow: StateFlow<PairingRequests> get() = state.asStateFlow()
    val value: PairingRequests get() = state.value

    fun put(next: PairingRequests) {
        if (next == state.value) return
        settings.put(ContactPairingService.KEY, next.encode())
        state.value = next
    }
}

/** Pozvánka vlastního párovacího kódu uložená v nastavení tohoto telefonu; první čtení ji založí. */
private class OwnInvite(private val settings: Settings, private val create: () -> String) {
    private val state: MutableStateFlow<String> by lazy {
        MutableStateFlow(
            Pairing.cleanInvite(settings.getRaw(ContactPairingService.KEY_INVITE))
                ?: create().also { settings.put(ContactPairingService.KEY_INVITE, it) },
        )
    }
    val flow: StateFlow<String> get() = state.asStateFlow()
    val current: String get() = state.value

    /** Nová pozvánka: kdo zná dosavadní kód, už podle něj žádost s předností nepošle. */
    fun rotate() {
        val next = create()
        settings.put(ContactPairingService.KEY_INVITE, next)
        state.value = next
    }
}

/** Nejvýš [max] zápisů za [windowMs]; volá se pod zámkem služby. */
private class RecordRate(private val max: Int, private val windowMs: Long) {
    private var windowStartMs = 0L
    private var records = 0

    fun allows(nowMs: Long): Boolean {
        if (nowMs - windowStartMs !in 0 until windowMs) {
            windowStartMs = nowMs
            records = 0
        }
        return ++records <= max
    }
}

/**
 * Podněty protistrany k opětovnému odeslání, nejvýš jeden za [minIntervalMs] na adresu. Vlastní uložení kontaktu se
 * sem nepočítá: těsně po něm nesmí první pozdrav protistrany zůstat bez odezvy.
 */
private class PeerResendThrottle(private val minIntervalMs: Long) {
    private val last = ConcurrentHashMap<String, Long>()

    fun allows(address: String, nowMs: Long): Boolean {
        val before = last[address]
        if (before != null && nowMs - before in 0 until minIntervalMs) return false
        last[address] = nowMs
        return true
    }
}

/** Co pro protistranu čeká v telefonu nebo leží na uzlu, jde hned znovu (bez prodlevy z dob, kdy nás neznala). */
private fun OutboxManager.sendWaitingNow(address: String, nowMs: Long, forgetDeposit: (eventId: String, recipient: String) -> Unit) {
    resumeRecipient(address, nowMs, resendInFlight = true)
    redepositStored(nowMs, address) { forgetDeposit(it.eventId, it.recipient) }
}
