package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.android.data.RelayServer
import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.SideServer
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.ContactServer
import app.pulse4.sync.ContactServer.Step
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.RejectReason
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.Wire
import app.pulse4.sync.WireMessage
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.concurrent.ConcurrentHashMap

/**
 * S kým se používá který propojovací server. Hlavní server ze seznamu v Nastavení platí pro nové kontakty; s každým
 * kontaktem se jde domluvit na jiném a ostatních se to netýká.
 *
 *  - Změna hlavního serveru nechá stávající kontakty na tom, který s nimi platil ([State.mainSeen]).
 *  - Nabídka jde dosavadním serverem a rozhoduje o ní člověk. Aplikace sama server nepřidá ani se k němu nepřipojí.
 *  - Po souhlasu si telefony vymění zkoušku přes nový server ([ContactServer.Step.TEST]). Data se přes něj začnou posílat,
 *    až protějšek potvrdí, že k němu zkouška došla; do té doby všechno běží po staru.
 */
@Suppress("TooManyFunctions")
class ContactServerService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    /** Předá transportu servery vedle hlavního (`ReticulumBridge.sides`). */
    private val applyServers: (List<SideServer>) -> Unit,
    /** Pošle zprávu jen přes daný server; `false` = není připojený nebo tam zprávu nejde předat. */
    private val sendVia: (serverKey: String, contact: String, wire: ByteArray, eventId: String) -> Boolean,
    private val ownMailbox: () -> String? = { null },
    /** Něco čeká na odeslání. */
    private val onQueued: () -> Unit = {},
) {
    /** Domluvený server; [previous] se ještě do [previousUntilMs] poslouchá, než přejde i protějšek. */
    @Serializable
    data class Route(val server: String, val ref: Long = 0L, val previous: String? = null, val previousUntilMs: Long = 0L)

    enum class Status {
        /** Nabídli jsme a čekáme na odpověď. */
        OFFERED,

        /** Kontakt nabídl nám. */
        INCOMING,

        /** Oba souhlasí, čeká se na zkoušku přes nový server. */
        TESTING,

        /** Kontakt odmítl. */
        DECLINED,

        /** Zkouška do [GIVE_UP_MS] neprošla, zůstává dosavadní server. */
        FAILED,
    }

    @Serializable
    data class Talk(
        val server: String,
        val ref: Long,
        val status: Status,
        val mailbox: String? = null,
        val sinceMs: Long = 0L,
        val heard: Boolean = false,
        val lastTestMs: Long = 0L,
    )

    @Serializable
    data class State(
        val mainSeen: String? = null,
        val routes: Map<String, Route> = emptyMap(),
        val talks: Map<String, Talk> = emptyMap(),
        /** Kontakty, které ještě čekají na potvrzení, že jejich zkouška došla. */
        val replies: Map<String, String> = emptyMap(),
    )

    private val lock = Any()
    private val switched = ConcurrentHashMap.newKeySet<String>()
    private val answers = ConcurrentHashMap.newKeySet<String>()
    private val _state by lazy { MutableStateFlow(load()) }

    /** Pro obrazovky; po každé změně nová hodnota. */
    val state: StateFlow<State> get() = _state

    /** Pořadí zámků jako v [ContactMailboxService]: nejdřív transakce, pak zámek. */
    private fun change(block: (State) -> State): State = db().runInTransaction(java.util.concurrent.Callable { changeInside(block) })

    private fun changeInside(block: (State) -> State): State = synchronized(lock) {
        val before = load()
        block(before).also { if (it != before) settings.put(KEY, json.encodeToString(it)) }
    }

    private fun load(): State = decode(settings.getRaw(KEY))

    private fun main(): String? = settings.relayServers.firstOrNull { it.enabled }?.key

    /** Server, přes který se kontaktu posílá; `null` = žádný není nastavený. */
    fun serverOf(contact: String): String? = load().routes[contact]?.server ?: main()

    private fun State.serverOf(contact: String): String? = routes[contact]?.server ?: main()

    /** Servery domluvené s kontakty (`host:port`), včetně hlavního. */
    fun agreedServers(): Set<String> = load().routes.values.mapTo(HashSet()) { it.server }

    /** Kontakty, které zůstaly na serveru [server], protože je na něm drží domluva. */
    fun contactsOn(server: String): Set<String> = load().let { s -> s.routes.filterValues { it.server == server }.keys }

    /** Spouští se před každou synchronizací a po každé změně: srovná stav s nastavením a předá servery transportu. */
    fun maintain(nowMs: Long = System.currentTimeMillis()) {
        val keys = contactKeys()
        val declines = ArrayList<Pair<String, Talk>>()
        val next = change { before ->
            val main = main()
            var s = before.copy(
                mainSeen = main,
                routes = before.routes.filterKeys { it in keys },
                talks = before.talks.filterKeys { it in keys },
                replies = before.replies.filterKeys { it in keys },
            )
            s = s.copy(routes = afterMainChange(before.mainSeen, main, keys.keys, s.routes))
            val expired = s.talks.filterValues { it.status == Status.TESTING && nowMs - it.sinceMs >= GIVE_UP_MS }
            expired.forEach { (contact, talk) -> declines += contact to talk }
            s.copy(
                talks = s.talks + expired.mapValues { it.value.copy(status = Status.FAILED) },
                routes = s.routes.mapValues { (_, r) -> if (r.previous != null && nowMs >= r.previousUntilMs) r.copy(previous = null) else r },
            )
        }
        declines.forEach { (contact, talk) -> enqueue(contact, ContactServer(Step.DECLINE, talk.server, talk.ref), nowMs) }
        _state.value = next
        applyServers(plan(next, keys))
    }

    /** Hlavní server se změnil: s kým platil ten dřívější, s tím platí dál. Odebraný nebo vypnutý server už nedrží nikoho. */
    private fun afterMainChange(seen: String?, main: String?, contacts: Set<String>, routes: Map<String, Route>): Map<String, Route> {
        if (seen == null || seen == main) return routes
        val kept = settings.relayServers.any { it.enabled && it.key == seen }
        return if (kept) contacts.filter { it !in routes }.associateWith { Route(seen) } + routes else routes.filterValues { it.server != seen }
    }

    /** Kontakty i ti odebraní, kterým ještě odcházejí žádosti o smazání dat. */
    private fun contactKeys(): Map<String, String> =
        PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY)).associate { it.identity to it.publicKeyB64 } +
            db().contacts().allNow().associate { it.identity to it.publicKeyB64 }

    private fun plan(state: State, keys: Map<String, String>): List<SideServer> {
        val main = main()
        val contacts = LinkedHashMap<String, MutableSet<String>>()
        fun listen(server: String?, contact: String) {
            if (server != null && server != main) contacts.getOrPut(server) { LinkedHashSet() } += contact
        }
        for ((contact, route) in state.routes) {
            listen(route.server, contact)
            listen(route.previous, contact)
        }
        for ((contact, talk) in state.talks) if (talk.status == Status.TESTING) listen(talk.server, contact)
        return contacts.mapNotNull { (key, who) ->
            val address = RelayAddress.parse(key) ?: return@mapNotNull null
            // Server, který je i v seznamu, si nechává svoje omezení na druh sítě.
            val server = settings.relayServers.firstOrNull { it.key == key }?.copy(enabled = true) ?: RelayServer(address.host, address.port)
            SideServer(server, who.associateWith(keys::getValue), who.filterTo(HashSet()) { state.routes[it]?.server == key })
        }
    }

    /** Vejde se další server? Každý znamená jedno spojení navíc při každé kontrole. */
    fun hasRoomFor(server: RelayAddress): Boolean {
        val key = keyOf(server)
        val used = plan(load(), contactKeys()).mapTo(HashSet()) { it.server.key }
        return key == main() || key in used || used.size < MAX_SIDE_SERVERS
    }

    /** Hned po spárování: server z kódu kontaktu [contact] se použije jen s ním. Domluva není potřeba, kontakt na něm je. */
    fun useWith(contact: String, server: RelayAddress) {
        change { it.withRoute(contact, Route(keyOf(server))).copy(talks = it.talks - contact) }
        moved(setOf(contact))
    }

    /** Zpátky na hlavní server bez domluvy; pro případ, že domluvený server přestal fungovat. */
    fun useMain(contact: String) {
        change { it.copy(routes = it.routes - contact, talks = it.talks - contact) }
        moved(setOf(contact))
    }

    /** Nabídne kontaktům přejít na [server]. Dokud nesouhlasí, nic se nemění. */
    fun offer(contacts: Collection<String>, server: RelayAddress, mailbox: String? = ownMailbox(), nowMs: Long = System.currentTimeMillis()) {
        val key = keyOf(server)
        val offers = ArrayList<Pair<String, Talk>>()
        change { state ->
            offers.clear()
            for (contact in contacts) {
                if (state.serverOf(contact) == key) continue
                offers += contact to Talk(key, maxOf(nowMs, (state.talks[contact]?.ref ?: 0L) + 1), Status.OFFERED, mailbox, nowMs)
            }
            state.copy(talks = state.talks + offers)
        }
        offers.forEach { (contact, talk) -> enqueue(contact, ContactServer(Step.OFFER, talk.server, talk.ref, talk.mailbox), nowMs) }
        maintain(nowMs)
        if (offers.isNotEmpty()) onQueued()
    }

    /** Uživatel nabídku kontaktu přijal; server už je ověřený. Jeho schránka se zařadí až za vlastní. */
    fun accept(contact: String, nowMs: Long = System.currentTimeMillis()) {
        var accepted: Talk? = null
        change { state ->
            accepted = state.talks[contact]?.takeIf { it.status == Status.INCOMING }
            accepted?.let { state.copy(talks = state.talks + (contact to it.copy(status = Status.TESTING, sinceMs = nowMs))) } ?: state
        }
        val talk = accepted ?: return
        talk.mailbox?.let { hash -> if (settings.mailboxes.none { it.hash == hash }) settings.addMailbox(hash, first = false) }
        enqueue(contact, ContactServer(Step.ACCEPT, talk.server, talk.ref), nowMs)
        maintain(nowMs)
        onQueued()
    }

    /** Odmítne nabídku, stáhne vlastní, nebo jen uklidí zprávu o výsledku. */
    fun dismiss(contact: String, nowMs: Long = System.currentTimeMillis()) {
        var ended: Talk? = null
        change { state ->
            ended = state.talks[contact]
            state.copy(talks = state.talks - contact)
        }
        ended?.takeIf { it.status in OPEN }?.let {
            enqueue(contact, ContactServer(Step.DECLINE, it.server, it.ref), nowMs)
            onQueued()
        }
        maintain(nowMs)
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.CONTACT_SERVER to KindHandler { env, payload, _, nowMs ->
            val message = ContactServer.parse(payload)
            if (message == null) HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD) else receive(env.author, message, nowMs)
        },
    )

    private fun receive(contact: String, m: ContactServer, nowMs: Long): HandlerResult {
        var applied = false
        changeInside { state ->
            val next = when (m.step) {
                Step.OFFER -> onOffer(state, contact, m, nowMs)
                Step.ACCEPT -> onAccept(state, contact, m, nowMs)
                Step.DECLINE -> onDecline(state, contact, m)
                Step.TEST -> onTest(state, contact, m, nowMs)
            }
            applied = next != null
            next ?: state
        }
        if (applied) answers += contact
        return if (applied) HandlerResult.Applied else HandlerResult.Stale
    }

    private fun onOffer(state: State, contact: String, m: ContactServer, nowMs: Long): State? {
        val known = state.talks[contact]
        val sameServer = known?.server == m.server
        return when {
            // Oba nabídli totéž, nebo ten server s kontaktem už používáme: není se na co ptát.
            (sameServer && known?.status == Status.OFFERED) || state.serverOf(contact) == m.server ->
                state.copy(talks = state.talks + (contact to Talk(m.server, maxOf(m.ref, known?.ref ?: 0L), Status.TESTING, null, nowMs)))
            known != null && known.status in OPEN && known.ref >= m.ref -> null
            else -> state.copy(talks = state.talks + (contact to Talk(m.server, m.ref, Status.INCOMING, m.mailbox, nowMs)))
        }
    }

    private fun onAccept(state: State, contact: String, m: ContactServer, nowMs: Long): State? =
        state.talks[contact]?.takeIf { it.status == Status.OFFERED && it.server == m.server && it.ref == m.ref }
            ?.let { state.copy(talks = state.talks + (contact to it.copy(status = Status.TESTING, sinceMs = nowMs))) }

    private fun onDecline(state: State, contact: String, m: ContactServer): State? {
        val talk = state.talks[contact]?.takeIf { it.ref == m.ref && it.status in OPEN }
        val route = state.routes[contact]?.takeIf { it.ref == m.ref && it.previous != null }
        return when {
            // Kontakt svou nabídku stáhl dřív, než jsme odpověděli.
            talk?.status == Status.INCOMING -> state.copy(talks = state.talks - contact)
            talk != null -> state.copy(talks = state.talks + (contact to talk.copy(status = Status.DECLINED)))
            // My už jsme přešli, kontakt to vzdal: vrátit se tam, kde nás čeká.
            route != null -> {
                switched += contact
                state.copy(routes = state.routes + (contact to Route(checkNotNull(route.previous))), replies = state.replies - contact)
            }
            else -> null
        }
    }

    private fun onTest(state: State, contact: String, m: ContactServer, nowMs: Long): State? {
        val talk = state.talks[contact]?.takeIf { it.server == m.server && (it.status == Status.OFFERED || it.status == Status.TESTING) }
        val wantsReply = !m.done
        val replies = if (wantsReply) state.replies + (contact to m.server) else state.replies
        return when {
            talk != null && m.heard -> {
                val old = state.serverOf(contact)?.takeIf { it != m.server }
                switched += contact
                state.withRoute(contact, Route(m.server, talk.ref, old, nowMs + GIVE_UP_MS)).copy(talks = state.talks - contact, replies = replies)
            }
            talk != null ->
                state.copy(talks = state.talks + (contact to talk.copy(status = Status.TESTING, heard = true, sinceMs = maxOf(talk.sinceMs, 1L))), replies = replies)
            state.serverOf(contact) == m.server && wantsReply -> state.copy(replies = replies)
            else -> null
        }
    }

    /** Po zapsání přijaté zprávy (mimo transakci). */
    fun afterReceive(nowMs: Long = System.currentTimeMillis()) {
        if (answers.isEmpty() && switched.isEmpty()) return
        answers.clear()
        val moved = switched.toSet()
        switched.removeAll(moved)
        moved(moved, nowMs)
    }

    private fun moved(contacts: Set<String>, nowMs: Long = System.currentTimeMillis()) {
        maintain(nowMs)
        for (contact in contacts) {
            // Co leží ve schránce, kam se kontakt novou cestou nemusí dostat, se nabídne znovu.
            outbox.requeuePermanentFailures(nowMs, recipient = contact)
            outbox.redepositStored(nowMs, contact)
            outbox.resumeRecipient(contact, nowMs)
        }
        runCatchingCancellable { onQueued() }
    }

    /** Po navázání spojení: zkoušky, které jsou na řadě. Jdou přímo přes nový server, ne přes frontu. */
    fun sendTests(nowMs: Long = System.currentTimeMillis()) {
        val state = load()
        if (state.talks.isEmpty() && state.replies.isEmpty()) return
        val self = selfId()
        for ((contact, server) in state.replies + state.talks.filterValues { it.status == Status.TESTING }.mapValues { it.value.server }) {
            val talk = state.talks[contact]?.takeIf { it.status == Status.TESTING && it.server == server }
            val asked = state.replies[contact] == server
            if (!asked && (talk == null || nowMs - talk.lastTestMs < pauseBetweenTests(talk, nowMs))) continue
            val ref = talk?.ref ?: state.routes[contact]?.ref?.takeIf { it > 0L } ?: 1L
            val wire = build(self, contact, ContactServer(Step.TEST, server, ref, heard = talk?.heard ?: true, done = talk == null), nowMs)
            if (!runCatchingCancellable { sendVia(server, contact, Wire.encode(wire), wire.envelope.eventId) }.getOrDefault(false)) continue
            change { now ->
                val open = now.talks[contact]?.takeIf { it.server == server }
                now.copy(
                    // Odpověď poslaná před přechodem protějšku nestačí: kdyby se ztratila, zeptá se znovu sám.
                    replies = if (now.replies[contact] == server) now.replies - contact else now.replies,
                    talks = if (open != null) now.talks + (contact to open.copy(lastTestMs = nowMs)) else now.talks,
                )
            }
        }
        _state.value = load()
    }

    /** Nejdřív často, u dlouho nedostupného kontaktu čím dál řidčeji, ať se mu ve schránce nehromadí. */
    private fun pauseBetweenTests(talk: Talk, nowMs: Long): Long = ((nowMs - talk.sinceMs) / TEST_BACKOFF_DIVISOR).coerceIn(TEST_MIN_PAUSE_MS, TEST_MAX_PAUSE_MS)

    private fun build(self: String, contact: String, message: ContactServer, nowMs: Long): WireMessage = MessageBuilder(self).build(
        recipient = contact,
        kind = Kinds.CONTACT_SERVER,
        objectType = ContactServer.OBJECT_TYPE,
        objectId = ContactServer.OBJECT_ID,
        objectVersion = nowMs,
        payload = message.encode(),
        nowMs = nowMs,
    )

    /** Nabídka, souhlas i odmítnutí jdou dosavadní cestou; platí jen poslední. */
    private fun enqueue(contact: String, message: ContactServer, nowMs: Long) {
        val wire = build(selfId(), contact, message, nowMs)
        outbox.enqueueReplacing(
            OutboxItem(
                eventId = wire.envelope.eventId, recipient = contact, kind = Kinds.CONTACT_SERVER,
                objectType = ContactServer.OBJECT_TYPE, objectId = ContactServer.OBJECT_ID, objectVersion = nowMs,
                grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
            ),
        )
    }

    companion object {
        /** Patří k identitě: jde do zálohy identity (ne nastavení) a při změně klíče kontaktu ji upraví `IdentityRemap`. */
        const val KEY = "connection.contactServers"
        const val MAX_SIDE_SERVERS = 4
        const val GIVE_UP_MS = 7L * 24 * 3600 * 1000
        internal const val TEST_MIN_PAUSE_MS = 10 * 60_000L
        internal const val TEST_MAX_PAUSE_MS = 12 * 3600_000L
        private const val TEST_BACKOFF_DIVISOR = 4
        private val OPEN = setOf(Status.OFFERED, Status.INCOMING, Status.TESTING)
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun keyOf(server: RelayAddress) = RelayServer(server.host, server.port).key

        private fun State.withRoute(contact: String, route: Route) = copy(routes = routes + (contact to route))

        private fun decode(raw: String?): State = raw?.let { runCatchingCancellable { json.decodeFromString<State>(it) }.getOrNull() } ?: State()

        /** Změna identity kontaktu [oldId] na [newId]: domluvený server platí dál, rozjednaná domluva končí. `null` = beze změny. */
        internal fun remap(raw: String?, oldId: String, newId: String, own: Boolean): String? {
            val state = decode(raw)
            val route = state.routes[newId] ?: state.routes[oldId]
            val next = state.copy(
                routes = state.routes - oldId + (route?.let { mapOf(newId to it) } ?: emptyMap()),
                talks = if (own) emptyMap() else state.talks - oldId - newId,
                replies = if (own) emptyMap() else state.replies - oldId - newId,
            )
            return json.encodeToString(next).takeIf { next != state }
        }
    }
}
