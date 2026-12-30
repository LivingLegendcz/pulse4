@file:Suppress("MagicNumber") // rozložení zpráv je dané protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import app.pulse4.domain.tr
import kotlinx.coroutines.delay

/** Soubor pro hodinky; [subType] je druh FIT souboru, například [WORKOUT]. */
class WatchUpload(val subType: Int, val bytes: ByteArray) {
    companion object {
        const val WORKOUT = 5
        const val SCHEDULE = 7
    }
}

/** Hodinky soubor nepřevzaly; [full] = nemají na něj místo. */
class WatchRefusedFile(message: String, val full: Boolean) : GarminProtocolException(message)

/**
 * Zápis souborů do hodinek: založit soubor, ohlásit přenos a poslat ho po částech s průběžným CRC. Po každém souboru
 * se ohlásí konec přenosu; hodinky pak zpracují všechno, co přišlo krátce po sobě, jako jednu dávku.
 *
 * Volá se ze stejné korutiny jako [GfdiSession.expect].
 */
class FileUpload(
    private val session: GfdiSession,
    maxPacketSize: Int,
    private val random: () -> Long = java.security.SecureRandom()::nextLong,
) {
    private val chunk = (maxPacketSize - OVERHEAD).coerceIn(MIN_CHUNK, MAX_CHUNK)

    suspend fun send(files: List<WatchUpload>) = files.forEachIndexed { i, file ->
        if (i > 0) delay(GAP_MS)
        try {
            sendOne(file)
        } catch (e: WatchRefusedFile) {
            throw e
        } catch (@Suppress("SwallowedException") e: GarminProtocolException) {
            // Zaneprázdněné hodinky občas na jeden soubor neodpoví; podruhé ho vezmou. Druhá chyba už platí.
            delay(GAP_MS)
            sendOne(file)
        }
    }

    private suspend fun sendOne(file: WatchUpload) {
        session.discardReceived { it.id == GfdiId.RESPONSE && GfdiResponse.parse(it).requestId in UPLOAD_IDS }
        val index = create(file)
        session.send(GfdiMessage(GfdiId.UPLOAD_REQUEST, LeWriter().u16(index).u32(file.bytes.size.toLong()).u32(0).u16(0).toByteArray()))
        val ready = answer(GfdiId.UPLOAD_REQUEST)
        accept(ready.u8(), noSpace = setOf(3))
        // Přenos začíná vždy od nuly; hodinky mohou určit jen výchozí hodnotu CRC.
        if (ready.u32() != 0L) throw GarminProtocolException(tr("Hodinky chtějí pokračovat v cizím souboru", "The watch wants to continue an unknown file"))
        ready.u32()
        transfer(file.bytes, ready.u16())
        session.send(SystemEvent.SYNC_COMPLETE.toMessage())
        session.expectOrNull(CLOSE_WAIT_MS) { it.id == GfdiId.RESPONSE && GfdiResponse.parse(it).requestId == GfdiId.SYSTEM_EVENT }
    }

    /** Založí soubor a vrátí jeho číslo v hodinkách. */
    private suspend fun create(file: WatchUpload): Int {
        val request = LeWriter().u32(file.bytes.size.toLong()).u8(FIT).u8(file.subType).u16(0).u8(0).u8(0).u16(0xFFFF).u16(0).u64(random())
        session.send(GfdiMessage(GfdiId.CREATE_FILE, request.toByteArray()))
        val r = answer(GfdiId.CREATE_FILE)
        accept(r.u8(), noSpace = setOf(2, 4, 5))
        return r.u16()
    }

    private suspend fun transfer(bytes: ByteArray, seed: Int) {
        var offset = 0
        var resends = 0
        while (offset < bytes.size) {
            val part = bytes.copyOfRange(offset, minOf(bytes.size, offset + chunk))
            val crc = GarminCrc.update(GarminCrc.update(seed, bytes, 0, offset), part)
            session.send(FileTransferData(0, crc, offset.toLong(), part).toMessage())
            val r = answer(GfdiId.FILE_TRANSFER_DATA)
            val status = r.u8()
            val next = r.u32()
            if (status == FileTransferData.TRANSFER_OK && next == offset.toLong() + part.size) {
                offset = next.toInt()
                resends = 0
            } else {
                val again = status in RESENDABLE && next in 0..bytes.size.toLong() && ++resends <= MAX_RESENDS
                if (!again) throw GarminProtocolException(tr("Hodinky přerušily přenos (stav $status)", "The watch stopped the transfer (status $status)"))
                offset = next.toInt()
            }
        }
    }

    private suspend fun answer(id: Int): LeReader {
        val r = session.expectResponse(id)
        if (!r.ack) accept(NOT_ACKED + r.status, emptySet())
        return LeReader(r.extra)
    }

    private fun accept(status: Int, noSpace: Set<Int>) {
        if (status == 0) return
        throw WatchRefusedFile(tr("Hodinky soubor nepřijaly (stav $status)", "The watch did not accept the file (status $status)"), status in noSpace)
    }

    private companion object {
        const val FIT = 128

        /** Hlavička a CRC zprávy (6 B) a údaje o části (7 B). */
        const val OVERHEAD = 13
        const val MIN_CHUNK = 32
        const val MAX_CHUNK = 500
        const val MAX_RESENDS = 5
        const val GAP_MS = 400L
        const val CLOSE_WAIT_MS = 3_000L

        /** Odliší odmítnutí celé zprávy (stav odpovědi) od důvodu, proč hodinky soubor nechtějí. */
        const val NOT_ACKED = 100

        /** Poslat znovu, špatné CRC, jiný posun: pokračuje se od místa, které hodinky řekly. */
        val RESENDABLE = setOf(0, 1, 3, 4)
        val UPLOAD_IDS = setOf(GfdiId.CREATE_FILE, GfdiId.UPLOAD_REQUEST, GfdiId.FILE_TRANSFER_DATA, GfdiId.SYSTEM_EVENT)
    }
}
