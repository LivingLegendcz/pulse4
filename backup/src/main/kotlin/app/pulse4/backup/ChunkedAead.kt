package app.pulse4.backup

import app.pulse4.domain.tr
import java.io.DataInputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Nonce rámce: `předpona(7) | pořadí(4) | příznak(1)`; každý rámec má jiné pořadí, poslední navíc jiný příznak. */
private fun frameNonce(prefix: ByteArray, counter: Int, flag: Int): GCMParameterSpec = GCMParameterSpec(
    ArchiveFormat.TAG_BITS,
    ByteBuffer.allocate(ArchiveFormat.NONCE_BYTES).put(prefix).putInt(counter).put(flag.toByte()).array(),
)

/**
 * Šifruje proud po blocích [BackupArchive.CHUNK_BYTES] (AES-256-GCM, konstrukce STREAM) a rámce zapisuje rovnou
 * do [out]; v paměti je vždy nejvýš jeden blok. Rámec „další“ vzniká, až když je blok plný a přicházejí další data,
 * poslední rámec zapíše [finish]. [close] cílový proud nezavírá, ten patří volajícímu.
 */
internal class ChunkedAeadOutputStream(
    private val out: OutputStream,
    private val key: SecretKeySpec,
    private val header: ByteArray,
    private val noncePrefix: ByteArray,
) : OutputStream() {
    private val cipher = Cipher.getInstance(ArchiveFormat.TRANSFORMATION)
    private val chunk = ByteArray(BackupArchive.CHUNK_BYTES)
    private val sealed = ByteArray(BackupArchive.CHUNK_BYTES + ArchiveFormat.TAG_BYTES)
    private val frameHead = ByteBuffer.allocate(1 + Int.SIZE_BYTES)
    private var fill = 0
    private var counter = 0
    private var finished = false

    override fun write(b: Int) {
        if (fill == chunk.size) emit(ArchiveFormat.FRAME_MORE)
        chunk[fill++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var left = len
        while (left > 0) {
            if (fill == chunk.size) emit(ArchiveFormat.FRAME_MORE)
            val n = minOf(left, chunk.size - fill)
            System.arraycopy(b, offset, chunk, fill, n)
            fill += n
            offset += n
            left -= n
        }
    }

    /** Neúplný blok se při `flush` nezapisuje (rámce mají pevnou velikost); předá se jen pokyn cílovému proudu. */
    override fun flush() = out.flush()

    /** Zapíše poslední rámec (klidně prázdný). Bez něj je soubor při čtení odmítnut jako zkrácený. */
    fun finish() {
        emit(ArchiveFormat.FRAME_LAST)
        finished = true
        out.flush()
    }

    override fun close() = Unit

    private fun emit(flag: Int) {
        check(!finished) { tr("Archiv je už uzavřený", "The archive is already closed") }
        archiveCheck(counter >= 0) { tr("Archiv je příliš velký", "The archive is too large") }
        cipher.init(Cipher.ENCRYPT_MODE, key, frameNonce(noncePrefix, counter, flag))
        cipher.updateAAD(header)
        val n = cipher.doFinal(chunk, 0, fill, sealed, 0)
        frameHead.clear()
        out.write(frameHead.put(flag.toByte()).putInt(n).array())
        out.write(sealed, 0, n)
        counter++
        fill = 0
    }
}

/**
 * Čte rámce zapsané [ChunkedAeadOutputStream]. Vydává jen data, která prošla ověřením AES-GCM; chybné heslo se pozná
 * na prvním rámci, poškození, přeházení nebo vynechání rámce na tom, kterého se týká. [expectEnd] potvrdí, že proud
 * skončil posledním rámcem a za ním už nic není.
 */
internal class ChunkedAeadInputStream(
    private val src: DataInputStream,
    private val key: SecretKeySpec,
    private val header: ByteArray,
    private val noncePrefix: ByteArray,
) : InputStream() {
    private val cipher = Cipher.getInstance(ArchiveFormat.TRANSFORMATION)
    private var sealed = ByteArray(BackupArchive.CHUNK_BYTES + ArchiveFormat.TAG_BYTES)
    private var plain = ByteArray(sealed.size)
    private val one = ByteArray(1)
    private var pos = 0
    private var limit = 0
    private var counter = 0
    private var last = false

    override fun read(): Int = if (read(one, 0, 1) < 0) -1 else one[0].toInt() and ArchiveFormat.BYTE_MASK

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        while (len > 0 && pos == limit && !last) nextFrame()
        val n = minOf(len, limit - pos)
        System.arraycopy(plain, pos, b, off, n)
        pos += n
        return if (n == 0 && len > 0) -1 else n
    }

    override fun available(): Int = limit - pos

    override fun close() = Unit

    fun expectEnd() {
        if (pos == limit && !last) nextFrame()
        archiveCheck(last && pos == limit && src.read() < 0) { tr("Nadbytečná data za koncem archivu", "Extra data after the end of the archive") }
    }

    private fun nextFrame() {
        val flag = src.read()
        archiveCheck(flag >= 0) { tr("Archiv je zkrácený", "The archive is cut short") }
        archiveCheck(flag == ArchiveFormat.FRAME_MORE || flag == ArchiveFormat.FRAME_LAST) { tr("Archiv je poškozený (neplatný rámec)", "The archive is damaged (invalid frame)") }
        archiveCheck(counter >= 0) { tr("Archiv je příliš velký", "The archive is too large") }
        val len = src.readInt()
        archiveCheck(len in ArchiveFormat.TAG_BYTES..BackupArchive.MAX_FRAME_BYTES) { tr(
            "Archiv je poškozený (neplatná délka rámce)",
            "The archive is damaged (invalid frame length)",
        ) }
        if (sealed.size < len) {
            sealed = ByteArray(len)
            plain = ByteArray(len)
        }
        src.readFully(sealed, 0, len)
        cipher.init(Cipher.DECRYPT_MODE, key, frameNonce(noncePrefix, counter, flag))
        cipher.updateAAD(header)
        limit = try {
            cipher.doFinal(sealed, 0, len, plain, 0)
        } catch (e: AEADBadTagException) {
            throw BackupException(if (counter == 0) tr("Špatné heslo, nebo je archiv poškozený", "Wrong password, or the archive is damaged") else tr("Archiv je poškozený (blok $counter)", "The archive is damaged (block $counter)"), e)
        }
        pos = 0
        last = flag == ArchiveFormat.FRAME_LAST
        counter++
    }
}
