@file:Suppress("MagicNumber") // formát btsnoop, HCI, L2CAP a ATT je daný specifikacemi (RFC 1761, Bluetooth Core)

package app.pulse4.garmin.ble.tools

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.CobsFrameAssembler
import app.pulse4.garmin.ble.GarminProtocolException
import app.pulse4.garmin.ble.GfdiCodec
import app.pulse4.garmin.ble.GfdiId
import app.pulse4.garmin.ble.GfdiResponse
import app.pulse4.garmin.ble.MlrHeader
import app.pulse4.garmin.ble.MultiLink
import app.pulse4.garmin.ble.ProtobufPacket
import app.pulse4.garmin.ble.ProtobufWire
import app.pulse4.garmin.ble.TrafficRecorder
import app.pulse4.garmin.ble.hexToBytes
import app.pulse4.garmin.ble.toHex
import java.io.Writer
import java.time.Instant

/** Směr paketu z pohledu telefonu. */
enum class Dir { TX, RX }

/** Jeden paket na úrovni GATT hodnoty (zápis nebo notifikace) s časem. */
data class CapturedPacket(val tMs: Long, val dir: Dir, val attHandle: Int?, val value: ByteArray)

/**
 * Záznam provozu pulse4 („.gfdilog“): jeden řádek na událost, `čas_ms TX|RX|NOTE hex|text`.
 * Čitelný, snadno sdílitelný a stejný formát čte [CaptureDecoder]. Obsahuje zdravotní data z hodinek, proto se
 * ukládá jen lokálně a sdílí se jen výslovnou akcí uživatele.
 */
class GfdiLogRecorder(private val out: Writer, private val clock: () -> Long = System::currentTimeMillis) : TrafficRecorder {
    @Synchronized override fun tx(packet: ByteArray) = line("TX", packet.toHex())
    @Synchronized override fun rx(packet: ByteArray) = line("RX", packet.toHex())
    // Audit 2026-12 (8): every control character (CR too) would start a forged record in parse().
    @Synchronized override fun note(text: String) = line("NOTE", text.map { if (it.isISOControl()) ' ' else it }.joinToString(""))

    private fun line(kind: String, body: String) {
        out.write("${clock()} $kind $body\n")
        out.flush()
    }

    companion object {
        const val HEADER = "# pulse4 gfdilog v1"

        fun parse(text: String): List<CapturedPacket> = text.lineSequence().mapNotNull { l ->
            val parts = l.trim().split(' ', limit = 3)
            if (parts.size < 3 || l.startsWith("#")) return@mapNotNull null
            val t = parts[0].toLongOrNull() ?: return@mapNotNull null
            when (parts[1]) {
                "TX" -> CapturedPacket(t, Dir.TX, null, parts[2].hexToBytes())
                "RX" -> CapturedPacket(t, Dir.RX, null, parts[2].hexToBytes())
                else -> null
            }
        }.toList()
    }
}

/**
 * Záznam provozu v paměti s horní mezí: nic se nepíše na disk nešifrovaně (aplikace obsah na konci zapečetí)
 * a dlouhá synchronizace nemůže paměť vyčerpat. Po dosažení limitu se připíše jediná poznámka a dál se zahazuje.
 */
class BoundedLogWriter(private val maxChars: Int = DEFAULT_MAX_CHARS) : Writer() {
    private val sb = StringBuilder()
    var truncated: Boolean = false
        private set

    override fun write(cbuf: CharArray, off: Int, len: Int) {
        if (truncated) return
        if (sb.length + len > maxChars) {
            truncated = true
            sb.append("${System.currentTimeMillis()} NOTE záznam zkrácen: dosažen limit $maxChars znaků\n")
            return
        }
        sb.appendRange(cbuf, off, off + len)
    }

    override fun flush() = Unit
    override fun close() = Unit
    override fun toString(): String = sb.toString()

    companion object {
        /** ~8 MB textu = desítky tisíc paketů; běžná synchronizace má jednotky MB. */
        const val DEFAULT_MAX_CHARS = 8 shl 20
    }
}

/**
 * Záznam provozu jednoho spojení, které může trvat i celé dny. Přepínač záznamu a smazání záznamů proto platí hned:
 * po každé změně ([changes]) se dosavadní obsah zahodí a začne se nový záznam, nebo se už nic nezapisuje.
 */
