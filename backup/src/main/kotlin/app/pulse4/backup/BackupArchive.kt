package app.pulse4.backup

import app.pulse4.domain.tr
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import java.util.zip.ZipException
import javax.crypto.spec.SecretKeySpec

/** Klíč jedné zálohy odvozený z hesla; drží se jen po dobu zápisu a následného ověření téhož souboru. */
class ArchiveKey internal constructor(
    internal val key: SecretKeySpec,
    internal val salt: ByteArray,
    internal val iterations: Int,
)

/** Velikost a SHA-256 souboru zálohy: podle nich se pozná, že kopie u uživatele je táž, kterou aplikace zapsala. */
class ArchiveFingerprint(val bytes: Long, val sha256: ByteArray) {
    fun matches(other: ArchiveFingerprint): Boolean = bytes == other.bytes && MessageDigest.isEqual(sha256, other.sha256)
}

/** Výsledek zápisu archivu do souboru (po zpětném přečtení a ověření celého obsahu). */
class WrittenArchive(val entries: Int, val fingerprint: ArchiveFingerprint)

/** Co čtení archivu zjistilo: verzi formátu a počet položek. */
class ArchiveSummary(val version: Int, val entries: Int)

/**
 * Přenosný šifrovaný archiv, verze 2: zapisuje se i čte proudově, takže velikost zálohy neomezuje paměť telefonu
 * a zápis jde rovnou do cílového proudu (soubor, Storage Access Framework). Používá jen JCA (AES-256-GCM, PBKDF2)
 * a `java.util.zip`.
 *
 * Soubor: `hlavička | rámec*`
 * - hlavička (32 B) = `"P4BK" | 0x02 | salt(16) | iterace(4) | předpona nonce(7)`
 * - rámec = `příznak(1: 0 = další, 1 = poslední) | délka(4) | AES-256-GCM(blok)`; nonce = `předpona(7) | pořadí(4) |
 *   příznak(1)`, AAD = hlavička. Pořadí a příznak v nonce odhalí přeházené, vynechané i useknuté rámce; soubor bez
 *   posledního rámce je zkrácený.
 *
 * Otevřený text všech rámců za sebou je GZIP proud `položka* | konec`:
 * - položka = `0x01 | název (UTF) | { délka(4) | data }* | 0(4) | sha256(32)`
 * - konec = `0x00 | počet položek(4)`
 *
 * Verze 1 (jediný blok v paměti, [BackupCodec]) se dál čte týmž [read]. Celková velikost verze 2 není omezená;
 * meze jednotlivých kusů (rámec, blok položky, počet položek) jsou společné konstanty pro zápis i čtení.
 */
object BackupArchive {
    const val VERSION = 2

    /** Velikost bloku otevřeného textu, který se šifruje jako jeden rámec. */
    const val CHUNK_BYTES = 64 * 1024

    /** Největší šifrovaný rámec, který čtení přijme (zápis používá [CHUNK_BYTES] + značku). */
    const val MAX_FRAME_BYTES = 1024 * 1024 + ArchiveFormat.TAG_BYTES

    fun deriveKey(
        passphrase: CharArray,
        iterations: Int = BackupCodec.DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): ArchiveKey {
        require(passphrase.size >= BackupCodec.MIN_PASSPHRASE_CHARS) {
            tr("Heslo zálohy musí mít aspoň ${BackupCodec.MIN_PASSPHRASE_CHARS} znaků", "The backup password must have at least ${BackupCodec.MIN_PASSPHRASE_CHARS} characters")
        }
        require(iterations in BackupCodec.MIN_ITERATIONS..BackupCodec.MAX_ITERATIONS) { tr("Neplatný počet iterací", "Invalid number of iterations") }
        val salt = ByteArray(BackupCodec.SALT).also(random::nextBytes)
        return ArchiveKey(BackupCodec.deriveKey(passphrase, salt, iterations), salt, iterations)
    }

