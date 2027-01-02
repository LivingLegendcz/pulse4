@file:Suppress("MagicNumber") // čísla služeb a polí jsou daná protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Hodinky odpověděly, ale požadavek nesplnily. Spojení trvá dál. */
class WatchDeclinedException(message: String) : GarminProtocolException(message)

/** Obsah ve formátu Protobuf po polích, bez výjimek za chybějící nebo jinak zapsaná pole. */
internal class Proto(private val fields: List<ProtobufWire.Field>) {
    fun bytes(number: Int): ByteArray? = (fields.lastOrNull { it.number == number }?.value as? ProtobufWire.FieldValue.Bytes)?.value
    fun message(number: Int): Proto? = bytes(number)?.let(::of)
    fun messages(number: Int): List<Proto> = fields.filter { it.number == number }.mapNotNull { (it.value as? ProtobufWire.FieldValue.Bytes)?.let { b -> of(b.value) } }
    fun int(number: Int): Int? = (fields.lastOrNull { it.number == number }?.value as? ProtobufWire.FieldValue.Varint)?.value?.toInt()
    fun text(number: Int): String? = bytes(number)?.decodeToString()
    operator fun contains(number: Int) = fields.any { it.number == number }

    companion object {
        fun of(bytes: ByteArray) = Proto(ProtobufWire.decode(bytes))

        /** Hodnoty [Int], [Boolean], [String] a hotové zprávy jako [ByteArray]; `null` se vynechá. */
        fun build(vararg fields: Pair<Int, Any?>): ByteArray = ProtobufWire.encode(fields.mapNotNull { (number, value) ->
            when (value) {
                null -> null
                is Int -> ProtobufWire.Field(number, ProtobufWire.WIRE_VARINT, ProtobufWire.FieldValue.Varint(value.toLong()))
                is Boolean -> ProtobufWire.Field(number, ProtobufWire.WIRE_VARINT, ProtobufWire.FieldValue.Varint(if (value) 1 else 0))
                is String -> ProtobufWire.Field(number, ProtobufWire.WIRE_LENGTH_DELIMITED, ProtobufWire.FieldValue.Bytes(value.toByteArray()))
                else -> ProtobufWire.Field(number, ProtobufWire.WIRE_LENGTH_DELIMITED, ProtobufWire.FieldValue.Bytes(value as ByteArray))
            }
        })
    }
}

/**
 * Zprávy služeb, o které si pulse4 samo říká: stav hodinek (8), hledání (12) a nastavení (42). Delší než jedna zpráva
 * GFDI chodí po částech se společným číslem žádosti; celek se vydá až s poslední.
 */
internal class ProtobufParts {
    private class Partial(val total: Long, var data: ByteArray)

    private val open = LinkedHashMap<Int, Partial>()

    fun takes(pb: ProtobufPacket): Boolean = if (pb.dataOffset == 0L) pb.service in SERVICES else pb.requestId in open

    /** @return celá zpráva; `null` = chybí další části */
    @Suppress("ReturnCount") // každý důvod, proč celek ještě není, končí zvlášť
    fun add(pb: ProtobufPacket): ProtobufPacket? {
        if (pb.dataOffset == 0L) {
            open.remove(pb.requestId)
            if (pb.payload.size >= pb.totalLength) return pb
            if (pb.totalLength > MAX_BYTES) throw GarminProtocolException(tr("Zpráva je příliš dlouhá: ${pb.totalLength} B", "The message is too long: ${pb.totalLength} B"))
            if (open.size >= MAX_OPEN) open.remove(open.keys.first())
            open[pb.requestId] = Partial(pb.totalLength, pb.payload)
            return null
        }
        val part = open.getValue(pb.requestId)
        // Opakovaná část (potvrzení se ztratilo) se jen znovu potvrdí; po mezeře už celek složit nejde.
        if (pb.dataOffset > part.data.size) open.remove(pb.requestId)
        if (pb.dataOffset != part.data.size.toLong()) return null
        part.data += pb.payload
        if (part.data.size < part.total) return null
        open.remove(pb.requestId)
        return ProtobufPacket(pb.requestId, 0, part.total, part.data)
    }

    private val ProtobufPacket.service: Int?
        get() {
            val first = payload.getOrNull(0)?.toInt()?.and(0xFF) ?: return null
            val tag = if (first < 0x80) first else (first and 0x7F) or ((payload.getOrNull(1)?.toInt()?.and(0x7F) ?: return null) shl 7)
            return tag ushr 3
        }

