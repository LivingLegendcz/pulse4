package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.Introduction
import app.pulse4.sync.Introduction.Step
import app.pulse4.sync.KindHandler
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Pairing
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Kontakt, jehož kontrolní kód uživatel ještě neporovnal: předal ho někdo jiný ([IntroductionService]). Čas uložení má
 * záporný, aby plánovač sdílení poznal i kontakt, který byl mezitím odebraný a znovu předaný.
 */
val ContactRow.unchecked: Boolean get() = verifiedAtMs <= 0L

internal val UNCHECKED_CONTACT: String
    get() = tr(
        "Nejdřív s tímto kontaktem porovnejte kontrolní kód. Najdete ho v Kruzích.",
        "Compare the check code with this contact first. You will find it in Circles.",
    )

/**
 * Seznámení dvou kontaktů přes společného známého ([Introduction]).
 *
 *  - Klíč ani adresa člověka neodejdou, dokud s tím sám nesouhlasil; do té doby ten druhý vidí jen jeho jméno.
 *  - Zdravotní data ani sdílení se nepředávají.
 *  - Prostředník by mohl předat cizí klíč, proto se kontakt uloží jako neověřený ([unchecked]).
 *    Rodinné vazby a obnova identity takový kontakt neberou, dokud uživatel neporovná kontrolní kód ([confirm]).
 *  - Odmítnutí se nikomu neoznámí. Telefon, který není nastavený pro dospělého, žádost stejně potichu zahodí, takže
 *    prostředník z ničeho nepozná, že jde o dítě.
 */
