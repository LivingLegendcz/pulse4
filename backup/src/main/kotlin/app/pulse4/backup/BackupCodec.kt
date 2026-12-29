package app.pulse4.backup

import app.pulse4.domain.tr
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.InputStream
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

class BackupException(message: String, cause: Throwable? = null) : Exception(message, cause)

/**
 * Původní formát zálohy (verze 1): celý archiv je jediný blok AES-256-GCM v paměti. Nové zálohy se zapisují proudově
 * ve verzi 2 ([BackupArchive]); tento kodek zůstává kvůli čtení starších souborů `.p4bk` a sdílí s verzí 2 odvození
 * klíče a kontrolu názvů položek. Klíč vzniká z hesla uživatele (PBKDF2), ne z Keystore starého telefonu, takže
 * obnova funguje na jiném zařízení. Co do archivu patří, určuje volající (tokeny, vývojářská tajemství a soukromá
 * Reticulum identita se do něj nevkládají).
 *
 * Formát: `"P4BK" | verze(1) | salt(16) | iterace(4) | iv(12) | AES-256-GCM( payload )`, hlavička je součástí AAD.
 * payload: `počet(4) | { název(UTF) | délka(4) | sha256(32) | data }*`.
 */
object BackupCodec {
    const val VERSION = 1
    internal val MAGIC = byteArrayOf('P'.code.toByte(), '4'.code.toByte(), 'B'.code.toByte(), 'K'.code.toByte())
    internal const val SALT = 16
    private const val IV = 12
    private const val TAG = 16
    private const val SHA256_BYTES = 32
    private const val SHA_256 = "SHA-256"
    private const val AES_GCM = "AES/GCM/NoPadding"
    private const val KEY_BITS = 256
    private const val COPY_BUFFER = 64 * 1024

    /** Délka společného začátku všech verzí: `"P4BK" | verze(1)`. */
    internal const val PREFIX = 5
    private const val HEADER = PREFIX + SALT + Int.SIZE_BYTES
    const val DEFAULT_ITERATIONS = 600_000

    /** Minimální délka hesla nové zálohy (bezpečnostní audit L6; dříve 8). Obnova starších záloh není omezená. */
    const val MIN_PASSPHRASE_CHARS = 12
    internal const val MIN_ITERATIONS = 10_000
    internal const val MAX_ITERATIONS = 1_200_000
    const val MAX_ENTRIES = 100_000

    /**
     * Největší součet dat položek archivu verze 1. Platí shodně pro zápis ([seal]) i čtení ([open], [BackupArchive.read]);
     * verze 1 se celá drží v paměti, takže skutečnou mez dává paměť zařízení. Verze 2 žádnou mez celkové velikosti nemá.
     */
    const val MAX_TOTAL_BYTES = 512L * 1024 * 1024

    fun seal(
        entries: Map<String, ByteArray>,
        passphrase: CharArray,
        iterations: Int = DEFAULT_ITERATIONS,
        random: SecureRandom = SecureRandom(),
    ): ByteArray {
        require(passphrase.size >= MIN_PASSPHRASE_CHARS) { tr(
            "Heslo zálohy musí mít aspoň $MIN_PASSPHRASE_CHARS znaků",
            "The backup password must have at least $MIN_PASSPHRASE_CHARS characters",
        ) }
        require(entries.size <= MAX_ENTRIES && entries.values.sumOf { it.size.toLong() } <= MAX_TOTAL_BYTES) { tr("Archiv je příliš velký", "The archive is too large") }
        val salt = ByteArray(SALT).also(random::nextBytes)
        val iv = ByteArray(IV).also(random::nextBytes)
        val header = header(salt, iterations)
        val cipher = Cipher.getInstance(AES_GCM).apply {
            init(Cipher.ENCRYPT_MODE, deriveKey(passphrase, salt, iterations), GCMParameterSpec(TAG * Byte.SIZE_BITS, iv))
            updateAAD(header)
        }
        return header + iv + cipher.doFinal(payload(entries))
    }

    fun open(blob: ByteArray, passphrase: CharArray): Map<String, ByteArray> {
        archiveCheck(blob.size >= HEADER + IV + TAG) { tr("Archiv je zkrácený nebo poškozený", "The archive is cut short or damaged") }
        archiveCheck(blob.copyOf(MAGIC.size).contentEquals(MAGIC)) { tr("Nejde o zálohu Pulse4", "This is not a Pulse4 backup") }
        val version = blob[MAGIC.size].toInt()
        archiveCheck(version == VERSION) { tr("Nepodporovaná verze zálohy: $version", "Unsupported backup version: $version") }
        val plain = decrypt(blob.copyOf(PREFIX), ByteArrayInputStream(blob, PREFIX, blob.size - PREFIX), passphrase)
        val out = LinkedHashMap<String, ByteArray>()
        forEachEntry(plain) { name, offset, length -> out[name] = plain.copyOfRange(offset, offset + length) }
        return out
    }