class SwitchedTrafficLog(private val wanted: () -> Boolean, private val changes: () -> Int, private val clock: () -> Long = System::currentTimeMillis) : TrafficRecorder {
    private var seen: Int? = null
    private var content: BoundedLogWriter? = null
    private var recorder: TrafficRecorder = TrafficRecorder.None

    /** Začátek současného záznamu; odlišuje jeho soubor od předchozích. */
    var startedMs = 0L
        private set

    override fun tx(packet: ByteArray) = current().tx(packet)
    override fun rx(packet: ByteArray) = current().rx(packet)
    override fun note(text: String) = current().note(text)

    /** Obsah k uložení; `null` = záznam je vypnutý. */
    @Synchronized fun text(): String? {
        current()
        return content?.toString()
    }

    @Synchronized private fun current(): TrafficRecorder {
        val now = changes()
        if (now != seen) {
            seen = now
            startedMs = clock()
            content = if (wanted()) BoundedLogWriter().also { it.write(GfdiLogRecorder.HEADER + "\n") } else null
            recorder = content?.let { GfdiLogRecorder(it, clock) } ?: TrafficRecorder.None
        }
        return recorder
    }
}

/**
 * Čtení Android HCI snoop logu (`btsnoop_hci.log`, formát btsnoop dle RFC 1761 s datalinkem 1002 = HCI UART/H4,
 * nebo 1001 = HCI bez typu). Vytáhne ATT zápisy (Write Command/Request) a notifikace/indikace a vrátí je jako
 * [CapturedPacket]. Fragmentované L2CAP pakety skládá podle spojení (ACL handle).
 */
object BtSnoopReader {
    private val MAGIC = "btsnoop\u0000".toByteArray(Charsets.ISO_8859_1)
    private const val EPOCH_DELTA_US = 0x00dcddb30f2f8000L // mikrosekundy od 0 n. l. do 1970

    fun isBtSnoop(bytes: ByteArray) = bytes.size >= 16 && bytes.copyOfRange(0, 8).contentEquals(MAGIC)

    // Binární parser vrstev btsnoop → HCI → ACL → L2CAP → ATT; rozdělení by čitelnost nezlepšilo.
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements", "ComplexCondition")
    fun read(bytes: ByteArray): List<CapturedPacket> {
        if (!isBtSnoop(bytes)) throw GarminProtocolException("Nejde o btsnoop soubor")
        val datalink = be32(bytes, 12)
        var pos = 16
        val out = ArrayList<CapturedPacket>()
        val partial = HashMap<Int, java.io.ByteArrayOutputStream>()
        val expected = HashMap<Int, Int>()
        while (pos + 24 <= bytes.size) {
            val inclLen = be32(bytes, pos + 4).toInt()
            val flags = be32(bytes, pos + 8).toInt()
            val tsUs = be64(bytes, pos + 16)
            pos += 24
            if (inclLen < 0 || pos + inclLen > bytes.size) break
            var rec = bytes.copyOfRange(pos, pos + inclLen)
            pos += inclLen
            val received = flags and 1 == 1
            if (datalink == 1002L) {
                if (rec.isEmpty() || rec[0].toInt() != 0x02) continue // jen ACL data
                rec = rec.copyOfRange(1, rec.size)
            }
            if (rec.size < 4) continue
            val hdr = (rec[0].toInt() and 0xFF) or ((rec[1].toInt() and 0xFF) shl 8)
            val conn = hdr and 0x0FFF
            val pb = (hdr ushr 12) and 0x3
            val data = rec.copyOfRange(4, rec.size)
            val tMs = (tsUs - EPOCH_DELTA_US) / 1000
            val l2cap: ByteArray? = if (pb == 0x1) {
                val buf = partial[conn] ?: continue
                buf.write(data)
                if (buf.size() >= (expected[conn] ?: Int.MAX_VALUE)) {
                    partial.remove(conn)
                    buf.toByteArray()
                } else {
                    null
                }
            } else {
                if (data.size < 4) continue
                val len = (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8)
                if (data.size - 4 < len) {
                    partial[conn] = java.io.ByteArrayOutputStream().apply { write(data) }
                    expected[conn] = len + 4
                    null
                } else {
                    data
                }
            }
            l2cap?.let { attOf(it) }?.let { (op, handle, value) ->
                val dir = if (received) Dir.RX else Dir.TX
                if (op in WRITE_OPS && dir == Dir.TX || op in NOTIFY_OPS && dir == Dir.RX) out += CapturedPacket(tMs, dir, handle, value)
            }
        }
        return out
    }

