@file:Suppress("MagicNumber") // čísla údajů a příkazů jsou daná protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.withTimeoutOrNull

/** Jedno upozornění pro hodinky; [app] je název aplikace, [appId] její balíček. */
data class WatchNotification(
    val id: Long,
    val appId: String,
    val title: String,
    val text: String,
    val timeMs: Long,
    val app: String = "",
    val category: WatchCategory = WatchCategory.OTHER,
) {
    fun sameContent(o: WatchNotification) = copy(timeMs = o.timeMs) == o
}

/** Druh upozornění, podle kterého hodinky volí ikonu. Hovor chybí záměrně: přijmout ho z hodinek pulse4 neumí. */
enum class WatchCategory(val code: Int) { OTHER(0), MISSED_CALL(2), SOCIAL(4), SCHEDULE(5), EMAIL(6), MESSAGE(12) }

/**
 * Žádost hodinek o obsah upozornění (NOTIFICATION_CONTROL): `příkaz u8 | id u32 | údaje`. Údaj je číslo u8, u textů
 * a rozšíření ještě s největší délkou u16. [fields] drží pořadí žádosti; délka 0 = bez omezení.
 */
internal data class NotificationQuery(val command: Int, val id: Long, val fields: List<Pair<Int, Int>>, val action: Int? = null) {
    /** Uživatel zvolil smazání: naším tlačítkem, nebo obecným „odmítnout“ starších hodinek. */
    val dismisses get() = command == PERFORM_ACTION && action == DISMISS || command == LEGACY_ACTION && action == LEGACY_REFUSE

    /** Obsah odpovědi: `příkaz u8 | id u32 | (údaj u8, délka u16, text)*`; délka zprávy patří na konec. */
    fun answer(n: WatchNotification, zone: ZoneId, dismissLabel: String): ByteArray {
        val out = LeWriter().u8(command).u32(id)
        for ((field, max) in fields.sortedBy { it.first == MESSAGE_SIZE }) {
            val value = when (field) {
                APP -> n.appId.toByteArray()
                TITLE -> cut(n.title, max)
                SUBTITLE -> cut(n.app, max)
                MESSAGE -> cut(n.text, max)
                MESSAGE_SIZE -> n.text.length.toString().toByteArray()
                DATE -> DATE_FORMAT.format(Instant.ofEpochMilli(n.timeMs).atZone(zone)).toByteArray()
                ACTIONS -> dismissButton(dismissLabel)
                else -> ByteArray(0)
            }
            out.u8(field).u16(value.size).bytes(value)
        }
        return out.toByteArray()
    }

    companion object {
        const val GET_CONTENT = 0
        private const val LEGACY_ACTION = 2
        private const val LEGACY_REFUSE = 1
        private const val PERFORM_ACTION = 128
        private const val DISMISS = 98
        private const val ICON_LEFT = 4
        private const val APP = 0
        private const val TITLE = 1
        private const val SUBTITLE = 2
        private const val MESSAGE = 3
        private const val MESSAGE_SIZE = 4
        private const val DATE = 5
        private const val ACTIONS = 127
        /** Údaj neznámého významu, který si fenix 7 žádá s délkou 0; odpovídá se prázdně. */
        private const val UNKNOWN_129 = 129
        private val DATE_FORMAT = DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss")

        fun parse(msg: GfdiMessage): NotificationQuery {
            val r = msg.reader()
            val command = r.u8()
            val id = r.u32()
            val fields = ArrayList<Pair<Int, Int>>()
            while (command == GET_CONTENT && r.remaining > 0) {
                val field = r.u8()
                val max = if (field in setOf(TITLE, SUBTITLE, MESSAGE, ACTIONS, UNKNOWN_129)) r.u16() else 0
                if (field == ACTIONS) r.u8()
                fields += field to max
            }
            return NotificationQuery(command, id, fields, action = if (command != GET_CONTENT && r.remaining > 0) r.u8() else null)
        }

        /** Jediné tlačítko: `počet u8 | (kód u8, umístění u8, délka u8, popisek)`. */
        private fun dismissButton(label: String): ByteArray =
            cut(label, 0xFF).let { LeWriter().u8(1).u8(DISMISS).u8(ICON_LEFT).u8(it.size).bytes(it).toByteArray() }

        /** Zkrátí text na nejvýš [max] bajtů, vždy na hranici znaku. */
        private fun cut(text: String, max: Int): ByteArray {
            var end = text.length
            while (max > 0 && text.substring(0, end).toByteArray().size > max) end = text.offsetByCodePoints(end, -1)
            return text.substring(0, end).toByteArray()
        }
    }
}

