@file:Suppress("MagicNumber") // kódy služeb a meze jsou dané protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import java.io.ByteArrayOutputStream
import java.util.TreeMap
import java.util.zip.DataFormatException
import java.util.zip.Inflater

/**
 * Tiché čtení vedle Garmin Connect. Hodinky vydají soubory jen jedné aplikaci (registrace GFDI, stav 3), ale Android
 * má s hodinkami jediné spojení a každou notifikaci předá všem aplikacím, které o ni v telefonu požádaly. Když si
 * tedy Garmin Connect stahuje data, dostane stejné pakety i pulse4 a soubory si z nich složí.
 *
 * Posluchač hodinkám **nic neposílá**: neregistruje kanál, nepotvrzuje a nežádá o opakování. Co opakuje Garmin
 * Connect, uslyší taky. Zápisy telefonu nevidí, proto se kanály pozná z odpovědí hodinek na registraci a při
 * připojení uprostřed spojení podle platných rámců GFDI. Z provozu si bere jen celé FIT soubory a ohlášení, že
 * hodinky mají nová data; ostatní zprávy
 * (oznámení, nastavení, protobuf) zahazuje bez čtení obsahu. Výjimkou je hledání telefonu: když hodinky výzvu na
 * spolehlivém kanálu opakují, nikdo ji nepotvrdil (Garmin Connect neběží) a má zazvonit pulse4.
 *
 * Čistá třída bez korutin a I/O; volat z jednoho vlákna v pořadí příchodu paketů.
 */
