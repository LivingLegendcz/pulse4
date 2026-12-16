package app.pulse4.backup

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.zip.GZIPOutputStream
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Proudový formát zálohy verze 2 (G-03): velikost neomezuje paměť, každé poškození se pozná, verze 1 se dál čte. */
class BackupArchiveTest {
    private val pass = "správné-heslo-123".toCharArray()
    private val fast = 10_000 // jen pro rychlost testů

    private val entries: Map<String, ByteArray> = linkedMapOf(
        "manifest.json" to """{"format":2}""".toByteArray(),
        "empty" to ByteArray(0),
        "observations.jsonl" to ByteArray(5000) { it.toByte() },
        "tracks.jsonl" to Random(7).nextBytes(300_000), // nestlačitelná data přes několik rámců
        "plans/p1.json" to ByteArray(200_000) { 'a'.code.toByte() },
    )

    private fun seal(content: Map<String, ByteArray> = entries): ByteArray = ByteArrayOutputStream().also { out ->
        BackupArchive.write(out, pass, fast) { w -> content.forEach { (name, data) -> w.entry(name, data) } }
    }.toByteArray()

    private fun open(blob: ByteArray, passphrase: CharArray = pass): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        BackupArchive.read(ByteArrayInputStream(blob), passphrase) { name, data -> out[name] = data.readBytes() }
        return out
    }

    private fun failure(blob: ByteArray, passphrase: CharArray = pass): String =
        assertFailsWith<BackupException> { open(blob, passphrase) }.message.orEmpty()

    /** Rozdělí soubor na hlavičku a rámce (příznak, délka, šifrovaný blok). */
    private fun frames(blob: ByteArray): Pair<ByteArray, List<ByteArray>> {
        val header = blob.copyOf(ArchiveFormat.HEADER_BYTES)
        val out = ArrayList<ByteArray>()
        var pos = header.size
        while (pos < blob.size) {
            val len = ByteBuffer.wrap(blob, pos + 1, Int.SIZE_BYTES).getInt()
            val end = pos + 1 + Int.SIZE_BYTES + len
            out += blob.copyOfRange(pos, end)
            pos = end
        }
        return header to out
    }

    private fun join(header: ByteArray, frames: List<ByteArray>): ByteArray = frames.fold(header) { acc, f -> acc + f }

    /** Archiv se správným heslem, ale s libovolným (i zákeřným) otevřeným obsahem. */
    private fun forge(build: (DataOutputStream) -> Unit): ByteArray {
        val key = BackupArchive.deriveKey(pass, fast)
        val noncePrefix = ByteArray(ArchiveFormat.NONCE_PREFIX_BYTES).also(SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(ArchiveFormat.HEADER_BYTES)
            .put("P4BK".toByteArray()).put(2).put(key.salt).putInt(key.iterations).put(noncePrefix).array()
        val out = ByteArrayOutputStream().also { it.write(header) }
        val sealed = ChunkedAeadOutputStream(out, key.key, header, noncePrefix)
        GZIPOutputStream(sealed).also { gz -> DataOutputStream(gz).also(build).flush(); gz.finish() }
        sealed.finish()
        return out.toByteArray()
    }

    private fun DataOutputStream.rawEntry(name: String, data: ByteArray, sum: ByteArray = MessageDigest.getInstance("SHA-256").digest(data)) {
        writeByte(1); writeUTF(name)
        if (data.isNotEmpty()) { writeInt(data.size); write(data) }
        writeInt(0); write(sum)
    }

    @Test fun `round trip restores every entry byte for byte and in the written order`() {
        val back = open(seal())
        assertEquals(entries.keys.toList(), back.keys.toList())
        entries.forEach { (name, data) -> assertContentEquals(data, back.getValue(name), name) }
    }

    @Test fun `archive is compressed and split into frames of bounded size`() {
        val blob = seal()
        val (_, frames) = frames(blob)
        assertTrue(frames.size > 4, "300 kB nestlačitelných dat musí zabrat víc rámců, je jich ${frames.size}")
        assertTrue(frames.all { it.size <= 1 + Int.SIZE_BYTES + BackupArchive.CHUNK_BYTES + ArchiveFormat.TAG_BYTES })
        assertEquals(listOf(1), frames.map { it[0].toInt() }.filter { it != 0 }, "právě jeden poslední rámec")
        assertEquals(1, frames.last()[0].toInt())
        // 200 kB stejných znaků se musí stlačit: archiv je menší než součet položek.
        assertTrue(blob.size < entries.values.sumOf { it.size } - 150_000, "archiv má ${blob.size} B")
    }

    @Test fun `archive leaks no plaintext and a wrong passphrase is named as such`() {
        val blob = seal(mapOf("observations.jsonl" to "tajná hodnota tepu".repeat(50).toByteArray()))
        val text = String(blob, Charsets.ISO_8859_1)
        assertFalse(text.contains("observations"))
        assertFalse(text.contains("tajn"))
        assertTrue(failure(blob, "jine-heslo-123456".toCharArray()).contains("Špatné heslo"))
    }

    @Test fun `two archives of the same content differ and a short passphrase is refused for new backups`() {
        assertFalse(seal().contentEquals(seal()))
        assertFailsWith<IllegalArgumentException> { BackupArchive.write(ByteArrayOutputStream(), "abcdefghijk".toCharArray(), fast) { } }
    }

    @Test fun `every flipped bit is detected`() {
        val blob = seal()
        val (_, frames) = frames(blob)
        val secondFrame = ArchiveFormat.HEADER_BYTES + frames[0].size
        val positions = listOf(0, 4, 5, 20, 22, 26, 31, 32, 33, 37, 40, secondFrame, secondFrame + 1, secondFrame + 9, blob.size / 2, blob.size - 17, blob.size - 1)
        for (i in positions) {
            val bad = blob.copyOf().also { it[i] = (it[i].toInt() xor 1).toByte() }
            assertFailsWith<BackupException>("bit v pozici $i") { open(bad) }
        }
    }

    @Test fun `every truncation is detected including a cut exactly between two frames`() {
        val blob = seal()
        val (header, frames) = frames(blob)
        val cuts = listOf(0, 3, 5, 31, 32, 33, 36, 37, 100, blob.size - 20, blob.size - 1) +
            (1 until frames.size).map { join(header, frames.take(it)).size }
        for (cut in cuts) assertFailsWith<BackupException>("zkráceno na $cut") { open(blob.copyOf(cut)) }
        assertTrue(failure(join(header, frames.dropLast(1))).contains("zkrácený"))
        assertTrue(failure(blob + byteArrayOf(1)).contains("Nadbytečná"))
    }

    @Test fun `frames cannot be reordered dropped repeated or moved between archives`() {
        val blob = seal()
        val (header, frames) = frames(blob)
        assertFailsWith<BackupException>("prohozené rámce") { open(join(header, listOf(frames[1], frames[0]) + frames.drop(2))) }
        assertFailsWith<BackupException>("vynechaný rámec") { open(join(header, frames.take(1) + frames.drop(2))) }
        assertFailsWith<BackupException>("zopakovaný rámec") { open(join(header, frames.take(2) + frames.drop(1))) }
        // Prostřední rámec označený za poslední (useknutí s přepsaným příznakem).
        val relabelled = frames[1].copyOf().also { it[0] = 1 }
        assertFailsWith<BackupException>("přepsaný příznak") { open(join(header, listOf(frames[0], relabelled))) }
        // Rámec ze záloh téhož hesla, ale jiné hlavičky (jiná sůl a předpona nonce).
        val (_, otherFrames) = frames(seal())
        assertFailsWith<BackupException>("cizí rámec") { open(join(header, listOf(otherFrames[0]) + frames.drop(1))) }
    }

    @Test fun `unknown version foreign file and absurd kdf parameters are refused before any work`() {
        val blob = seal()
        assertTrue(failure(blob.copyOf().also { it[4] = 3 }).contains("Nepodporovaná verze zálohy: 3"))
        assertTrue(failure("%PDF-1.7 tohle není záloha, ale docela dlouhý cizí soubor".toByteArray()).contains("Nejde o zálohu"))
        assertTrue(failure(ByteArray(0)).contains("zkrácený"))
        val huge = blob.copyOf().also { ByteBuffer.wrap(it, 21, 4).putInt(Int.MAX_VALUE) }
        assertTrue(failure(huge).contains("Neplatné parametry"))
        val lyingFrame = blob.copyOf().also { ByteBuffer.wrap(it, ArchiveFormat.HEADER_BYTES + 1, 4).putInt(Int.MAX_VALUE) }
        assertTrue(failure(lyingFrame).contains("neplatná délka rámce"))
    }

    @Test fun `forged archives with path traversal duplicates lying counts or bad checksums are rejected`() {
        assertTrue(failure(forge { it.rawEntry("../../etc/passwd", ByteArray(0)); it.writeByte(0); it.writeInt(1) }).contains("Nebezpečný"))
        assertTrue(failure(forge { it.rawEntry("a", byteArrayOf(1)); it.rawEntry("a", byteArrayOf(2)); it.writeByte(0); it.writeInt(2) }).contains("Duplicitní"))
        assertTrue(failure(forge { it.rawEntry("a", byteArrayOf(1)); it.writeByte(0); it.writeInt(2) }).contains("neplatný konec"))
        assertTrue(failure(forge { it.rawEntry("a", byteArrayOf(1), ByteArray(32)); it.writeByte(0); it.writeInt(1) }).contains("Kontrolní součet nesedí: a"))
        assertTrue(failure(forge { it.writeByte(1); it.writeUTF("a"); it.writeInt(Int.MAX_VALUE) }).contains("neplatná velikost bloku"))
        assertTrue(failure(forge { it.writeByte(7) }).contains("neplatný konec"))
        assertTrue(failure(forge { it.rawEntry("a", byteArrayOf(1)) }).contains("zkrácený"))
        assertTrue(failure(forge { it.writeByte(0); it.writeInt(0); it.writeByte(9) }).contains("Nadbytečná"))
        // Kontrola, že pomocná funkce umí i platný archiv (jinak by předchozí tvrzení nic nedokazovala).
        assertEquals(listOf("a"), open(forge { it.rawEntry("a", byteArrayOf(1)); it.writeByte(0); it.writeInt(1) }).keys.toList())
    }

    @Test fun `entries are verified even when the consumer reads only part of them or nothing`() {
        val blob = seal()
        val seen = ArrayList<String>()
        val summary = BackupArchive.read(ByteArrayInputStream(blob), pass) { name, data ->
            seen += name
            if (name == "tracks.jsonl") data.read(ByteArray(10))
        }
        assertEquals(entries.keys.toList(), seen)
        assertEquals(2, summary.version)
        assertEquals(entries.size, summary.entries)
    }

    @Test fun `entry written as a stream needs no length up front`() {
        val out = ByteArrayOutputStream()
        val count = BackupArchive.write(out, pass, fast) { w ->
            w.entry("lines.jsonl") { stream -> repeat(20_000) { i -> stream.write("""{"i":$i}""".toByteArray()); stream.write('\n'.code) } }
            assertFailsWith<BackupException> { w.entry("lines.jsonl", ByteArray(1)) }
        }
        assertEquals(1, count)
        val lines = String(open(out.toByteArray()).getValue("lines.jsonl")).trim().lines()
        assertEquals(20_000, lines.size)
        assertEquals("""{"i":19999}""", lines.last())
    }

    @Test fun `version 1 archives stay readable through the streaming reader`() {
        val v1 = mapOf("observations.json" to """[{"a":1}]""".toByteArray(), "plans/p1.json" to ByteArray(5000) { it.toByte() }, "empty" to ByteArray(0))
        val blob = BackupCodec.seal(v1, pass, fast)
        val back = LinkedHashMap<String, ByteArray>()
        val summary = BackupArchive.read(ByteArrayInputStream(blob), pass) { name, data -> back[name] = data.readBytes() }
        assertEquals(1, summary.version)
        assertEquals(v1.size, summary.entries)
        assertEquals(v1.keys, back.keys)
        v1.forEach { (name, data) -> assertContentEquals(data, back.getValue(name), name) }
        assertTrue(failure(blob, "jine-heslo-123456".toCharArray()).contains("Špatné heslo"))
        assertFailsWith<BackupException> { open(blob.copyOf(blob.size - 5)) }
        assertFailsWith<BackupException> { open(blob.copyOf().also { it[blob.size / 2] = (it[blob.size / 2].toInt() xor 1).toByte() }) }
    }

    @Test fun `restore accepts the shorter passphrase an older backup was sealed with`() {
        // Zálohy před auditem L6 mohly mít heslo od 8 znaků; nový zápis je odmítne, čtení ne.
        val legacy = "osmznaku".toCharArray()
        val salt = ByteArray(16).also(SecureRandom()::nextBytes)
        val iv = ByteArray(12).also(SecureRandom()::nextBytes)
        val header = ByteArrayOutputStream().also { it.write("P4BK".toByteArray()); it.write(1); it.write(salt); DataOutputStream(it).writeInt(fast) }.toByteArray()
        val payload = ByteArrayOutputStream().also { bos ->
            DataOutputStream(bos).apply {
                writeInt(1); writeUTF("a"); writeInt(3)
                write(MessageDigest.getInstance("SHA-256").digest(byteArrayOf(1, 2, 3))); write(byteArrayOf(1, 2, 3))
            }
        }.toByteArray()
        val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(javax.crypto.Cipher.ENCRYPT_MODE, BackupCodec.deriveKey(legacy, salt, fast), javax.crypto.spec.GCMParameterSpec(128, iv))
            updateAAD(header)
        }
        val blob = header + iv + cipher.doFinal(payload)
        assertContentEquals(byteArrayOf(1, 2, 3), open(blob, legacy).getValue("a"))
    }

    @Test fun `file is verified after writing and its fingerprint matches what is on disk`() {
        val file = Files.createTempFile("p4bk", ".p4bk").toFile()
        try {
            val written = BackupArchive.writeFile(file, pass, fast) { w -> entries.forEach { (name, data) -> w.entry(name, data) } }
            assertEquals(entries.size, written.entries)
            assertEquals(file.length(), written.fingerprint.bytes)
            val onDisk = file.inputStream().use(BackupArchive::fingerprint)
            assertTrue(written.fingerprint.matches(onDisk))
            // Kopie, které chybí konec nebo má jiný bajt, se podle otisku pozná.
            val bytes = file.readBytes()
            assertFalse(written.fingerprint.matches(BackupArchive.fingerprint(ByteArrayInputStream(bytes.copyOf(bytes.size - 1)))))
            assertFalse(written.fingerprint.matches(BackupArchive.fingerprint(ByteArrayInputStream(bytes.also { it[40] = (it[40].toInt() xor 1).toByte() }))))
            assertFalse(written.fingerprint.matches(BackupArchive.fingerprint(ByteArrayInputStream(ByteArray(0)))))
        } finally {
            file.delete()
        }
    }

    @Test fun `interrupted write leaves a file that restore refuses as truncated`() {
        val out = ByteArrayOutputStream()
        assertFailsWith<IllegalStateException> {
            BackupArchive.write(out, pass, fast) { w ->
                w.entry("observations.jsonl", Random(1).nextBytes(200_000))
                error("disk je plný")
            }
        }
        assertTrue(out.size() > BackupArchive.CHUNK_BYTES, "část archivu už je zapsaná")
        assertTrue(failure(out.toByteArray()).contains("zkrácený"))
    }

    @Test fun `key of one archive does not open another`() {
        val key = BackupArchive.deriveKey(pass, fast)
        val own = ByteArrayOutputStream().also { BackupArchive.write(it, key) { w -> w.entry("a", byteArrayOf(1)) } }.toByteArray()
        assertEquals(1, BackupArchive.read(ByteArrayInputStream(own), key) { _, _ -> }.entries)
        assertFailsWith<BackupException> { BackupArchive.read(ByteArrayInputStream(seal()), key) { _, _ -> } }
        // Klíč bez hesla nestačí na verzi 1 (ta se vždy odvozuje z hesla).
        val v1 = BackupCodec.seal(mapOf("a" to byteArrayOf(1)), pass, fast)
        assertFailsWith<BackupException> { BackupArchive.read(ByteArrayInputStream(v1), key) { _, _ -> } }
    }

    /** Proud opakovatelných pseudonáhodných dat dané délky; nikdy není celý v paměti. */
    private class Noise(private var left: Long, seed: Int) : InputStream() {
        private val random = Random(seed)
        private val block = ByteArray(64 * 1024)
        override fun read(): Int = error("čte se po blocích")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left == 0L) return -1
            val n = minOf(len.toLong(), left, block.size.toLong()).toInt()
            random.nextBytes(block, 0, n)
            System.arraycopy(block, 0, b, off, n)
            left -= n
            return n
        }
    }

    private fun sha256(input: InputStream): Pair<Long, List<Byte>> {
        val print = BackupArchive.fingerprint(input)
        return print.bytes to print.sha256.toList()
    }

    @Test fun `archive larger than the old 64 MiB restore limit round trips through a file`() {
        val size = 80L * 1024 * 1024 // nestlačitelná data: soubor na disku je větší než dřívější strop čtení
        val file = File.createTempFile("p4bk-large", ".p4bk")
        try {
            val written = BackupArchive.writeFile(file, pass, fast) { w ->
                w.entry("manifest.json", "{}".toByteArray())
                w.entry("tracks.jsonl") { out: OutputStream -> Noise(size, seed = 42).copyTo(out, 64 * 1024) }
            }
            assertEquals(2, written.entries)
            assertTrue(file.length() > 64L * 1024 * 1024, "archiv má ${file.length()} B")
            val expected = sha256(Noise(size, seed = 42))
            var actual: Pair<Long, List<Byte>>? = null
            file.inputStream().buffered().use { input ->
                BackupArchive.read(input, pass) { name, data -> if (name == "tracks.jsonl") actual = sha256(data) }
            }
            assertEquals(expected, actual)
        } finally {
            file.delete()
        }
    }

    @Test fun `frames written by another implementation with an empty last frame are accepted`() {
        // Zapisovač, který poslední rámec nechá prázdný, je podle formátu platný.
        val key = BackupArchive.deriveKey(pass, fast)
        val noncePrefix = ByteArray(ArchiveFormat.NONCE_PREFIX_BYTES).also(SecureRandom()::nextBytes)
        val header = ByteBuffer.allocate(ArchiveFormat.HEADER_BYTES)
            .put("P4BK".toByteArray()).put(2).put(key.salt).putInt(key.iterations).put(noncePrefix).array()
        val plain = ByteArrayOutputStream().also { bos ->
            GZIPOutputStream(bos).use { gz -> DataOutputStream(gz).apply { rawEntry("a", byteArrayOf(5)); writeByte(0); writeInt(1); flush() } }
        }.toByteArray()
        fun frame(counter: Int, flag: Int, data: ByteArray): ByteArray {
            val nonce = ByteBuffer.allocate(12).put(noncePrefix).putInt(counter).put(flag.toByte()).array()
            val cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding").apply {
                init(javax.crypto.Cipher.ENCRYPT_MODE, key.key, javax.crypto.spec.GCMParameterSpec(128, nonce))
                updateAAD(header)
            }
            val sealed = cipher.doFinal(data)
            return ByteBuffer.allocate(5 + sealed.size).put(flag.toByte()).putInt(sealed.size).put(sealed).array()
        }
        val blob = header + frame(0, 0, plain) + frame(1, 1, ByteArray(0))
        assertContentEquals(byteArrayOf(5), open(blob).getValue("a"))
    }
}