/** Co se děje na hodinkách a má se projevit v telefonu. Volá se z obsluhy spojení, nesmí čekat. */
interface WatchEvents {
    /** Uživatel upozornění na hodinkách smazal. */
    fun dismissed(id: Long)

    /** Hodinky hledají telefon tolik sekund; `null` = přestaly. */
    fun findPhone(seconds: Int?)

    /** Uživatel hodinky našel a hledání na nich ukončil. */
    fun watchFound()
}

/**
 * Upozornění a hledání přes trvalé spojení. Žije déle než jedno spojení: co se v telefonu změní bez hodinek v dosahu,
 * doručí po návratu. Obsah upozornění drží jen v paměti a nikam ho nezapisuje.
 *
 * @param dismissLabel popisek tlačítka, kterým se upozornění na hodinkách smaže
 */
@Suppress("TooManyFunctions") // jedna malá funkce na druh zprávy trvalého spojení
class WatchServices(
    private val events: WatchEvents,
    private val dismissLabel: String,
    private val recorder: TrafficRecorder = TrafficRecorder.None,
    private val zone: () -> ZoneId = ZoneId::systemDefault,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private enum class Change { ADD, MODIFY, REMOVE }

    private val lock = Any()
    private val active = LinkedHashMap<Long, WatchNotification>()
    private val outbox = LinkedHashMap<Long, Change>()
    private val requests = Channel<GfdiMessage>(MAX_REQUESTS)
    private val answers = Channel<GfdiResponse>(Channel.CONFLATED)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private var requestId = 0

    /** Stojí připojené hodinky o upozornění z tohoto telefonu? Vedle Garmin Connect je berou jen od něj. */
    private val _wanted = MutableStateFlow(false)
    val wanted: StateFlow<Boolean> get() = _wanted

    /** Chce uživatel, aby hodinky zvonily? `null` = beze změny. */
    @Volatile private var ringWatch: Boolean? = null

    /** Nové nebo změněné upozornění; stejné podruhé hodinky neruší. */
    fun post(n: WatchNotification) {
        synchronized(lock) {
            val old = active.remove(n.id)
            active[n.id] = n
            if (old?.sameContent(n) == true) return
            if (outbox[n.id] != Change.ADD) outbox[n.id] = if (old == null) Change.ADD else Change.MODIFY
            trim()
        }
        wake.trySend(Unit)
    }

    /** Upozornění v telefonu zmizelo. Pošle se i u neznámého: hodinky ho mohou mít z doby před restartem aplikace. */
    fun remove(id: Long) {
        synchronized(lock) {
            active.remove(id)
            if (outbox.remove(id) == Change.ADD) return
            outbox[id] = Change.REMOVE
            trim()
        }
        wake.trySend(Unit)
    }

    /** Nechá hodinky zvonit a vibrovat, nebo je utiší. */
    fun findWatch(ring: Boolean) {
        ringWatch = ring
        wake.trySend(Unit)
    }

    private fun trim() {
        while (active.size > MAX_ACTIVE) active.remove(active.keys.first())
        while (outbox.size > MAX_ACTIVE) outbox.remove(outbox.keys.first())
    }

    /** Zpráva z relace ([GfdiSession] ji už potvrdila). */
    internal fun onMessage(msg: GfdiMessage) {
        when (msg.id) {
            GfdiId.FIND_MY_PHONE_REQUEST -> events.findPhone(msg.payload.firstOrNull()?.toUByte()?.toInt()?.takeIf { it > 0 } ?: FIND_SECONDS)
            GfdiId.NOTIFICATION_SUBSCRIPTION -> wake.trySend(Unit)
            GfdiId.FIND_MY_PHONE_CANCEL -> events.findPhone(null)
            GfdiId.NOTIFICATION_CONTROL -> {
                if (!requests.trySend(msg).isSuccess) recorder.note("Zahozen dotaz na upozornění (plná fronta)")
                wake.trySend(Unit)
            }
            GfdiId.RESPONSE -> onAnswer(GfdiResponse.parse(msg))
            GfdiId.PROTOBUF_REQUEST, GfdiId.PROTOBUF_RESPONSE ->
                if (ProtobufPacket.parseOrNull(msg)?.let(FindWatch::found) == true) events.watchFound()
        }
    }

    private fun onAnswer(r: GfdiResponse) {
        if (r.requestId == GfdiId.NOTIFICATION_DATA) answers.trySend(r) else if (!r.ack) recorder.note("Hodinky odmítly ${GfdiId.name(r.requestId)}")
    }

    /** Obsluhuje spojení, dokud ho volající nezruší. */
    internal suspend fun run(session: GfdiSession) = try {
        serve(session)
    } finally {
        _wanted.value = false
    }

    private suspend fun serve(session: GfdiSession) {
        // Na dotazy z minulého spojení už nikdo nečeká.
        do { val old = requests.tryReceive() } while (old.isSuccess)
        ringWatch = null
        wake.trySend(Unit)
        while (true) {
            // Hodinky odběr zapnou až po odpovědi telefonu; do té doby by ohlášení potvrdily a zahodily.
            wake.receive()
            if (session.notificationsWanted && !_wanted.value) delay(SUBSCRIBED_MS) // ať naše potvrzení odběru dorazí první
            _wanted.value = session.notificationsWanted
            ringWatch?.let {
                ringWatch = null
                session.send(FindWatch.message(++requestId and 0xFFFF, it))
            }
            // Dotaz hodinek má přednost před dalším ohlášením: někdo na ně právě kouká.
            do answerRequests(session) while (session.notificationsWanted && announceNext(session))
        }
    }

    private suspend fun answerRequests(session: GfdiSession) {
        while (true) answer(session, requests.tryReceive().getOrNull() ?: break)
    }

    /** @return bylo co poslat? */
    private suspend fun announceNext(session: GfdiSession): Boolean {
        val (id, change, n) = synchronized(lock) {
            outbox.keys.firstOrNull()?.let { Triple(it, outbox.remove(it), active[it]) }
        } ?: return false
        if (change == Change.REMOVE) update(session, id, change, WatchCategory.OTHER)
        // Co čekalo dlouho (hodinky byly mimo dosah), už nemá hodinky rozvibrovat.
        else if (change != null && n != null && clock() - n.timeMs <= MAX_AGE_MS) update(session, id, change, n.category)
        return true
    }

    private suspend fun update(session: GfdiSession, id: Long, change: Change, category: WatchCategory) {
        val count = if (change == Change.REMOVE) 0 else 1
        val body = LeWriter().u8(change.ordinal).u8(FLAGS).u8(category.code).u8(count).u32(id).u8(HAS_ACTIONS)
        session.send(GfdiMessage(GfdiId.NOTIFICATION_UPDATE, body.toByteArray()))
    }

    private suspend fun answer(session: GfdiSession, msg: GfdiMessage) {
        val query = try {
            NotificationQuery.parse(msg)
        } catch (e: GarminProtocolException) {
            return recorder.note("Nečitelný dotaz na upozornění: ${e.message}")
        }
        val n = synchronized(lock) { active[query.id] }
        when {
            query.dismisses -> {
                synchronized(lock) { active.remove(query.id) }
                update(session, query.id, Change.REMOVE, WatchCategory.OTHER)
                events.dismissed(query.id)
            }
            query.command != NotificationQuery.GET_CONTENT -> Unit
            // Zbytek po restartu aplikace: obsah už nikdo nezná, ať z hodinek zmizí.
            n == null -> update(session, query.id, Change.REMOVE, WatchCategory.OTHER)
            else -> if (!sendContent(session, query.answer(n, zone(), dismissLabel))) recorder.note("Hodinky obsah upozornění nepřevzaly")
        }
    }

    /** @return převzaly hodinky celý obsah? */
    private suspend fun sendContent(session: GfdiSession, data: ByteArray): Boolean = data.indices.step(CHUNK).all { from ->
        val to = minOf(data.size, from + CHUNK)
        val head = LeWriter().u16(data.size).u16(GarminCrc.of(data, 0, to)).u16(from)
        answers.tryReceive()
        session.send(GfdiMessage(GfdiId.NOTIFICATION_DATA, head.bytes(data.copyOfRange(from, to)).toByteArray()))
        withTimeoutOrNull(ANSWER_MS) { answers.receive() }?.let { it.ack && it.extra.firstOrNull()?.toInt() == 0 } ?: false
    }

    private companion object {
        /** Zobrazit hned (bit 1) a nabídnout zavření (bit 4). */
        const val FLAGS = 0x12
        /** Upozornění má vlastní tlačítka (údaj ACTIONS). */
        const val HAS_ACTIONS = 2
        const val CHUNK = 300
        const val MAX_ACTIVE = 50
        const val MAX_REQUESTS = 64
        const val FIND_SECONDS = 60
        const val SUBSCRIBED_MS = 200L
        const val ANSWER_MS = 5_000L
        const val MAX_AGE_MS = 30 * 60_000L
    }
}

