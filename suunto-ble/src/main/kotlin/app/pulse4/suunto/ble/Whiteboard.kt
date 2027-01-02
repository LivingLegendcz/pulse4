@file:Suppress("MagicNumber") // rozložení bajtů je dané protokolem (viz docs/suunto-ble.md)

package app.pulse4.suunto.ble

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.io.ByteArrayOutputStream
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** Hodinky odpověděly, ale požadovaná data nedaly nebo jim nerozumíme. Ostatní data se dají číst dál. */
open class SuuntoException(message: String) : Exception(message)

/** Hodinky neodpověděly vůbec. */
class SuuntoSilentException(message: String) : SuuntoException(message)

/** Pošle bajty do hodinek; na kousky po [SuuntoGatt.WRITE_SIZE] je dělí sám. */
fun interface SuuntoTransport {
    suspend fun write(data: ByteArray)
}

internal class LogEntry(
    /** Začátek tréninku v sekundách od roku 1970; hodinky ho používají jako číslo záznamu. */
    val id: Long,
    /** Délka zabalených dat a souhrnu dohromady. */
    val size: Long,
)

/**
 * Spojení s hodinkami: jeden dotaz, jedna odpověď. Jen čte. Jediný zápis smaže dočasný soubor se spánkem, který si
 * hodinky kvůli čtení samy vytvořily ([readSleepFile]).
 */
@Suppress("TooManyFunctions") // jedna funkce na druh dotazu
internal class Whiteboard(private val transport: SuuntoTransport) {
    private val lock = Any()
    private val decoder = FrameDecoder()

    // Hodinky číslují vlastní dotazy od jedničky, proto začínáme výš.
    private var nextId = FIRST_ID
    private var pendingId = -1
    private var pending: CompletableDeferred<Frame>? = null
    private val bulk = Channel<Frame>(Channel.UNLIMITED)
    private var held: ByteArray? = null

    fun onNotify(data: ByteArray) = synchronized(lock) {
        for (frame in decoder.feed(data)) {
            when {
                frame.type == FrameType.BULK && frame.requestId == 0 -> bulk.trySend(frame)
                frame.type in FrameType.REQUESTS -> Unit
                frame.requestId == pendingId -> pending?.complete(frame)
            }
        }
    }

    suspend fun start() {
        val ack = exchange(0, HANDSHAKE, TIMEOUT_MS)
        if (ack.type != FrameType.HANDSHAKE_ACK) throw SuuntoException(tr("Hodinky odmítly úvodní pozdrav (typ ${ack.type}).", "The watch refused the greeting (type ${ack.type})."))
    }

    suspend fun request(type: Int, body: ByteArray, timeoutMs: Long = TIMEOUT_MS): Frame {
        val id = nextId
        nextId = if (id < 0xFFFF) id + 1 else FIRST_ID
        return exchange(id, Frame(type, id, body).encode(), timeoutMs)
    }

    private suspend fun exchange(id: Int, data: ByteArray, timeoutMs: Long): Frame {
        val reply = CompletableDeferred<Frame>()
        synchronized(lock) { pendingId = id; pending = reply }
        try {
            transport.write(data)
            return withTimeoutOrNull(timeoutMs) { reply.await() } ?: throw SuuntoSilentException(tr("Hodinky neodpověděly.", "The watch did not answer."))
        } finally {
            synchronized(lock) { pendingId = -1; pending = null }
        }
    }

    /** Otevře cestu na hodinkách a vrátí šestibajtový ukazatel na ni. Soubory hodinek se otevírají jinak než data. */
    suspend fun open(path: String, file: Boolean = false): ByteArray {
        val name = path.toByteArray(Charsets.US_ASCII)
        val verb = if (file) bytes(0x03, 0x80, 0x01) else bytes(0x01, 0x80, 0x00)
        val reply = request(FrameType.GET, verb + name.size.toByte() + name)
        if (reply.status != OK) throw refused(path, reply)
        return reply.body.copyOfRange(0, HANDLE)
    }

    suspend fun release(handle: ByteArray) {
        withContext(NonCancellable) { runCatchingCancellable { request(FrameType.RELEASE, handle) } }
    }

    /**
     * Otevře část tréninku a zavře tu předchozí. Zavírat se musí, jinak hodinky po několika trénincích přestanou
     * odpovídat; zavřít starou až po otevření nové dělá i aplikace výrobce.
     */
    private suspend fun openLogbook(path: String): ByteArray {
        val handle = open(path)
        val previous = held
        held = handle
        if (previous != null && !previous.contentEquals(handle)) release(previous)
        return handle
    }

