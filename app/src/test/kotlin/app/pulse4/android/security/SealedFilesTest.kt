package app.pulse4.android.security

import java.io.File
import java.nio.file.Files
import java.security.GeneralSecurityException
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** G-V04: velké soubory šifruje klíč v paměti; Keystore se použije jednou za běh procesu, ne pro každý soubor. */
class SealedFilesTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        SecretRecoveryState.clear()
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File = Files.createTempDirectory("pulse4-files-").toFile().also { tempDirs += it }

    /** Zapečetění jako v Keystore; počítá operace a bajty, které jím prošly. */
    private class CountingSealer(private val ivPrefix: ByteArray = ByteArray(0)) : SecretSealer {
        var operations = 0
        var bytes = 0L
        var openError: (() -> Throwable)? = null

        override fun seal(plain: ByteArray): ByteArray {
            operations++
            bytes += plain.size
            return ivPrefix + ByteArray(12 - ivPrefix.size) { 1 } + plain + ByteArray(16) { 2 }
        }

        override fun open(sealed: ByteArray): ByteArray {
            operations++
            bytes += sealed.size
            openError?.let { throw it() }
            if (sealed.size < 28 || (sealed.size - 16 until sealed.size).any { sealed[it] != 2.toByte() }) throw AEADBadTagException("mac check failed")
            return sealed.copyOfRange(12, sealed.size - 16)
        }

        override fun hasMasterKey(): Boolean = true
    }

    private fun vault(dir: File, sealer: SecretSealer) = KeyVault(dir, { null }, sealer).also { it.transientRetryDelayMs = 0 }

    private fun fit(size: Int, seed: Int = 0) = ByteArray(size) { ((it * 31 + seed) % 251).toByte() }

    @Test
    fun `many large files cost one Keystore operation per process and never pass through the Keystore key`() {
        val dir = newTempDir()
        val sealer = CountingSealer()
        val files = SealedFiles(dir, vault(dir, sealer))
        val originals = (0 until 20).map { fit(256 * 1024, it) }
        val sealed = originals.map { files.seal(it) }
        assertEquals(1, sealer.operations, "only the file key is sealed by the Keystore key")
        assertEquals(32L, sealer.bytes)

        // Nový proces: klíč souborů se rozbalí jednou, soubory se pak čtou bez Keystore.
        val nextProcess = SealedFiles(dir, vault(dir, sealer))
        sealer.operations = 0
        sealed.forEachIndexed { i, blob -> assertContentEquals(originals[i], nextProcess.open(blob)) }
        assertEquals(1, sealer.operations)
    }

    @Test
    fun `sealed file hides its content and every file gets its own nonce`() {
        val dir = newTempDir()
        val files = SealedFiles(dir, vault(dir, CountingSealer()))
        val plain = "latitude 1.25 longitude 2.5 heart rate 151".toByteArray()
        val a = files.seal(plain)
        val b = files.seal(plain)
        assertFalse(String(a, Charsets.ISO_8859_1).contains("latitude"))
        assertFalse(a.contentEquals(b))
        assertEquals(4 + 12 + plain.size + 16, a.size)
    }

    @Test
    fun `files sealed the old way directly by the Keystore key are still readable`() {
        val dir = newTempDir()
        val vault = vault(dir, CountingSealer())
        val files = SealedFiles(dir, vault)
        val plain = fit(4096)
        val legacy = vault.seal(plain)
        assertContentEquals(plain, files.open(legacy), "before any file key exists")
        files.seal(fit(16))
        assertContentEquals(plain, files.open(legacy), "and next to new files")
    }

    @Test
    fun `old file whose random nonce starts like the new header is still read the old way`() {
        val dir = newTempDir()
        val vault = vault(dir, CountingSealer(ivPrefix = "P4F1".toByteArray()))
        val files = SealedFiles(dir, vault)
        val plain = fit(4096)
        val legacy = vault.seal(plain)
        assertContentEquals(plain, files.open(legacy))
        files.seal(fit(16))
        assertContentEquals(plain, files.open(legacy))
    }

    @Test
    fun `changed or truncated file is refused`() {
        val dir = newTempDir()
        val files = SealedFiles(dir, vault(dir, CountingSealer()))
        val sealed = files.seal(fit(4096))
        val flipped = sealed.copyOf().also { it[40] = (it[40] + 1).toByte() }
        assertFailsWith<GeneralSecurityException> { files.open(flipped) }
        assertFailsWith<GeneralSecurityException> { files.open(sealed.copyOf(sealed.size - 1)) }
        // Hlavička je součástí ověření: jiná verze formátu se nepřečte jako tato.
        val otherHeader = sealed.copyOf().also { it[3] = '2'.code.toByte() }
        assertFailsWith<GeneralSecurityException> { files.open(otherHeader) }
    }

    @Test
    fun `when the file key cannot be read the file is sealed the old way and the key file is left alone`() {
        val dir = newTempDir()
        val sealer = CountingSealer()
        SealedFiles(dir, vault(dir, sealer)).seal(fit(16))
        val keyFile = File(dir, SealedFiles.KEY_NAME).readBytes()

        // Nový proces, Keystore při čtení klíče souborů neodpovídá.
        val vault = vault(dir, sealer)
        val files = SealedFiles(dir, vault)
        sealer.openError = { ProviderException("Keystore backend busy") }
        val plain = fit(2048)
        val sealed = files.seal(plain)
        sealer.openError = null
        assertContentEquals(plain, vault.open(sealed), "written in the old format, readable without the file key")
        assertContentEquals(plain, files.open(sealed))
        assertTrue(keyFile.contentEquals(File(dir, SealedFiles.KEY_NAME).readBytes()), "the key of earlier files is never replaced")
        // Selhání klíče souborů není důvod pro obrazovku obnovy.
        assertEquals(null, SecretRecoveryState.issue.value)
    }
}