    /** Zapíše archiv do [out]; proud nezavírá. Vrací počet položek. Při výjimce z [body] zůstane soubor bez posledního rámce. */
    fun write(out: OutputStream, key: ArchiveKey, random: SecureRandom = SecureRandom(), body: (ArchiveWriter) -> Unit): Int {
        val noncePrefix = ByteArray(ArchiveFormat.NONCE_PREFIX_BYTES).also(random::nextBytes)
        val header = ByteBuffer.allocate(ArchiveFormat.HEADER_BYTES)
            .put(BackupCodec.MAGIC).put(VERSION.toByte()).put(key.salt).putInt(key.iterations).put(noncePrefix).array()
        out.write(header)
        val sealed = ChunkedAeadOutputStream(out, key.key, header, noncePrefix)
        val gzip = ArchiveGzipOutputStream(sealed)
        try {
            val writer = ArchiveWriter(DataOutputStream(gzip))
            body(writer)
            writer.finish()
            gzip.finish()
            sealed.finish()
            return writer.entryCount
        } finally {
            gzip.release()
        }
    }

    fun write(
        out: OutputStream,
        passphrase: CharArray,
        iterations: Int = BackupCodec.DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
        body: (ArchiveWriter) -> Unit,
    ): Int = write(out, deriveKey(passphrase, iterations, random), random, body)

    /**
     * Zapíše archiv do souboru, vynutí zápis na disk a celý soubor znovu přečte a ověří týmž klíčem (dešifrování všech
     * rámců, GZIP, kontrolní součty položek). Úspěch tedy znamená, že soubor na disku jde obnovit.
     */
    fun writeFile(
        file: File,
        passphrase: CharArray,
        iterations: Int = BackupCodec.DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
        body: (ArchiveWriter) -> Unit,
    ): WrittenArchive {
        val key = deriveKey(passphrase, iterations, random)
        val digest = MessageDigest.getInstance(ArchiveFormat.SHA_256)
        val written = FileOutputStream(file).use { fos ->
            val out = DigestOutputStream(BufferedOutputStream(fos, CHUNK_BYTES), digest)
            val count = write(out, key, random, body)
            out.flush()
            fos.fd.sync()
            count
        }
        val readBack = FileInputStream(file).use { read(BufferedInputStream(it, CHUNK_BYTES), key) { _, _ -> } }
        archiveCheck(readBack.entries == written) { tr("Zapsaná záloha neprošla kontrolou (počet položek)", "The written backup did not pass the check (number of items)") }
        return WrittenArchive(written, ArchiveFingerprint(file.length(), digest.digest()))
    }

    /** Velikost a SHA-256 libovolného proudu (např. dokumentu, do kterého se záloha právě zkopírovala). */
    fun fingerprint(input: InputStream): ArchiveFingerprint {
        val digest = MessageDigest.getInstance(ArchiveFormat.SHA_256)
        val buf = ByteArray(CHUNK_BYTES)
        var total = 0L
        var n = input.read(buf)
        while (n >= 0) {
            digest.update(buf, 0, n)
            total += n
            n = input.read(buf)
        }
        return ArchiveFingerprint(total, digest.digest())
    }

    /**
     * Přečte archiv verze 1 nebo 2. [onEntry] dostane každou položku jako proud; co z něj nepřečte, se přeskočí.
     * Data položky jsou ověřená šifrou už při čtení; kontrolní součet položky se porovná po návratu z [onEntry].
     * Vyvolá [BackupException] při špatném hesle, poškození, zkrácení nebo nepodporované verzi.
     */
    fun read(input: InputStream, passphrase: CharArray, onEntry: (name: String, data: InputStream) -> Unit): ArchiveSummary =
        ArchiveReader.open(input, passphrase, { salt, iterations -> BackupCodec.deriveKey(passphrase, salt, iterations) }, onEntry)

    /** Přečte archiv verze 2 klíčem, kterým byl právě zapsán (bez dalšího odvozování z hesla). */
    fun read(input: InputStream, key: ArchiveKey, onEntry: (name: String, data: InputStream) -> Unit): ArchiveSummary =
        ArchiveReader.open(input, null, { salt, iterations ->
            archiveCheck(salt.contentEquals(key.salt) && iterations == key.iterations) { tr("Archiv nepatří k tomuto klíči", "The archive does not belong to this key") }
            key.key
        }, onEntry)
}