    private val WRITE_OPS = setOf(0x12, 0x52)
    private val NOTIFY_OPS = setOf(0x1B, 0x1D)

    /** Bezpečnostní událost HCI: změna šifrování spojení (Encryption Change v1/v2, obnova klíče). */
    data class SecurityEvent(val tMs: Long, val connHandle: Int, val encrypted: Boolean, val status: Int)

    /**
     * Události šifrování z HCI snoop logu. Slouží k ověření, že telefon zapnul šifrování spojení dřív, než
     * proběhl první paket GFDI (viz [CaptureDecoder.securityReport]). Android tuto informaci aplikaci nedává.
     */
    @Suppress("LoopWithTooManyJumpStatements")
    fun securityEvents(bytes: ByteArray): List<SecurityEvent> {
        if (!isBtSnoop(bytes)) return emptyList()
        val datalink = be32(bytes, 12)
        var pos = 16
        val out = ArrayList<SecurityEvent>()
        while (pos + 24 <= bytes.size) {
            val inclLen = be32(bytes, pos + 4).toInt()
            val flags = be32(bytes, pos + 8).toInt()
            val tsUs = be64(bytes, pos + 16)
            pos += 24
            if (inclLen < 0 || pos + inclLen > bytes.size) break
            val rec = hciEvent(bytes.copyOfRange(pos, pos + inclLen), datalink, flags)
            pos += inclLen
            if (rec == null || rec.size < 2) continue
            eventOf(rec[0].toInt() and 0xFF, rec.copyOfRange(2, rec.size), (tsUs - EPOCH_DELTA_US) / 1000)?.let { out += it }
        }
        return out
    }

    /** Tělo HCI události (bez typu H4), jinak null. H1: událost = přijatý paket s příznakem příkaz/událost. */
    private fun hciEvent(rec: ByteArray, datalink: Long, flags: Int): ByteArray? = when {
        datalink == 1002L -> if (rec.isNotEmpty() && rec[0].toInt() == 0x04) rec.copyOfRange(1, rec.size) else null
        flags and 0x3 == 0x3 -> rec
        else -> null
    }

    private fun eventOf(code: Int, p: ByteArray, tMs: Long): SecurityEvent? {
        val ok = p.isNotEmpty() && p[0].toInt() == 0
        return when {
            // Encryption Change (v1 0x08, v2 0x59): status, handle u16, enabled u8
            (code == 0x08 || code == 0x59) && p.size >= 4 -> SecurityEvent(tMs, u16(p, 1) and 0x0FFF, ok && p[3].toInt() != 0, p[0].toInt() and 0xFF)
            // Encryption Key Refresh Complete: status, handle u16
            code == 0x30 && p.size >= 3 -> SecurityEvent(tMs, u16(p, 1) and 0x0FFF, ok, p[0].toInt() and 0xFF)
            else -> null
        }
    }

    private fun u16(b: ByteArray, o: Int) = (b[o].toInt() and 0xFF) or ((b[o + 1].toInt() and 0xFF) shl 8)

    /** L2CAP rámec → (ATT opcode, handle, hodnota) pro kanál ATT (CID 4). */
    @Suppress("ReturnCount")
    private fun attOf(l2: ByteArray): Triple<Int, Int, ByteArray>? {
        if (l2.size < 7) return null
        val cid = (l2[2].toInt() and 0xFF) or ((l2[3].toInt() and 0xFF) shl 8)
        if (cid != 4) return null
        val op = l2[4].toInt() and 0xFF
        val handle = (l2[5].toInt() and 0xFF) or ((l2[6].toInt() and 0xFF) shl 8)
        return Triple(op, handle, l2.copyOfRange(7, l2.size))
    }

    private fun be32(b: ByteArray, o: Int): Long =
        ((b[o].toLong() and 0xFF) shl 24) or ((b[o + 1].toLong() and 0xFF) shl 16) or ((b[o + 2].toLong() and 0xFF) shl 8) or (b[o + 3].toLong() and 0xFF)

