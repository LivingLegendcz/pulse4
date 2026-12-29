package app.pulse4.android.security

import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.runCatchingLogged
import app.pulse4.domain.tr
import java.io.File
import java.io.FileOutputStream
import java.security.GeneralSecurityException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Šifrování velkých souborů na disku (originály FIT, záznamy BLE) obálkou (G-V04): data šifruje náhodný 256bitový
 * klíč v paměti procesu a jen tento klíč je zapečetěn klíčem v Keystore (`files.key`, mimo zálohy), stejně jako
 * heslo databáze. Dřív šel každý soubor celý přes klíč v Keystore; na telefonech se StrongBoxem to stojí řádově
 * 15 s na 1 MiB, protože zabezpečený čip je stavěný na balení klíčů, ne na objemná data.
 *
 * Formát: `"P4F1"` + 12 B IV + AES-256-GCM (značka 128 b, hlavička jako AAD). Soubory zapečetěné po staru (přímo
 * klíčem v Keystore, bez hlavičky) se čtou dál; při příštím zápisu se uloží už v novém formátu.
 */
class SealedFiles internal constructor(private val noBackupDir: File, private val vault: KeyVault) {
    private val random = SecureRandom()

    @Volatile
    private var cachedKey: ByteArray? = null

    fun seal(plain: ByteArray): ByteArray {
        // Bez klíče souborů (Keystore zrovna neodpovídá, files.key je poškozený) se zapečetí po staru: pomalu, ale čitelně.
        val key = runCatchingLogged(TAG, "load file key") { fileKey(create = true) }.getOrNull() ?: return vault.seal(plain)
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        return MAGIC + iv + cipher(Cipher.ENCRYPT_MODE, key, iv).doFinal(plain)
    }

    fun open(sealed: ByteArray): ByteArray {
        val enveloped = sealed.size >= MAGIC.size + IV_BYTES + TAG_BYTES && MAGIC.indices.all { sealed[it] == MAGIC[it] }
        // Bez files.key nemohl soubor s hlavičkou vzniknout: je to starý soubor, jehož IV jen začíná stejně.
        val key = if (enveloped) fileKey(create = false) else null
        return if (key == null) vault.open(sealed) else openEnvelope(sealed, key)
    }

    private fun openEnvelope(sealed: ByteArray, key: ByteArray): ByteArray = try {
        val iv = sealed.copyOfRange(MAGIC.size, MAGIC.size + IV_BYTES)
        cipher(Cipher.DECRYPT_MODE, key, iv).doFinal(sealed, MAGIC.size + IV_BYTES, sealed.size - MAGIC.size - IV_BYTES)
    } catch (e: GeneralSecurityException) {
        // Totéž s existujícím files.key (pravděpodobnost 2^-32): zkusí se starý formát, jinak platí původní chyba.
        runCatchingCancellable { vault.open(sealed) }.getOrElse { throw e }
    }

    private fun cipher(mode: Int, key: ByteArray, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(TAG_BYTES * Byte.SIZE_BITS, iv))
            updateAAD(MAGIC)
        }

    /** Klíč souborů; jedna operace Keystore za běh procesu. `null` jen při [create] = `false`, když soubor chybí. */
    @Synchronized
    private fun fileKey(create: Boolean): ByteArray? {
        cachedKey?.let { return it }
        val f = File(noBackupDir, KEY_NAME)
        val key = when {
            f.exists() -> vault.open(f.readBytes()).also { check(it.size == KEY_BYTES) { tr("Neplatná délka $KEY_NAME", "Invalid length $KEY_NAME") } }
            create -> ByteArray(KEY_BYTES).also(random::nextBytes).also { store(f, it) }
            else -> null
        }
        if (key != null) cachedKey = key
        return key
    }

    private fun store(f: File, key: ByteArray) {
        val tmp = File(noBackupDir, "$KEY_NAME.tmp")
        FileOutputStream(tmp).use {
            it.write(vault.seal(key))
            it.flush()
            it.fd.sync()
        }
        check(tmp.renameTo(f)) { tr("Atomický zápis $KEY_NAME selhal", "Atomic write of $KEY_NAME failed") }
        PLog.i(TAG) { "Vytvořen klíč souborů" }
    }

    companion object {
        const val KEY_NAME = "files.key"
        private const val TAG = "SealedFiles"
        private const val KEY_BYTES = 32
        private const val IV_BYTES = 12
        private const val TAG_BYTES = 16
        private val MAGIC = byteArrayOf('P'.code.toByte(), '4'.code.toByte(), 'F'.code.toByte(), '1'.code.toByte())
    }
}