/** Čtení archivu obou verzí; veřejné vstupy jsou [BackupArchive.read]. */
internal object ArchiveReader {
    fun open(
        input: InputStream,
        legacyPassphrase: CharArray?,
        keyFor: (salt: ByteArray, iterations: Int) -> SecretKeySpec,
        onEntry: (name: String, data: InputStream) -> Unit,
    ): ArchiveSummary = try {
        val data = DataInputStream(input)
        val prefix = ByteArray(BackupCodec.PREFIX)
        data.readFully(prefix)
        archiveCheck(prefix.copyOf(BackupCodec.MAGIC.size).contentEquals(BackupCodec.MAGIC)) { tr("Nejde o zálohu Pulse4", "This is not a Pulse4 backup") }
        when (val version = prefix[BackupCodec.MAGIC.size].toInt()) {
            BackupArchive.VERSION -> readV2(prefix, data, keyFor, onEntry)
            BackupCodec.VERSION -> readV1(prefix, data, legacyPassphrase, onEntry)
            else -> unsupportedVersion(version)
        }
    } catch (e: EOFException) {
        throw BackupException(tr("Archiv je zkrácený", "The archive is cut short"), e)
    } catch (e: ZipException) {
        throw BackupException(tr("Archiv je poškozený", "The archive is damaged"), e)
    }

    private fun unsupportedVersion(version: Int): Nothing = throw BackupException(tr("Nepodporovaná verze zálohy: $version", "Unsupported backup version: $version"))

    private fun readV1(
        prefix: ByteArray,
        data: DataInputStream,
        passphrase: CharArray?,
        onEntry: (name: String, data: InputStream) -> Unit,
    ): ArchiveSummary {
        if (passphrase == null) unsupportedVersion(BackupCodec.VERSION)
        val plain = BackupCodec.decrypt(prefix, data, passphrase)
        val entries = BackupCodec.forEachEntry(plain) { name, offset, length -> onEntry(name, ByteArrayInputStream(plain, offset, length)) }
        return ArchiveSummary(BackupCodec.VERSION, entries)
    }

    private fun readV2(
        prefix: ByteArray,
        data: DataInputStream,
        keyFor: (salt: ByteArray, iterations: Int) -> SecretKeySpec,
        onEntry: (name: String, data: InputStream) -> Unit,
    ): ArchiveSummary {
        val rest = ByteArray(ArchiveFormat.HEADER_BYTES - prefix.size)
        data.readFully(rest)
        val fields = ByteBuffer.wrap(rest)
        val salt = ByteArray(BackupCodec.SALT).also { fields.get(it) }
        val iterations = fields.getInt()
        val noncePrefix = ByteArray(ArchiveFormat.NONCE_PREFIX_BYTES).also { fields.get(it) }
        BackupCodec.checkIterations(iterations)
        val sealed = ChunkedAeadInputStream(data, keyFor(salt, iterations), prefix + rest, noncePrefix)
        val gzip = GZIPInputStream(sealed, BackupArchive.CHUNK_BYTES)
        try {
            val entries = readEntries(DataInputStream(gzip), onEntry)
            sealed.expectEnd()
            return ArchiveSummary(BackupArchive.VERSION, entries)
        } finally {
            gzip.close()
        }
    }

    private fun readEntries(data: DataInputStream, onEntry: (name: String, data: InputStream) -> Unit): Int {
        val seen = HashSet<String>()
        var marker = data.readUnsignedByte()
        while (marker == ArchiveFormat.ENTRY_MARKER) {
            val name = data.readUTF()
            BackupCodec.checkEntryName(name)
            archiveCheck(seen.add(name)) { tr("Duplicitní položka: $name", "Duplicate item: $name") }
            archiveCheck(seen.size <= BackupCodec.MAX_ENTRIES) { tr("Neplatný počet položek", "Invalid number of items") }
            val entry = EntryInputStream(data)
            onEntry(name, entry)
            entry.finish(name)
            marker = data.readUnsignedByte()
        }
        archiveCheck(marker == ArchiveFormat.END_MARKER && data.readInt() == seen.size) { tr("Archiv je poškozený (neplatný konec)", "The archive is damaged (invalid end)") }
        archiveCheck(data.read() < 0) { tr("Nadbytečná data za koncem archivu", "Extra data after the end of the archive") }
        return seen.size
    }
}

/** Zapisovač položek archivu verze 2; položky se zapisují v pořadí volání a hned se komprimují a šifrují. */
class ArchiveWriter internal constructor(private val out: DataOutputStream) {
    private val names = HashSet<String>()

    val entryCount: Int get() = names.size

    fun entry(name: String, data: ByteArray) = entry(name) { it.write(data) }

    /** Položka psaná proudově; [write] může zapsat libovolné množství dat bez znalosti délky předem. */
    fun entry(name: String, write: (OutputStream) -> Unit) {
        BackupCodec.checkEntryName(name)
        archiveCheck(names.add(name)) { tr("Duplicitní položka: $name", "Duplicate item: $name") }
        archiveCheck(names.size <= BackupCodec.MAX_ENTRIES) { tr("Archiv má příliš mnoho položek", "The archive has too many items") }
        out.writeByte(ArchiveFormat.ENTRY_MARKER)
        out.writeUTF(name)
        val blocks = EntryOutputStream(out)
        write(blocks)
        blocks.finish()
    }