/** Hledání hodinek: v obálce Smart pole 12, v něm 1 = hledej (1 = počet sekund), 2 = odpověď, 3 = konec hledání. */
internal object FindWatch {
    private const val SERVICE = 12
    private const val START = 1
    private const val STOP = 3
    private const val SECONDS = 60L

    fun message(requestId: Int, ring: Boolean): GfdiMessage {
        val timeout = if (ring) listOf(ProtobufWire.Field(1, ProtobufWire.WIRE_VARINT, ProtobufWire.FieldValue.Varint(SECONDS))) else emptyList()
        val body = nested(SERVICE, nested(if (ring) START else STOP, ProtobufWire.encode(timeout)))
        return ProtobufPacket(requestId, 0, body.size.toLong(), body).toMessage(GfdiId.PROTOBUF_REQUEST)
    }

    fun concerns(pb: ProtobufPacket) = pb.commandsOf(SERVICE) != null

    fun found(pb: ProtobufPacket) = pb.commandsOf(SERVICE)?.any { it.number == STOP } == true

    private fun nested(field: Int, body: ByteArray) =
        ProtobufWire.encode(listOf(ProtobufWire.Field(field, ProtobufWire.WIRE_LENGTH_DELIMITED, ProtobufWire.FieldValue.Bytes(body))))
}

/**
 * Hodinky hlásí nová data. Starší cesta je zpráva SYNCHRONIZATION (5037), fenix 7 s novějším přenosem souborů místo ní
 * posílá protobuf služby 43 s polem 12 (viděno v záznamech provozu 2026-12-26 a 27; 5037 v nich není ani jednou).
 */
internal object FileNews {
    private const val SERVICE = 43
    private const val NEW_FILE = 12

    fun announcedBy(msg: GfdiMessage): Boolean = when (msg.id) {
        GfdiId.SYNCHRONIZATION -> SynchronizationRequest.parse(msg).wantsSync
        GfdiId.PROTOBUF_REQUEST -> ProtobufPacket.parseOrNull(msg)?.commandsOf(SERVICE)?.any { it.number == NEW_FILE } == true
        else -> false
    }
}

/** Příkazy služby [service] ve zprávě; `null` = jiná služba nebo rozdělená zpráva. */
private fun ProtobufPacket.commandsOf(service: Int): List<ProtobufWire.Field>? = try {
    val body = ProtobufWire.decode(payload).firstOrNull { it.number == service }?.value as? ProtobufWire.FieldValue.Bytes
    body?.let { ProtobufWire.decode(it.value) }
} catch (_: GarminProtocolException) {
    null
}