    private fun be64(b: ByteArray, o: Int): Long = (be32(b, o) shl 32) or be32(b, o + 4)
}

/**
 * Rozbor záznamu: pakety ML (handle 0 = správa kanálů) a COBS rámce GFDI, výpis zpráv s názvy a obsahem.
 * Funguje pro záznam pulse4 i pro HCI snoop log z Garmin Connect, takže jde porovnat, co posílá oficiální
 * aplikace a co pulse4. Neznámé zprávy se vypíšou hexadecimálně: to je surovina pro doplnění protokolu.
 */
object CaptureDecoder {
    data class Stats(var packets: Int = 0, var messages: Int = 0, var badFrames: Int = 0, val counts: MutableMap<String, Int> = sortedMapOf())

    /** S `contents = false` jen druh, čas a velikost zpráv (výpis do balíčku diagnostiky). */
    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements")
    fun decode(packets: List<CapturedPacket>, out: Appendable, contents: Boolean = true): Stats {
        val stats = Stats()
        // Každý směr a každý ATT handle má vlastní proud COBS.
        val assemblers = HashMap<String, CobsFrameAssembler>()
        for (p in packets) {
            stats.packets++
            val v = p.value
            if (v.isEmpty()) continue
            val t = Instant.ofEpochMilli(p.tMs)
            val b0 = v[0].toInt() and 0xFF
            if (b0 == MultiLink.MGMT_HANDLE && v.size >= 10) {
                val m = runCatchingCancellable { MultiLink.decodeMgmt(v) }.getOrNull()
                out.append("$t ${p.dir} ML  ${m ?: v.toHex()}\n")
                continue
            }
            val mlHandle: Int
            val streamChunk: ByteArray
            val tag: String
            if (MlrHeader.isReliable(v)) {
                val (hdr, body) = MlrHeader.decode(v)
                mlHandle = hdr.handle
                if (body.isEmpty()) {
                    out.append("$t ${p.dir} h$mlHandle MLR-ACK req=${hdr.reqNum}\n")
                    continue
                }
                streamChunk = body
                tag = "h$mlHandle(MLR s=${hdr.seqNum}/a=${hdr.reqNum})"
            } else {
                mlHandle = b0
                streamChunk = v.copyOfRange(1, v.size)
                tag = "h$mlHandle"
            }
            val key = "${p.dir}/${p.attHandle}/$mlHandle"
            val asm = assemblers.getOrPut(key) { CobsFrameAssembler() }
            val frames = try {
                asm.push(streamChunk)
            } catch (e: GarminProtocolException) {
                stats.badFrames++
                out.append("$t ${p.dir} !!  ${e.message}\n")
                emptyList()
            }
            for (f in frames) {
                val msg = try {
                    GfdiCodec.decode(f)
                } catch (e: GarminProtocolException) {
                    stats.badFrames++
                    out.append("$t ${p.dir} !!  ${e.message}${if (contents) ": ${f.toHex()}" else ""}\n")
                    continue
                }
                stats.messages++
                stats.counts.merge(msg.name, 1, Int::plus)
                val detail = if (contents) formatDetail(msg) else outline(msg)
                out.append("$t ${p.dir} $tag ${msg.name}${msg.sequence?.let { " seq=$it" } ?: ""} [${msg.payload.size} B] $detail\n")
            }
        }
        out.append("\n# ${summaryLine(stats)}\n")
        stats.counts.forEach { (k, n) -> out.append("#   $k: $n\n") }
        return stats
    }

    /**
     * Souhrn výpisu. Počet stojí za popiskem, takže věta platí pro každé číslo; dřívější „1 paketů, 2 zpráv GFDI,
     * 1 chybných rámců“ mělo tvar jen pro pět a víc.
     */
    internal fun summaryLine(stats: Stats): String =
        "Souhrn: pakety: ${stats.packets}, zprávy GFDI: ${stats.messages}, chybné rámce: ${stats.badFrames}"