    internal fun finish() {
        out.writeByte(ArchiveFormat.END_MARKER)
        out.writeInt(names.size)
        out.flush()
    }
}

internal object ArchiveFormat {
    const val SHA_256 = "SHA-256"
    const val SHA_256_BYTES = 32
    const val TRANSFORMATION = "AES/GCM/NoPadding"
    const val TAG_BYTES = 16
    const val TAG_BITS = 128
    const val NONCE_BYTES = 12
    const val NONCE_PREFIX_BYTES = 7
    const val HEADER_BYTES = BackupCodec.PREFIX + BackupCodec.SALT + Int.SIZE_BYTES + NONCE_PREFIX_BYTES
    const val FRAME_MORE = 0
    const val FRAME_LAST = 1
    const val ENTRY_MARKER = 1
    const val END_MARKER = 0
    const val ENTRY_BLOCK_BYTES = 32 * 1024
    const val MAX_ENTRY_BLOCK_BYTES = 1024 * 1024
    const val BYTE_MASK = 0xff
}

internal inline fun archiveCheck(condition: Boolean, message: () -> String) {
    if (!condition) throw BackupException(message())
}

/** GZIP s možností uvolnit nativní paměť kompresoru i tehdy, když zápis skončil výjimkou a proud se nedokončil. */
private class ArchiveGzipOutputStream(out: OutputStream) : GZIPOutputStream(out, BackupArchive.CHUNK_BYTES) {
    fun release() = def.end()
}

/** Položka rozdělená na bloky s délkou; za posledním blokem následuje nulová délka a SHA-256 celé položky. */
private class EntryOutputStream(private val out: DataOutputStream) : OutputStream() {
    private val digest = MessageDigest.getInstance(ArchiveFormat.SHA_256)
    private val block = ByteArray(ArchiveFormat.ENTRY_BLOCK_BYTES)
    private var fill = 0

    override fun write(b: Int) {
        if (fill == block.size) flushBlock()
        block[fill++] = b.toByte()
    }

    override fun write(b: ByteArray, off: Int, len: Int) {
        var offset = off
        var left = len
        while (left > 0) {
            if (fill == block.size) flushBlock()
            val n = minOf(left, block.size - fill)
            System.arraycopy(b, offset, block, fill, n)
            fill += n
            offset += n
            left -= n
        }
    }

    private fun flushBlock() {
        if (fill == 0) return
        out.writeInt(fill)
        out.write(block, 0, fill)
        digest.update(block, 0, fill)
        fill = 0
    }

    fun finish() {
        flushBlock()
        out.writeInt(0)
        out.write(digest.digest())
    }
}

private class EntryInputStream(private val src: DataInputStream) : InputStream() {
    private val digest = MessageDigest.getInstance(ArchiveFormat.SHA_256)
    private var leftInBlock = 0
    private var ended = false

    override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and ArchiveFormat.BYTE_MASK
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len > 0 && leftInBlock == 0 && !ended) nextBlock()
        val n = minOf(len, leftInBlock)
        if (n > 0) {
            src.readFully(b, off, n)
            digest.update(b, off, n)
            leftInBlock -= n
        }
        return if (n == 0 && len > 0) -1 else n
    }

    private fun nextBlock() {
        val size = src.readInt()
        archiveCheck(size in 0..ArchiveFormat.MAX_ENTRY_BLOCK_BYTES) { tr("Archiv je poškozený (neplatná velikost bloku)", "The archive is damaged (invalid block size)") }
        leftInBlock = size
        ended = size == 0
    }

    /** Přeskočí nepřečtený zbytek položky a porovná její kontrolní součet. */
    fun finish(name: String) {
        val skip = ByteArray(ArchiveFormat.ENTRY_BLOCK_BYTES)
        var n = read(skip, 0, skip.size)
        while (n >= 0) n = read(skip, 0, skip.size)
        val expected = ByteArray(ArchiveFormat.SHA_256_BYTES)
        src.readFully(expected)
        archiveCheck(MessageDigest.isEqual(expected, digest.digest())) { tr("Kontrolní součet nesedí: $name", "The checksum does not match: $name") }
    }
}