    private companion object {
        val SERVICES = setOf(WatchControl.STATUS, WatchControl.FIND, WatchControl.SETTINGS)
        const val MAX_BYTES = 256 * 1024L
        const val MAX_OPEN = 4
    }
}

/**
 * Ovládání hodinek na přání uživatele: hledání, stav baterie a jejich vlastní nastavení. Mluví přes relaci, kterou
 * dostane v [serve]: trvalou, nebo krátkou vlastní vedle Garmin Connect. Najednou běží jeden dotaz.
 */
@Suppress("TooManyFunctions") // jedna malá funkce na druh příkazu
class WatchControl(private val recorder: TrafficRecorder = TrafficRecorder.None) {
    private class Question(val service: Int, val id: Int, val read: (Proto) -> Any?) {
        val answer = CompletableDeferred<Any>()
    }

    private class Link(val session: GfdiSession, val watch: Configuration?)

    private val turn = Mutex()
    private val ids = AtomicInteger()
    @Volatile private var link: Link? = null
    @Volatile private var question: Question? = null
    @Volatile private var found: CompletableDeferred<Unit>? = null
    @Volatile private var greeted = false

    val connected: Boolean get() = link != null

    /** Propůjčí relaci, dokud [block] běží. */
    internal suspend fun <T> serve(session: GfdiSession, connected: GfdiConnected, block: suspend () -> T): T = coroutineScope {
        greeted = false
        link = Link(session, connected.watchConfiguration)
        val watching = launch {
            session.awaitEnd()
            end()
        }
        try {
            block()
        } finally {
            watching.cancel()
            end()
        }
    }

    private fun end() {
        link = null
        question?.answer?.completeExceptionally(ended())
        found?.complete(Unit)
    }

    /** Zpráva z relace ([GfdiSession] ji už potvrdila a složila z částí). */
    @Suppress("ReturnCount")
    internal fun onMessage(msg: GfdiMessage) {
        val asked = question
        if (msg.id == GfdiId.RESPONSE) {
            if (asked != null && refuses(GfdiResponse.parse(msg), asked.id)) asked.answer.completeExceptionally(declined())
            return
        }
        if (msg.id != GfdiId.PROTOBUF_REQUEST && msg.id != GfdiId.PROTOBUF_RESPONSE) return
        try {
            val body = Proto.of(ProtobufPacket.parseOrNull(msg)?.payload ?: return)
            if (body.message(FIND)?.contains(FIND_STOP) == true) found?.complete(Unit)
            if (asked != null) body.message(asked.service)?.let(asked.read)?.let(asked.answer::complete)
        } catch (e: WatchDeclinedException) {
            asked?.answer?.completeExceptionally(e)
        } catch (e: GarminProtocolException) {
            recorder.note("Nečitelná odpověď hodinek: ${e.message}")
        }
    }

    /** Potvrzení žádosti: `číslo u16 | posun u32 | zahozeno u8 | důvod u8`. Zahozená žádost už odpověď nedostane. */
    @Suppress("ReturnCount")
    private fun refuses(r: GfdiResponse, id: Int): Boolean {
        if (!r.ack) return true
        if (r.extra.size < 8) return false
        val extra = LeReader(r.extra)
        return extra.u16() == id && extra.u32() >= 0 && extra.u16() != 0
    }

    /** Pošle příkaz služby a počká na odpověď, ze které [read] něco přečte; cizí nebo opožděné odpovědi přeskočí. */
    private suspend fun <T : Any> ask(service: Int, command: Pair<Int, ByteArray>, read: (Proto) -> T?): T = turn.withLock {
        val session = link?.session ?: throw ended()
        val q = Question(service, ids.incrementAndGet() and 0xFFFF, read)
        question = q
        try {
            send(session, q.id, service, command)
            val answer = withTimeoutOrNull(ANSWER_MS) { q.answer.await() } ?: throw GarminProtocolException(tr("Hodinky neodpověděly včas", "The watch did not answer in time"))
            @Suppress("UNCHECKED_CAST")
            answer as T
        } finally {
            question = null
        }
    }

    private suspend fun send(session: GfdiSession, id: Int, service: Int, command: Pair<Int, ByteArray>) {
        val body = Proto.build(service to Proto.build(command))
        session.send(ProtobufPacket(id, 0, body.size.toLong(), body).toMessage(GfdiId.PROTOBUF_REQUEST))
    }