    /** Jen na kterou zprávu je to odpověď a s jakým výsledkem; samotný obsah se nevypíše. */
    private fun outline(msg: app.pulse4.garmin.ble.GfdiMessage): String =
        runCatchingCancellable { GfdiResponse.parse(msg) }.getOrNull()?.takeIf { msg.id == GfdiId.RESPONSE }
            ?.let { "na ${GfdiId.name(it.requestId)} stav=${it.status}" }.orEmpty()

    private fun formatDetail(msg: app.pulse4.garmin.ble.GfdiMessage): String = when (msg.id) {
        GfdiId.RESPONSE -> runCatchingCancellable { GfdiResponse.parse(msg) }.getOrNull()?.let {
            "na ${GfdiId.name(it.requestId)} stav=${it.status} ${it.extra.toHex().take(DETAIL_HEX)}"
        } ?: msg.payload.toHex()
        GfdiId.PROTOBUF_REQUEST, GfdiId.PROTOBUF_RESPONSE -> ProtobufPacket.parseOrNull(msg)?.let { pb ->
            "reqId=${pb.requestId} off=${pb.dataOffset}/${pb.totalLength} ${ProtobufWire.summarize(pb.payload)}"
        } ?: msg.payload.toHex().take(DETAIL_HEX)
        else -> msg.payload.toHex().take(DETAIL_HEX) + if (msg.payload.size * 2 > DETAIL_HEX) "…" else ""
    }

    /**
     * Ověření šifrování ze snoop logu: bylo spojení zašifrované před prvním paketem Garmin služby?
     * Vrací text do výpisu; prázdný seznam událostí = záznam neobsahuje HCI události (např. `.gfdilog`).
     */
    fun securityReport(events: List<BtSnoopReader.SecurityEvent>, packets: List<CapturedPacket>): String {
        if (events.isEmpty()) return "# Šifrování: záznam neobsahuje HCI události (nelze ověřit)\n"
        val firstData = packets.firstOrNull()?.tMs
        val firstOn = events.firstOrNull { it.encrypted }?.tMs
        val offAfter = firstOn?.let { on -> events.any { !it.encrypted && it.tMs > on } } ?: false
        val verdict = when {
            firstOn == null -> "NE – šifrování se v záznamu nezapnulo"
            firstData != null && firstData < firstOn -> "NE – první paket ($firstData) předběhl šifrování ($firstOn)"
            offAfter -> "POZOR – šifrování se během záznamu vypnulo"
            else -> "ANO – šifrování zapnuto ($firstOn) před prvním paketem (${firstData ?: tr(tr("žádný", "none"), "none")})"
        }
        return "# Šifrování: $verdict; událostí ${events.size}\n"
    }

    fun load(bytes: ByteArray): List<CapturedPacket> =
        if (BtSnoopReader.isBtSnoop(bytes)) BtSnoopReader.read(bytes) else GfdiLogRecorder.parse(String(bytes, Charsets.UTF_8))

    private const val DETAIL_HEX = 96
}

/** CLI: `./gradlew :garmin-ble:decodeCapture -Pcapture=btsnoop_hci.log [-Pout=vypis.txt]`. */
object CaptureDecoderCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val input = args.firstOrNull() ?: run {
            System.err.println("Použití: decodeCapture -Pcapture=<btsnoop_hci.log | záznam.gfdilog> [-Pout=<výstup.txt>]")
            return
        }
        val bytes = java.io.File(input).readBytes()
        val packets = CaptureDecoder.load(bytes)
        val sb = StringBuilder()
        CaptureDecoder.decode(packets, sb)
        sb.append(CaptureDecoder.securityReport(BtSnoopReader.securityEvents(bytes), packets))
        val outPath = args.getOrNull(1)
        if (outPath != null) java.io.File(outPath).writeText(sb.toString()) else print(sb)
    }
}

/** CLI: `./gradlew :garmin-ble:inspectFit -Pfit=/cesta/soubor.fit`. */
object FitInspectorCli {
    @JvmStatic
    fun main(args: Array<String>) {
        val input = args.firstOrNull() ?: run {
            System.err.println("Použití: inspectFit -Pfit=<soubor.fit>")
            return
        }
        val bytes = java.io.File(input).readBytes()
        val report = app.pulse4.fit.FitInspector.inspect(bytes)
        if (report == null) {
            System.err.println("Soubor nelze přečíst jako FIT: $input")
            return
        }
        print(report.format())
    }
}