class SharedLinkListener(
    /** ID, pod kterými s hodinkami mluví samo pulse4: telefon mu předává i jeho vlastní provoz. */
    private val ownClients: Set<Long> = emptySet(),
    /** Hodinky hledají telefon a aplikace, které to řekly, neodpovídá; `null` = hledání skončilo. */
    private val onUnansweredFind: (Int?) -> Unit = {},
    private val note: (String) -> Unit = {},
) {
    private data class ChannelKey(val source: Int, val reliable: Boolean, val handle: Int)

    /** Kanál, který hodinky přidělily některé aplikaci. [take] vrací soubory, které právě skončily. */
    private abstract class Stream {
        val order = ReceiveOrder()

        /** Smí obsah do záznamu provozu? */
        open val recordable = true
        abstract fun take(data: ByteArray): List<ByteArray>
        open fun lost() = Unit
        open fun end(): List<ByteArray> = emptyList()
    }

    private val streams = HashMap<ChannelKey, Stream>()

    /** Počet zpráv GFDI, které šlo přečíst. Víc než nula znamená, že telefon provoz jiné aplikace pulse4 opravdu předává. */
    var messagesHeard = 0L
        private set

    /** Známky jiné aplikace na spojení: přečtené zprávy a registrace, i odmítnuté. */
    var othersHeard = 0
        private set

    /** Kolikrát hodinky ohlásily nová data. */
    var newsHeard = 0
        private set

    /** Celé FIT soubory. */
    var filesHeard = 0
        private set

    /** FIT soubory, které začaly, ale nedošly celé (připojení uprostřed přenosu, ztracený paket). */
    var filesIncomplete = 0
        private set

    /** Zpracuje jednu notifikaci z charakteristiky [source] (např. 0x2810) a vrátí FIT soubory, které jí skončily. */
    fun onPacket(source: Int, packet: ByteArray): List<ByteArray> = try {
        when {
            packet.isEmpty() -> emptyList()
            packet[0].toInt() == MultiLink.MGMT_HANDLE -> onManagement(source, MultiLink.decodeMgmt(packet))
            MlrHeader.isReliable(packet) -> {
                val (header, data) = MlrHeader.decode(packet)
                if (data.isEmpty()) emptyList() else onReliable(ChannelKey(source, true, header.handle), header.seqNum, data)
            }
            else -> streamOf(ChannelKey(source, false, packet[0].toInt())).take(packet.copyOfRange(1, packet.size))
        }
    } catch (e: GarminProtocolException) {
        note("Odposlech: nečitelný paket (${e.message})")
        emptyList()
    }

    /**
     * Smí paket (už zpracovaný v [onPacket]) celý do záznamu provozu? Spolehlivé kanály, které nejsou GFDI ani soubor,
     * nesou věci, které pulse4 nečte a do balíčku diagnostiky nepatří (např. popis platebních karet Garmin Pay).
     */
    fun recordable(source: Int, packet: ByteArray): Boolean =
        packet.size <= MlrHeader.HEADER_SIZE || packet[0].toInt() == MultiLink.MGMT_HANDLE || !MlrHeader.isReliable(packet) ||
            streams[ChannelKey(source, true, MlrHeader.decode(packet).first.handle)]?.recordable == true

    /** Konec spojení s hodinkami: rozepsané soubory už nikdo nedokončí a příště platí nové kanály. */
    fun onDisconnected(): List<ByteArray> = streams.values.toList().flatMap { it.end() }.also { streams.clear() }

    private fun onManagement(source: Int, m: MlMgmt): List<ByteArray> = when (m) {
        is MlMgmt.RegisterResponse -> {
            val own = m.clientId in ownClients
            if (!own) othersHeard++
            if (m.ok) {
                val key = ChannelKey(source, m.isReliable, m.channel)
                note("Odposlech: služba 0x%04x na kanálu %d%s".format(m.service, m.channel, if (m.isReliable) " (MLR)" else ""))
                val finished = streams.remove(key)?.end().orEmpty()
                streams[key] = if (own) Ignored() else newStream(m.service)
                finished
            } else {
                emptyList()
            }
        }
        is MlMgmt.CloseHandleResponse -> {
            val reliable = m.handle and MlrHeader.RELIABLE_FLAG != 0
            streams.remove(ChannelKey(source, reliable, if (reliable) m.handle and MlrHeader.MAX_HANDLE else m.handle))?.end().orEmpty()
        }
        else -> emptyList()
    }

    private fun newStream(service: Int): Stream = when {
        service == MlService.GFDI.code -> GfdiStream(confirmed = true)
        service in FILE_SERVICES -> RawFileStream()
        else -> Ignored()
    }

    /** Neznámý kanál = pulse4 se připojil až po registraci. Může to být GFDI; pozná se podle platných rámců. */
    private fun streamOf(key: ChannelKey): Stream = streams.getOrPut(key) { GfdiStream(confirmed = false) }

    private fun onReliable(key: ChannelKey, seq: Int, data: ByteArray): List<ByteArray> {
        val stream = streamOf(key)
        val ready = stream.order.accept(seq, data)
        if (stream is GfdiStream) stream.onSequence(seq, repeated = ready.payloads.isEmpty())
        if (ready.gap) stream.lost()
        return ready.payloads.flatMap(stream::take).also { (stream as? GfdiStream)?.findAskedAt(seq) }
    }

    private fun finish(bytes: ByteArray): List<ByteArray> {
        val fit = FitExtractor.find(bytes)
        when {
            fit != null -> filesHeard++
            FitIntegrity.headerSize(bytes, 0) != null -> incomplete("obsah neprošel kontrolou")
        }
        return listOfNotNull(fit)
    }

    private fun incomplete(why: String) {
        filesIncomplete++
        note("Odposlech: soubor není celý ($why)")
    }

    private class Ignored : Stream() {
        override val recordable = false
        override fun take(data: ByteArray): List<ByteArray> = emptyList()
    }

    /** Kanál GFDI: soubory chodí jako odpověď na žádost o stažení (velikost) a části s posunem a průběžným CRC. */
    private inner class GfdiStream(private var confirmed: Boolean) : Stream() {
        override val recordable get() = confirmed
        private val frames = CobsFrameAssembler()
        private var badFrames = 0
        private var transfer: Transfer? = null

        private var asked: FindCall? = null
        private var justAsked: Int? = null

        /** Paket s výzvou k hledání telefonu právě došel. */
        fun findAskedAt(seq: Int) {
            justAsked?.let { asked = FindCall(seq, it) }
            justAsked = null
        }

        /** Stejný paket podruhé a potřetí: hodinky nedostaly potvrzení. Jedno opakování může být jen slabý signál. */
        fun onSequence(seq: Int, repeated: Boolean) {
            val call = asked?.takeIf { it.seq == seq } ?: return
            if (!repeated) asked = null else if (++call.repeats == UNANSWERED_REPEATS) onUnansweredFind(call.seconds)
        }

        /** Žádný soubor ještě nezačal: data bez začátku patří souboru, u kterého se pulse4 připojil pozdě. */
        private var fresh = true

        override fun take(data: ByteArray): List<ByteArray> {
            if (!confirmed && badFrames >= MAX_FOREIGN_FRAMES) return emptyList()
            val whole = try {
                frames.push(data)
            } catch (@Suppress("SwallowedException") e: GarminProtocolException) {
                frames.reset()
                badFrames++
                emptyList()
            }
            return whole.flatMap(::onFrame)
        }

        override fun lost() {
            frames.reset()
            note("Odposlech: v proudu chybí pakety")
        }

        override fun end(): List<ByteArray> {
            if (transfer != null) incomplete("spojení skončilo dřív")
            transfer = null
            return emptyList()
        }

        private fun onFrame(frame: ByteArray): List<ByteArray> {
            val msg = try {
                GfdiCodec.decode(frame)
            } catch (@Suppress("SwallowedException") e: GarminProtocolException) {
                badFrames++
                return emptyList()
            }
            confirmed = true
            messagesHeard++
            othersHeard++
            if (FileNews.announcedBy(msg)) newsHeard++
            if (msg.id == GfdiId.FIND_MY_PHONE_REQUEST) justAsked = WatchServices.findSeconds(msg)
            if (msg.id == GfdiId.FIND_MY_PHONE_CANCEL) onUnansweredFind(null)
            return when (msg.id) {
                GfdiId.RESPONSE -> {
                    val response = GfdiResponse.parse(msg)
                    if (response.requestId == GfdiId.DOWNLOAD_REQUEST) onDownloadStarted(DownloadResponse.parse(response))
                    emptyList()
                }
                GfdiId.FILE_TRANSFER_DATA -> onPart(FileTransferData.parse(msg))
                else -> emptyList()
            }
        }

        private fun onDownloadStarted(r: DownloadResponse) {
            if (transfer != null) incomplete("začal další soubor")
            fresh = false
            transfer = if (r.ok && r.fileSize in 1..MAX_FILE_BYTES) Transfer(r.fileSize.toInt()) else null
        }

        private fun onPart(part: FileTransferData): List<ByteArray> {
            val t = transfer
            if (t == null) {
                if (fresh) incomplete("připojení uprostřed přenosu")
                fresh = false
                return emptyList()
            }
            return when (t.add(part)) {
                Transfer.Step.MORE -> emptyList()
                Transfer.Step.DONE -> finish(t.bytes()).also { transfer = null }
                Transfer.Step.BROKEN -> {
                    incomplete("chybí začátek nebo část")
                    transfer = null
                    emptyList()
                }
            }
        }
    }

    /** Novější přenos: soubor jde vlastním kanálem jako holý proud a končí zavřením kanálu. */
    private inner class RawFileStream : Stream() {
        private val buffer = ByteArrayOutputStream()
        private var damaged = false

        override fun take(data: ByteArray): List<ByteArray> {
            messagesHeard++
            if (buffer.size() + data.size > MAX_FILE_BYTES) damaged = true
            if (!damaged) buffer.write(data)
            return emptyList()
        }

        override fun lost() {
            damaged = true
        }

        override fun end(): List<ByteArray> = when {
            damaged -> emptyList<ByteArray>().also { incomplete("v proudu chybí data") }
            else -> finish(buffer.toByteArray())
        }
    }

    private class FindCall(val seq: Int, val seconds: Int, var repeats: Int = 0)

    private class Transfer(private val total: Int) {
        enum class Step { MORE, DONE, BROKEN }

        private var data = ByteArray(minOf(total, INITIAL_BUFFER))
        private var size = 0

        /** Průběžné CRC na začátku každé přijaté části a na konci dat. Opakovaná část začíná vždy na některém z nich. */
        private val crcAt = TreeMap<Int, Int>().apply { put(0, 0) }

        fun bytes(): ByteArray = data.copyOf(size)

        /**
         * Část navazuje na konec přijatých dat, nebo se opakuje (Garmin Connect si ji vyžádal znovu). Část s vadným
         * průběžným CRC se nepřidá: hodinky ji pošlou znovu od stejného místa.
         */
        fun add(part: FileTransferData): Step {
            val before = if (part.offset <= size && part.offset + part.data.size <= total) crcAt[part.offset.toInt()] else null
            if (before == null) return Step.BROKEN
            val crc = GarminCrc.update(before, part.data)
            if (crc == part.crc) {
                val at = part.offset.toInt()
                size = at + part.data.size
                if (size > data.size) data = data.copyOf(minOf(total, maxOf(size, data.size * 2)))
                part.data.copyInto(data, at)
                crcAt.tailMap(at, false).clear()
                crcAt[size] = crc
            }
            return if (size == total) Step.DONE else Step.MORE
        }
    }

    companion object {
        /** Největší soubor, který se skládá v paměti; stejná mez jako u vlastního stahování. */
        const val MAX_FILE_BYTES = 16L * 1024 * 1024
        private const val INITIAL_BUFFER = 64 * 1024
        private const val UNANSWERED_REPEATS = 2

        /** Po tolika nečitelných rámcích bez jediného platného neznámý kanál není GFDI (např. živý tep). */
        private const val MAX_FOREIGN_FRAMES = 64

        /** Kanály 0x2018 až 0xE018 pro obsah souborů mimo GFDI. Hodinky je střídají dokola, chybějící číslo = ztracený soubor. */
        val FILE_SERVICES = (1..7).map { (it shl 13) or 0x18 }.toSet()
    }
}