    /** Stav baterie hodinek v procentech; `null` = hodinky ho neřekly. */
    suspend fun battery(): Int? = ask(STATUS, 2 to ByteArray(0)) { it.message(3) }.int(2)?.takeIf { it in 0..100 }

    /**
     * Nechá hodinky zvonit a vibrovat; zrušení je hned utiší. Hlasitost žádost určit neumí, jen dobu, proto se před
     * koncem opakuje, nejdéle [LONGEST_S] sekund. Skončí dřív, když uživatel hodinky najde a hledání na nich ukončí, nebo
     * když se ztratí spojení.
     *
     * @param onRinging hodinky hledání přijaly
     */
    suspend fun ring(onRinging: () -> Unit) {
        val end = CompletableDeferred<Unit>().also { found = it }
        try {
            for (round in 1..LONGEST_S / REPEAT_S) {
                val status = ask(FIND, 1 to Proto.build(1 to RING_S)) { it.message(2) }.int(1)
                recorder.note("Hledání hodinek: odpověď $status")
                if (status == FIND_ERROR && round == 1) throw declined()
                if (round == 1) onRinging()
                if (status == FIND_ERROR || withTimeoutOrNull(REPEAT_S * 1000L) { end.await() } != null) break
            }
        } finally {
            // Utišit i po chybě a zrušení: odpověď se mohla jen ztratit a hodinky by dál zvonily.
            if (!end.isCompleted) withContext(NonCancellable) { link?.let { send(it.session, ids.incrementAndGet() and 0xFFFF, FIND, FIND_STOP to ByteArray(0)) } }
            found = null
        }
    }

    /** Obrazovka nastavení tak, jak ji hodinky nabízejí, s popisky v jazyce [language] (např. `cs_CZ`). */
    suspend fun screen(id: Int, language: String): WatchScreen {
        greet(language)
        val definition = settings(1 to Proto.build(1 to id, 2 to 0, 3 to language)) { a -> a.message(2)?.let { it.message(2) ?: throw declined() }?.takeIf { it.int(1) == id } }
        val state = settings(3 to Proto.build(1 to id)) { a -> a.message(4)?.let { it.message(2) ?: throw declined() }?.takeIf { it.int(1) == id } }
        val screen = WatchScreen.of(id, definition, state)
        recorder.note("Nastavení hodinek $id: ${WatchScreen.shape(definition)}")
        return screen
    }

    /** Změní jednu položku. @return obrazovka po změně zanikla (např. smazaný budík), patří se vrátit o úroveň výš */
    suspend fun change(screen: Int, entry: Int, change: WatchChange): Boolean {
        val answer = settings(5 to Proto.build(1 to screen, 2 to entry, change.field)) { it.message(6) }
        recorder.note("Nastavení hodinek $screen/$entry: druh ${change.field.first}, odpověď ${answer.int(1)}")
        if ((answer.int(1) ?: 0) != 0) throw declined()
        return answer.int(5) == 1
    }

    private suspend fun greet(language: String) {
        if (greeted) return
        if (link?.watch?.has(HostCapabilities.REALTIME_SETTINGS) == false) throw WatchDeclinedException(tr(
            "Tyhle hodinky měnit nastavení z telefonu neumožňují",
            "This watch does not allow changing its settings from the phone",
        ))
        settings(8 to Proto.build(1 to language, 2 to REGION)) { it.message(9) }
        greeted = true
    }

    private suspend fun settings(command: Pair<Int, ByteArray>, read: (Proto) -> Proto?): Proto = ask(SETTINGS, command, read)

    private fun ended() = GarminProtocolException(tr("Spojení s hodinkami bylo ukončeno", "The connection to the watch ended"))

    internal fun declined() = WatchDeclinedException(tr("Hodinky požadavek odmítly", "The watch refused the request"))

    companion object {
        internal const val STATUS = 8
        internal const val FIND = 12
        internal const val SETTINGS = 42
        private const val FIND_STOP = 3
        private const val FIND_ERROR = 200
        private const val REGION = "us" // jediná hodnota, se kterou to jinde prokazatelně funguje
        private const val ANSWER_MS = 10_000L

        /** Jak dlouho hodinky zvoní na jednu žádost. */
        private const val RING_S = 60
        private const val REPEAT_S = 55

        /** Jak dlouho hodinky nejvýš zvoní, když je nikdo neutiší. */
        const val LONGEST_S = 600
    }
}