    suspend fun entries(): List<LogEntry> {
        val path = "/Logbook/Entries"
        val handle = open(path)
        val found = LinkedHashMap<Long, LogEntry>()
        var request = bytes(0xF0) + handle.copyOfRange(1, 3) + bytes(0x01, 0x80, 0x00, 0x00)
        repeat(MAX_ENTRY_PAGES) {
            val reply = request(FrameType.FETCH, request)
            if (reply.status != CONTINUE && reply.status !in SUCCESS) throw refused(path, reply)
            val fresh = parseEntries(reply.body).filter { it.id !in found }
            fresh.forEach { found[it.id] = it }
            if (reply.status != CONTINUE || fresh.isEmpty()) return found.values.toList()
            request = handle + bytes(0x01, 0x07, 0x00) + le(fresh.last().id, 4)
        }
        return found.values.toList()
    }

    private fun parseEntries(body: ByteArray): List<LogEntry> {
        if (body.size < ENTRIES_HEADER) return emptyList()
        val count = minOf(u16(body, 14), (body.size - ENTRIES_HEADER) / ENTRY_SIZE)
        return List(count) { i ->
            val at = ENTRIES_HEADER + i * ENTRY_SIZE
            LogEntry(u32(body, at), u32(body, at + 16))
        }
    }

    /** Tabulka polí a souhrn tréninku chodí po stránkách. */
    @Suppress("LoopWithTooManyJumpStatements") // konec dat poznáme dvěma způsoby
    suspend fun readPaged(path: String): ByteArray {
        val handle = openLogbook(path)
        val out = ByteArrayOutputStream()
        while (true) {
            val reply = request(FrameType.FETCH, handle + bytes(0x01, 0x06, 0x00) + le(out.size().toLong(), 4))
            if (reply.status != CONTINUE && reply.status !in SUCCESS) throw refused(path, reply)
            if (reply.body.size <= PAGE_HEADER) break
            out.write(reply.body, PAGE_HEADER, reply.body.size - PAGE_HEADER)
            if (out.size() > MAX_BYTES) throw SuuntoException(tr("$path je větší, než čekáme.", "$path is larger than expected."))
            if (reply.status != CONTINUE) break
        }
        return out.toByteArray()
    }

    /** Samotná data tréninku tečou proudem; konec se pozná podle toho, že hodinky dvě sekundy nic nepošlou. */
    @Suppress("ThrowsCount") // každá vada přenosu se hlásí zvlášť
    suspend fun readStream(path: String, progress: (Int) -> Unit): ByteArray {
        val handle = openLogbook(path)
        do { val leftover = bulk.tryReceive() } while (leftover.isSuccess) // zbytky dřívějšího proudu
        val out = ByteArrayOutputStream()
        try {
            request(FrameType.STREAM_START, handle + bytes(0x00))
            var wait = FIRST_CHUNK_MS
            while (true) {
                val body = withTimeoutOrNull(wait) { bulk.receive() }?.body ?: break
                wait = NEXT_CHUNK_MS
                if (body.size < CHUNK_HEADER) throw SuuntoException(tr("$path: neznámý kus dat.", "$path: unknown piece of data."))
                val size = u16(body, 14)
                if (u32(body, 10) != out.size().toLong() || CHUNK_HEADER + size > body.size) throw SuuntoException(tr("$path: v přenosu něco chybí.", "$path: something is missing in the transfer."))
                out.write(body, CHUNK_HEADER, size)
                if (out.size() > MAX_BYTES) throw SuuntoException(tr("$path je větší, než čekáme.", "$path is larger than expected."))
                progress(out.size())
            }
        } finally {
            // Bez zastavení by hodinky další trénink už neposlaly, platí to i po přerušení.
            withContext(NonCancellable) { runCatchingCancellable { request(FrameType.STREAM_STOP, handle + bytes(0x00)) } }
        }
        if (out.size() == 0) throw SuuntoException("$path: hodinky data neposlaly.")
        return out.toByteArray()
    }