/**
 * Pořadí paketů MLR na straně, která jen poslouchá: opakované zahodí, předběhnuté podrží, dokud nedorazí chybějící.
 * Když chybějící nepřijde ani po [MAX_WAITING] dalších, pokračuje se za mezerou ([Ready.gap]).
 */
internal class ReceiveOrder {
    class Ready(val payloads: List<ByteArray>, val gap: Boolean = false)

    private var expected = -1
    private val waiting = HashMap<Int, ByteArray>()

    fun accept(seq: Int, data: ByteArray): Ready {
        if (expected < 0) expected = seq
        if (ahead(seq) >= MlrHeader.HALF_WINDOW) return Ready(emptyList())
        waiting[seq] = data
        val gap = seq != expected && waiting.size > MAX_WAITING
        if (gap) expected = waiting.keys.minBy(::ahead)
        val ready = ArrayList<ByteArray>(1)
        while (true) {
            ready += waiting.remove(expected) ?: break
            expected = (expected + 1) and MlrHeader.SEQ_MASK
        }
        return Ready(ready, gap)
    }

    private fun ahead(seq: Int): Int = (seq - expected) and MlrHeader.SEQ_MASK

    private companion object {
        const val MAX_WAITING = 24
    }
}

/**
 * Najde celý FIT soubor v zachyceném proudu. Proud novějšího přenosu může mít před souborem krátkou hlavičku a obsah
 * zabalený (deflate/zlib); přesný tvar není veřejně popsaný, proto se zkusí všechny možnosti a rozhodne kontrolní součet FIT.
 */