@Suppress("TooManyFunctions", "LongParameterList")
class IntroductionService(
    /** Poskytovatel, ne instance: databáze se po obnově ze zálohy otevírá znovu. */
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val outbox: OutboxManager,
    private val selfId: () -> String,
    private val isAdult: () -> Boolean,
    /** Vlastní děti: ty se párují jen osobně. */
    private val ownChildren: () -> Set<String>,
    /** Rozumí aplikace kontaktu seznámení? `null` = zatím nevíme. */
    private val supports: (contact: String) -> Boolean?,
    /** Vlastní párovací kód bez pozvánky. */
    private val ownCode: () -> String,
    /** Uloží předaný kontakt jako neověřený a pošle mu pozdrav. */
    private val save: (pub: String, name: String, mailbox: String?) -> PairingOutcome,
    private val onQueued: () -> Unit = {},
) {
    /** Seznámení, které vede tento telefon. */
    @Serializable
    data class Mine(
        val ref: String,
        val first: String,
        val second: String,
        val sinceMs: Long,
        val codes: Map<String, String> = emptyMap(),
        /** Oba souhlasili a kontakty jim odešly. */
        val done: Boolean = false,
    ) {
        operator fun contains(contact: String) = contact == first || contact == second
        fun other(contact: String) = if (contact == first) second else first
    }

    enum class Answer { WAITING, AGREED, DECLINED }

    /** [by] chce tento telefon seznámit s člověkem jménem [name]. */
    @Serializable
    data class Asked(val ref: String, val by: String, val name: String, val sinceMs: Long, val answer: Answer = Answer.WAITING, val card: String? = null)

    /** Kdo kontakt předal a na jakém je serveru; ten je potřeba vyřešit i po porovnání kódu ([checked]). */
    @Serializable
    data class Origin(val by: String, val relay: String? = null, val checked: Boolean = false)

    @Serializable
    data class State(
        val mine: List<Mine> = emptyList(),
        val asked: List<Asked> = emptyList(),
        val origins: Map<String, Origin> = emptyMap(),
    ) {
        val waiting: List<Asked> get() = asked.filter { it.answer == Answer.WAITING }
    }

    private val lock = Any()
    private val _state by lazy { MutableStateFlow(load()) }

    /** Pro obrazovky a oznámení. */
    val state: StateFlow<State> get() = _state

    private fun load(): State = decode(settings.getRaw(KEY))

    /** Pořadí zámků jako v [ContactMailboxService]: nejdřív transakce, pak zámek. */
    private fun change(block: (State) -> State): State =
        db().runInTransaction(java.util.concurrent.Callable { changeInside(block) }).also { _state.value = it }

    private fun changeInside(block: (State) -> State): State = synchronized(lock) {
        val before = load()
        block(before).also { if (it != before) settings.put(KEY, json.encodeToString(it)) }
    }

    /** Koho z [contacts] jde seznamovat: ověřené kontakty kromě vlastních dětí; z telefonu dítěte nikoho. */
    fun introducible(contacts: List<ContactRow>): List<ContactRow> {
        if (!isAdult()) return emptyList()
        val children = ownChildren()
        return contacts.filter { !it.unchecked && it.identity !in children }
    }

    /** Má kontakt prokazatelně starší verzi aplikace, která seznámení nezná? */
    fun needsUpdate(contact: String): Boolean = supports(contact) == false

    /** Zeptá se obou; `false`, když to nejde nebo už se na totéž čeká. */
    fun start(first: String, second: String, nowMs: Long = System.currentTimeMillis()): Boolean {
        val people = introducible(db().contacts().allNow()).associateBy { it.identity }
        val possible = first != second && listOf(first, second).all { it in people && !needsUpdate(it) }
        if (!possible) return false
        selfId() // Bez identity nesmí zůstat zapsané seznámení, na které se nikdo nezeptal.
        val mine = Mine(UUID.randomUUID().toString(), first, second, nowMs)
        val next = change { s ->
            val open = s.mine.filterNot { it.done }
            if (open.size >= MAX_MINE || open.any { first in it && second in it }) s else s.copy(mine = s.mine + mine)
        }
        if (mine !in next.mine) return false
        for (contact in listOf(first, second)) {
            enqueue(contact, Introduction(Step.ASK, mine.ref, name = people.getValue(mine.other(contact)).displayName), mine.sinceMs, nowMs)
        }
        queued()
        return true
    }

    /** Zruší vlastní seznámení; u hotového jen uklidí zprávu. */
    fun cancel(ref: String, nowMs: Long = System.currentTimeMillis()) {
        var ended: Mine? = null
        change { s ->
            ended = s.mine.firstOrNull { it.ref == ref }
            s.copy(mine = s.mine.filterNot { it.ref == ref })
        }
        ended?.takeUnless { it.done }?.let { m ->
            listOf(m.first, m.second).forEach { enqueue(it, Introduction(Step.CANCEL, ref), m.sinceMs, nowMs) }
            queued()
        }
    }

    /** Souhlas: teprve teď odejde prostředníkovi vlastní párovací kód. */
    fun agree(ref: String, nowMs: Long = System.currentTimeMillis()) {
        if (!isAdult()) return
        val code = ownCode()
        val agreed = answer(ref, Answer.AGREED) ?: return
        enqueue(agreed.by, Introduction(Step.AGREE, ref, code = code), agreed.sinceMs, nowMs)
        queued()
    }

    /** Odmítnutí zůstane jen v tomto telefonu. */
    fun decline(ref: String) {
        answer(ref, Answer.DECLINED)
    }

    private fun answer(ref: String, answer: Answer): Asked? {
        var found: Asked? = null
        change { s ->
            found = s.waiting.firstOrNull { it.ref == ref }
            s.copy(asked = s.asked.map { if (it == found) it.copy(answer = answer) else it })
        }
        return found
    }

    /** Uživatel porovnal kontrolní kód přímo s kontaktem. */
    fun confirm(contact: String, nowMs: Long = System.currentTimeMillis()) {
        db().runInTransaction {
            db().contacts().get(contact)?.takeIf { it.unchecked }?.let { db().contacts().upsert(it.copy(verifiedAtMs = nowMs)) }
        }
        change { s ->
            val origin = s.origins[contact]?.takeIf { it.relay != null }?.copy(checked = true)
            s.copy(origins = if (origin == null) s.origins - contact else s.origins + (contact to origin))
        }
    }

    fun handlers(): Map<String, KindHandler> = mapOf(
        Kinds.CONTACT_INTRODUCTION to KindHandler { env, payload, _, nowMs ->
            val message = Introduction.parse(payload)
            if (message == null) HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD) else receive(env.author, message, nowMs)
        },
    )

    private fun receive(author: String, m: Introduction, nowMs: Long): HandlerResult = when (m.step) {
        Step.ASK -> {
            // Zahozená žádost vypadá pro prostředníka stejně jako ta, na kterou nikdo neodpověděl.
            changeInside { s -> if (isAdult() && mayAsk(s, author, m)) s.copy(asked = s.asked + Asked(m.ref, author, m.name.orEmpty(), nowMs)) else s }
            HandlerResult.Applied
        }
        Step.AGREE -> onAgree(author, m)
        Step.CARD -> onCard(author, m)
        Step.CANCEL -> {
            // Odmítnuté zůstává v paměti, jinak by šlo zrušením a novou otázkou odmítnutí obejít.
            changeInside { s -> s.copy(asked = s.asked.filterNot { it.ref == m.ref && it.by == author && it.card == null && it.answer != Answer.DECLINED }) }
            HandlerResult.Applied
        }
    }

    /** Odmítnuté seznámení se stejným jménem se od téhož člověka neukáže znovu, dokud si ho telefon pamatuje. */
    private fun mayAsk(s: State, author: String, m: Introduction): Boolean =
        s.asked.none { it.ref == m.ref || (it.by == author && it.name == m.name) } &&
            s.asked.count { it.by == author && it.answer != Answer.DECLINED } < MAX_ASKED_BY_ONE && s.asked.size < MAX_ASKED

    private fun onAgree(author: String, m: Introduction): HandlerResult {
        val code = m.contact()
        val key = db().contacts().get(author)?.publicKeyB64
        // Kontakt smí předat jen vlastní klíč, ten, se kterým je tu spárovaný.
        if (code == null || code.pub != key) return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        var applied = false
        changeInside { s ->
            s.copy(
                mine = s.mine.map {
                    if (it.ref == m.ref && author in it && !it.done && author !in it.codes) {
                        applied = true
                        it.copy(codes = it.codes + (author to Pairing.encode(code.copy(t = null))))
                    } else {
                        it
                    }
                },
            )
        }
        return if (applied) HandlerResult.Applied else HandlerResult.Stale
    }

    private fun onCard(author: String, m: Introduction): HandlerResult {
        var applied = false
        changeInside { s ->
            s.copy(
                asked = s.asked.map {
                    if (it.ref == m.ref && it.by == author && it.answer == Answer.AGREED && it.card == null) {
                        applied = true
                        it.copy(card = m.code)
                    } else {
                        it
                    }
                },
            )
        }
        return if (applied) HandlerResult.Applied else HandlerResult.Stale
    }

    /** Po zapsání přijaté zprávy (mimo transakci) i před každou synchronizací: dokončí, co je připravené, a uklidí staré. */
    fun maintain(nowMs: Long = System.currentTimeMillis()) {
        val before = load()
        if (before == State()) return refresh(before)
        val contacts = db().contacts().allNow().associateBy { it.identity }
        for (asked in before.asked) if (asked.card != null) store(asked)
        val ready = before.mine.filter { !it.done && it.codes.size == 2 && it.first in contacts && it.second in contacts && !expired(it.sinceMs, nowMs) }
        for (m in ready) {
            for (contact in listOf(m.first, m.second)) {
                enqueue(contact, Introduction(Step.CARD, m.ref, code = m.codes.getValue(m.other(contact))), m.sinceMs, nowMs)
            }
        }
        val done = ready.mapTo(HashSet()) { it.ref }
        val finished = before.asked.filter { it.card != null }.mapTo(HashSet()) { it.ref }
        change { s ->
            // Kontakty se čtou znovu: mezitím přibyly ty, které uložil tento běh.
            val now = db().contacts().allNow().associateBy { it.identity }
            State(
                mine = s.mine.filter { !expired(it.sinceMs, nowMs) && it.first in now && it.second in now }
                    .map { if (it.ref in done) it.copy(done = true, codes = emptyMap()) else it },
                asked = s.asked.filter { !expired(it.sinceMs, nowMs) && it.by in now && it.ref !in finished },
                origins = s.origins.filter { (id, origin) -> now[id]?.unchecked == !origin.checked },
            )
        }
        if (ready.isNotEmpty()) queued()
    }

    /** Zpráva už čeká ve frontě; když nejde naplánovat hned, odejde s příští synchronizací. */
    private fun queued() {
        runCatchingCancellable { onQueued() }
    }

    private fun refresh(state: State) {
        _state.value = state
    }

    /** Uloží kontakt, se kterým uživatel souhlasil. Koho už telefon zná, toho se seznámení nedotkne. */
    private fun store(asked: Asked) {
        val card = Introduction(Step.CARD, asked.ref, code = asked.card).contact() ?: return
        val known = db().contacts().allNow().any { it.publicKeyB64 == card.pub }
        val by = db().contacts().get(asked.by)?.displayName
        if (known || by == null || !isAdult()) return
        val saved = save(card.pub, asked.name, card.mailbox) as? PairingOutcome.Saved ?: return
        change { it.copy(origins = it.origins + (saved.address to Origin(by, card.relay))) }
    }

    private fun expired(sinceMs: Long, nowMs: Long) = nowMs - sinceMs >= Introduction.TTL_MS

    /** Platí jen poslední krok: zrušení nahradí otázku, která ještě neodešla. */
    private fun enqueue(contact: String, message: Introduction, sinceMs: Long, nowMs: Long) {
        val wire = MessageBuilder(selfId()).build(
            recipient = contact, kind = Kinds.CONTACT_INTRODUCTION, objectType = Introduction.OBJECT_TYPE, objectId = message.ref,
            objectVersion = nowMs, payload = message.encode(), nowMs = nowMs, expiresAtMs = sinceMs + Introduction.TTL_MS,
        )
        outbox.enqueueReplacing(
            OutboxItem(
                eventId = wire.envelope.eventId, recipient = contact, kind = Kinds.CONTACT_INTRODUCTION,
                objectType = Introduction.OBJECT_TYPE, objectId = message.ref, objectVersion = nowMs,
                grantId = null, wire = Wire.encode(wire), createdAtMs = nowMs,
            ),
        )
    }

    companion object {
        /** Patří k identitě: jde do zálohy identity a při změně klíče kontaktu ji upraví `IdentityRemap`. */
        const val KEY = "connection.introductions"
        const val MAX_MINE = 10
        const val MAX_ASKED_BY_ONE = 5
        const val MAX_ASKED = 40
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        private fun decode(raw: String?): State = raw?.let { runCatchingCancellable { json.decodeFromString<State>(it) }.getOrNull() } ?: State()

        /**
         * Změna identity [oldId] na [newId]. Otevřené seznámení nese starý klíč, proto končí; žádost od kontaktu a údaj,
         * kdo neověřený kontakt předal, přejdou na novou adresu. Při vlastní změně ([own]) končí všechno rozjednané.
         */
        internal fun remap(raw: String?, oldId: String, newId: String, own: Boolean): String? {
            val state = decode(raw)
            val origin = state.origins[oldId]
            val next = state.copy(
                mine = if (own) emptyList() else state.mine.filterNot { oldId in it },
                asked = if (own) emptyList() else state.asked.map { if (it.by == oldId) it.copy(by = newId) else it },
                origins = state.origins - oldId + (origin?.let { mapOf(newId to it) } ?: emptyMap()),
            )
            return json.encodeToString(next).takeIf { next != state }
        }
    }
}