    /**
     * Řada hodnot v čase. [decode] vrátí kurzor posledního přečteného záznamu, nebo `null`, když v odpovědi žádný není;
     * od něj se pokračuje, dokud hodinky hlásí, že mají další.
     */
    suspend fun readSince(path: String, since: Long, decode: (ByteArray) -> Long?) {
        val handle = open(path)
        try {
            var cursor = since
            repeat(MAX_SERIES_PAGES) { page ->
                val reply = request(FrameType.FETCH, handle + bytes(0x01, 0x08, 0x00) + le(cursor, 8))
                val more = reply.status == CONTINUE || reply.status == MORE
                if (!more && reply.status !in SUCCESS) throw refused(path, reply)
                val newest = decode(reply.body)
                val advanced = newest != null && (page == 0 || newest > cursor)
                if (!more || newest == null || !advanced) return
                cursor = newest
            }
        } finally {
            release(handle)
        }
    }

    /**
     * Spánek hodinky nevydají jako odpověď: na požádání ho zapíšou do souboru, ten se přečte a smaže. Název i cesty jsou
     * pevné, protože stejnou cestou by šel číst i mazat jakýkoli jiný soubor. Vrací `null`, když hodinky spánek takto nemají.
     */
    @Suppress("ThrowsCount", "ComplexCondition") // každá vada přenosu se hlásí zvlášť
    suspend fun readSleepFile(): ByteArray? {
        val name = bytes(0x0C, 0x00) + SLEEP_FILE.toByteArray(Charsets.US_ASCII) + bytes(0x00)
        val path = "/Daily/Sleep/Timeline/Data"
        val made = request(FrameType.FETCH, open(path) + bytes(0x02, 0x08, 0x00) + le(SLEEP_SINCE_MS, 8) + name, SLEEP_TIMEOUT_MS)
        if (made.status != CREATED) {
            if (made.status in SUCCESS) return null
            throw refused(path, made)
        }
        try {
            val handle = open("/Dev/FileSystem/Stream", file = true)
            val out = ByteArrayOutputStream()
            while (true) {
                val reply = request(FrameType.FETCH, handle + bytes(0x02) + name + bytes(0x06, 0x00) + le(out.size().toLong(), 4))
                if (reply.status != CONTINUE && reply.status != OK) throw refused(SLEEP_FILE, reply)
                val body = reply.body
                if (body.size < FILE_HEADER || u16(body, 8) != 0x0D || FILE_HEADER + u16(body, 17) != body.size) {
                    throw SuuntoException(tr("$SLEEP_FILE: neznámý kus souboru.", "$SLEEP_FILE: unknown piece of the file."))
                }
                out.write(body, FILE_HEADER, body.size - FILE_HEADER)
                if (reply.status == OK) return out.toByteArray()
                if (body.size == FILE_HEADER || out.size() > MAX_BYTES) throw SuuntoException(tr("$SLEEP_FILE: soubor nemá konec.", "$SLEEP_FILE: the file has no end."))
            }
        } finally {
            withContext(NonCancellable) {
                runCatchingCancellable { request(FrameType.PUT, open("/Dev/FileSystem/FileDelete", file = true) + bytes(0x01) + name) }
            }
        }
    }

    private fun refused(path: String, reply: Frame) = SuuntoException("$path: stav ${reply.status}")

    private companion object {
        const val FIRST_ID = 0x0100
        const val TIMEOUT_MS = 10_000L
        const val SLEEP_TIMEOUT_MS = 30_000L
        const val FIRST_CHUNK_MS = 6_000L
        const val NEXT_CHUNK_MS = 2_000L

        const val OK = 200
        const val CREATED = 201
        const val CONTINUE = 100
        /** „Další následuje“ u denních dat; jinde je to [CONTINUE]. */
        const val MORE = 202
        val SUCCESS = 200..299

        const val HANDLE = 6
        const val ENTRIES_HEADER = 26
        const val ENTRY_SIZE = 24
        const val PAGE_HEADER = 19
        const val CHUNK_HEADER = 22
        const val FILE_HEADER = 19
        const val MAX_ENTRY_PAGES = 64
        const val MAX_SERIES_PAGES = 600
        const val MAX_BYTES = 16 * 1024 * 1024

        const val SLEEP_FILE = "mdsSlp.sbm"
        /** Začátek roku 2018, stejně jako aplikace výrobce: hodinky pak dají všechno, co mají. */
        const val SLEEP_SINCE_MS = 1_514_764_800_000L

        /** Úvodní pozdrav, jak ho posílá aplikace výrobce; význam jednotlivých bajtů není znám. */
        val HANDSHAKE = "7ea5122000000009092016455641100441101000000004010200000000000300000000000000004204a8677e"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    }
}