internal object FitExtractor {
    private const val MAX_PREFIX = 16

    fun find(bytes: ByteArray): ByteArray? {
        val prefixes = 0..minOf(MAX_PREFIX, bytes.size - 1)
        return prefixes.firstNotNullOfOrNull { plain(bytes, it) }
            ?: prefixes.firstNotNullOfOrNull { at -> inflate(bytes, at, raw = false)?.let { plain(it, 0) } ?: inflate(bytes, at, raw = true)?.let { plain(it, 0) } }
    }

    /** Soubor (nebo řetěz souborů) od [at] do konce, jinak jeden soubor podle délky v jeho hlavičce. */
    private fun plain(bytes: ByteArray, at: Int): ByteArray? {
        val header = FitIntegrity.headerSize(bytes, at) ?: return null
        val single = at + header + FitIntegrity.u32(bytes, at + FitIntegrity.DATA_SIZE_AT) + FitIntegrity.CRC_BYTES
        return sequenceOf(bytes.size.toLong(), single).filter { it <= bytes.size }
            .map { bytes.copyOfRange(at, it.toInt()) }.firstOrNull(FitIntegrity::isWhole)
    }

    private fun inflate(bytes: ByteArray, at: Int, raw: Boolean): ByteArray? {
        val inflater = Inflater(raw)
        return try {
            inflater.setInput(bytes, at, bytes.size - at)
            val out = ByteArrayOutputStream()
            val chunk = ByteArray(8 * 1024)
            var n = inflater.inflate(chunk)
            while (n > 0 && out.size() < SharedLinkListener.MAX_FILE_BYTES) {
                out.write(chunk, 0, n)
                n = inflater.inflate(chunk)
            }
            out.toByteArray()
        } catch (@Suppress("SwallowedException") notDeflate: DataFormatException) {
            null
        } finally {
            inflater.end()
        }
    }
}