    /**
     * Dešifruje archiv verze 1, jehož prvních [PREFIX] bajtů už volající přečetl. Šifrovaný text se do šifry posílá
     * po částech rovnou z proudu (bez další kopie souboru v paměti); výsledkem je celý otevřený payload.
     */
    internal fun decrypt(prefix: ByteArray, rest: InputStream, passphrase: CharArray): ByteArray = try {
        val input = DataInputStream(rest)
        val salt = ByteArray(SALT).also(input::readFully)
        val iterations = input.readInt()
        val iv = ByteArray(IV).also(input::readFully)
        checkIterations(iterations)
        val cipher = Cipher.getInstance(AES_GCM).apply {
            init(Cipher.DECRYPT_MODE, deriveKey(passphrase, salt, iterations), GCMParameterSpec(TAG * Byte.SIZE_BITS, iv))
            updateAAD(prefix)
            updateAAD(salt)
            updateAAD(ByteBuffer.allocate(Int.SIZE_BYTES).putInt(iterations).array())
        }
        decryptAll(cipher, input)
    } catch (e: EOFException) {
        throw BackupException(tr("Archiv je zkrácený nebo poškozený", "The archive is cut short or damaged"), e)
    } catch (e: AEADBadTagException) {
        throw BackupException(tr("Špatné heslo, nebo je archiv poškozený", "Wrong password, or the archive is damaged"), e)
    }

    /** Některé poskytovatele vydávají otevřený text až v `doFinal`, jiné průběžně; výsledek se skládá z obojího. */
    private fun decryptAll(cipher: Cipher, input: InputStream): ByteArray = try {
        val early = ByteArrayOutputStream()
        val buf = ByteArray(COPY_BUFFER)
        var total = 0L
        var n = input.read(buf)
        while (n >= 0) {
            total += n
            cipher.update(buf, 0, n)?.let(early::write)
            n = input.read(buf)
        }
        archiveCheck(total >= TAG) { tr("Archiv je zkrácený nebo poškozený", "The archive is cut short or damaged") }
        val tail = cipher.doFinal()
        if (early.size() == 0) tail else early.also { it.write(tail) }.toByteArray()
    } catch (e: OutOfMemoryError) {
        throw BackupException(tr("Záloha ve starém formátu je pro paměť tohoto zařízení příliš velká", "The backup in the old format is too large for this device's memory"), e)
    }

    internal fun checkIterations(iterations: Int) =
        archiveCheck(iterations in MIN_ITERATIONS..MAX_ITERATIONS) { tr("Neplatné parametry odvození klíče", "Invalid key derivation parameters") }

    /** Zákaz cest ven z cílové složky (path traversal) a prázdných názvů; platí pro obě verze formátu. */
    internal fun checkEntryName(name: String) =
        archiveCheck(name.isNotEmpty() && !name.startsWith("/") && ".." !in name.split('/', '\\')) { tr("Nebezpečný název položky", "Unsafe item name") }

    private fun header(salt: ByteArray, iterations: Int): ByteArray = ByteArrayOutputStream().also {
        it.write(MAGIC); it.write(VERSION); it.write(salt); DataOutputStream(it).writeInt(iterations)
    }.toByteArray()

    internal fun deriveKey(pass: CharArray, salt: ByteArray, iterations: Int): SecretKeySpec {
        val spec = PBEKeySpec(pass, salt, iterations, KEY_BITS)
        try {
            return SecretKeySpec(SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded, "AES")
        } finally { spec.clearPassword() }
    }

    private fun payload(entries: Map<String, ByteArray>): ByteArray {
        val bos = ByteArrayOutputStream()
        DataOutputStream(bos).use { out ->
            out.writeInt(entries.size)
            for ((name, data) in entries.toSortedMap()) {
                out.writeUTF(name); out.writeInt(data.size)
                out.write(MessageDigest.getInstance(SHA_256).digest(data)); out.write(data)
            }
        }
        return bos.toByteArray()
    }

    /** Projde položky otevřeného payloadu verze 1 bez kopírování dat: [onEntry] dostane název a výřez pole [plain]. */
    internal fun forEachEntry(plain: ByteArray, onEntry: (name: String, offset: Int, length: Int) -> Unit): Int = try {
        val inp = DataInputStream(ByteArrayInputStream(plain))
        val n = inp.readInt()
        archiveCheck(n in 0..MAX_ENTRIES) { tr("Neplatný počet položek", "Invalid number of items") }
        var total = 0L
        val seen = HashSet<String>()
        val sha = MessageDigest.getInstance(SHA_256)
        repeat(n) {
            val name = inp.readUTF()
            checkEntryName(name)
            val len = inp.readInt()
            total += len
            archiveCheck(len >= 0 && total <= MAX_TOTAL_BYTES && len <= inp.available() - SHA256_BYTES) { tr("Neplatná velikost položky", "Invalid item size") }
            val sum = ByteArray(SHA256_BYTES).also(inp::readFully)
            val offset = plain.size - inp.available()
            sha.reset()
            sha.update(plain, offset, len)
            archiveCheck(MessageDigest.isEqual(sum, sha.digest())) { tr("Kontrolní součet nesedí: $name", "The checksum does not match: $name") }
            archiveCheck(seen.add(name)) { tr("Duplicitní položka: $name", "Duplicate item: $name") }
            inp.skipBytes(len)
            onEntry(name, offset, len)
        }
        archiveCheck(inp.available() == 0) { tr("Nadbytečná data za koncem archivu", "Extra data after the end of the archive") }
        n
    } catch (e: EOFException) {
        throw BackupException(tr("Archiv je zkrácený", "The archive is cut short"), e)
    }
}
