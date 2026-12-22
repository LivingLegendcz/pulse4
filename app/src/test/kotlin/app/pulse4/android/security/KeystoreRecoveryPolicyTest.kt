package app.pulse4.android.security

import app.pulse4.android.ui.resolveRecoveryActions
import java.io.File
import java.nio.file.Files
import java.security.InvalidKeyException
import java.security.ProviderException
import java.security.UnrecoverableKeyException
import javax.crypto.AEADBadTagException
import javax.crypto.IllegalBlockSizeException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * G-05, G-06, G-11: jedno selhání Keystore není důkaz poškození. Přechodné tvary chyb Keystore2 se zkoušejí znovu,
 * „Zkusit znovu“ je k dispozici vždy a mazat se smí až po opakování v dalších startech procesu.
 */
class KeystoreRecoveryPolicyTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        SecretRecoveryState.clear()
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File = Files.createTempDirectory("pulse4-recovery-").toFile().also { tempDirs += it }

    /** Zástupce za `android.security.KeyStoreException` (skryté konstruktory); co o něm říká platforma, dodá čtečka. */
    private class PlatformKeystoreError(message: String, val verdict: PlatformKeystoreVerdict) : Exception(message)

    private val platform = PlatformKeystoreReader { (it as? PlatformKeystoreError)?.verdict }
    private val busy = PlatformKeystoreVerdict(transient = true, keyUnusable = false)
    private val keyGone = PlatformKeystoreVerdict(transient = false, keyUnusable = true)

    private class CountingSealer : SecretSealer {
        var opens = 0
        var failures = ArrayDeque<Throwable>()
        var always: (() -> Throwable)? = null

        /** Chyba jen pro konkrétní zapečetěný blok (poškozený nebo nečitelný soubor při fungujícím klíči). */
        var failFor: ((ByteArray) -> Throwable?)? = null
        override fun seal(plain: ByteArray): ByteArray = ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        override fun open(sealed: ByteArray): ByteArray {
            opens++
            (always?.invoke() ?: failFor?.invoke(sealed) ?: failures.removeFirstOrNull())?.let { throw it }
            return sealed.copyOfRange(12, sealed.size - 16)
        }
        override fun hasMasterKey(): Boolean = true
    }

    private class MapOperationalStore : OperationalStateStore {
        private val data = LinkedHashMap<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun delete(key: String) { data.remove(key) }
    }

    private fun vault(dir: File, sealer: SecretSealer, dbFile: File? = null) =
        KeyVault(dir, { dbFile }, sealer).also { it.transientRetryDelayMs = 0 }

    @Test
    fun `transient Keystore2 errors wrapped by cipher init doFinal and getKey are retried and not called damage`() {
        val shapes = listOf(
            InvalidKeyException("Keystore operation failed", PlatformKeystoreError("BACKEND_BUSY", busy)),
            IllegalBlockSizeException().initCause(PlatformKeystoreError("KEY_OPERATION_EXPIRED", busy)),
            UnrecoverableKeyException("Failed to obtain information about key").initCause(PlatformKeystoreError("SYSTEM_ERROR", busy)),
        )
        shapes.forEach { assertEquals(KeystoreFailureKind.TRANSIENT, classifyKeystoreFailure(it, platform), it.toString()) }
    }

    @Test
    fun `the same wrapped shapes without any platform description still offer a retry first`() {
        class Hidden(message: String) : Exception(message)
        val shapes = listOf(
            InvalidKeyException("Keystore operation failed", Hidden("user not authenticated")),
            IllegalBlockSizeException().initCause(Hidden("operation was pruned")),
            UnrecoverableKeyException("Failed to obtain information about key").initCause(Hidden("cannot connect to Keystore daemon")),
            ProviderException("Keystore backend has too many operations slots in use"),
            InvalidKeyException("Keystore operation failed", ProviderException("Failed to communicate with keystore service")),
        )
        shapes.forEach { e ->
            assertTrue(isRecoverableKeystoreFailure(e), e.toString())
            val issue = CorruptedSecretIssue(CriticalSecretKind.RETICULUM_IDENTITY, SecretStore.RETICULUM_IDENTITY, "x", recoverable = true)
            assertTrue(resolveRecoveryActions(issue).showRetryOnly)
        }
    }

    @Test
    fun `a failed tag an unusable key and a truncated file are damage but a transient platform verdict wins`() {
        assertEquals(KeystoreFailureKind.DAMAGED, classifyKeystoreFailure(AEADBadTagException("mac check failed"), platform))
        assertEquals(KeystoreFailureKind.DAMAGED, classifyKeystoreFailure(RuntimeException(AEADBadTagException("mac")), platform))
        assertEquals(KeystoreFailureKind.DAMAGED, classifyKeystoreFailure(MasterKeyMissingException("gone"), platform))
        assertEquals(KeystoreFailureKind.DAMAGED, classifyKeystoreFailure(DamagedSealedBlobException("short"), platform))
        assertEquals(
            KeystoreFailureKind.DAMAGED,
            classifyKeystoreFailure(InvalidKeyException("Keystore operation failed", PlatformKeystoreError("KEY_CORRUPTED", keyGone)), platform),
        )
        // Keystore2 hlásí zaneprázdněný hardware i přes obecnou chybu ověření: co platforma označí za přechodné, je přechodné.
        val wrapped = AEADBadTagException("tag").apply { initCause(PlatformKeystoreError("BACKEND_BUSY", busy)) }
        assertEquals(KeystoreFailureKind.TRANSIENT, classifyKeystoreFailure(wrapped, platform))
    }

    @Test
    fun `a cause chain that loops ends instead of hanging`() {
        val a = RuntimeException("a")
        val b = RuntimeException("b", a)
        a.initCause(b)
        assertEquals(KeystoreFailureKind.TRANSIENT, classifyKeystoreFailure(a, platform))
    }

    @Test
    fun `one transient failure is retried silently and never reaches the recovery screen`() {
        val dir = newTempDir()
        val sealer = CountingSealer()
        val vault = vault(dir, sealer)
        val pass = vault.databasePassphrase()
        sealer.opens = 0
        sealer.failures.add(ProviderException("Keystore backend busy"))
        assertEquals(pass.toList(), vault.databasePassphrase().toList())
        assertEquals(2, sealer.opens)
        assertNull(vault.recoveryIssue.value)
    }

    @Test
    fun `explicit damage is not retried and is reported at once`() {
        val dir = newTempDir()
        val sealer = CountingSealer()
        val vault = vault(dir, sealer)
        vault.databasePassphrase()
        sealer.opens = 0
        sealer.failures.add(AEADBadTagException("mac check failed"))
        assertFailsWith<CorruptedSecretException> { vault.databasePassphrase() }
        assertEquals(1, sealer.opens)
        assertEquals(false, vault.recoveryIssue.value?.recoverable)
    }

    @Test
    fun `retry is always offered and destructive options need the failure to repeat in later process starts`() {
        fun issue(kind: CriticalSecretKind, recoverable: Boolean, starts: Int, boots: Int = RecoveryPolicy.KEYSTORE_BOOTS) =
            CorruptedSecretIssue(kind, "x", "E", recoverable = recoverable, failedStarts = starts, failedBoots = boots)
        // Výslovné poškození: dva starty. Přechodné nebo nezařaditelné (i nečitelná databáze): tři starty.
        assertTrue(resolveRecoveryActions(issue(CriticalSecretKind.DB_KEY, false, 1)).showRetryOnly)
        assertFalse(resolveRecoveryActions(issue(CriticalSecretKind.DB_KEY, false, 2)).showRetryOnly)
        assertTrue(resolveRecoveryActions(issue(CriticalSecretKind.DB_KEY, true, 2)).showRetryOnly)
        assertFalse(resolveRecoveryActions(issue(CriticalSecretKind.DB_KEY, true, 3)).showRetryOnly)
        assertTrue(resolveRecoveryActions(issue(CriticalSecretKind.DB_UNREADABLE, true, 2)).showRetryOnly)
        val unreadable = resolveRecoveryActions(issue(CriticalSecretKind.DB_UNREADABLE, true, 3, boots = 1))
        assertTrue(unreadable.allowBackupRestore && unreadable.allowDatabaseReset && !unreadable.allowIdentityReset)
    }

    @Test
    fun `identity failure never offers a backup restore because the backup holds no identity`() {
        (1..5).forEach { starts ->
            listOf(true, false).forEach { recoverable ->
                val issue = CorruptedSecretIssue(
                    CriticalSecretKind.RETICULUM_IDENTITY, SecretStore.RETICULUM_IDENTITY, "E", recoverable = recoverable, failedStarts = starts,
                )
                val actions = resolveRecoveryActions(issue)
                assertFalse(actions.allowBackupRestore, "starts=$starts recoverable=$recoverable")
                assertFalse(actions.allowDatabaseReset)
            }
        }
        val escalated = CorruptedSecretIssue(
            CriticalSecretKind.RETICULUM_IDENTITY, SecretStore.RETICULUM_IDENTITY, "E", failedStarts = 2, failedBoots = RecoveryPolicy.KEYSTORE_BOOTS,
        )
        assertTrue(resolveRecoveryActions(escalated).allowIdentityReset)
    }

    @Test
    fun `ledger counts distinct process starts survives a restart and is cleared by a healthy start`() {
        val file = File(newTempDir(), RecoveryLedger.FILE_NAME)
        var token = "start-1"
        val ledger = RecoveryLedger(file, token = { token })
        assertEquals(1, ledger.recordFailure("DB_KEY").starts)
        assertEquals(1, ledger.recordFailure("DB_KEY").starts, "the same process start counts once")
        token = "start-2"
        // Nový proces čte soubor znovu.
        val afterRestart = RecoveryLedger(file, token = { token })
        assertEquals(1, afterRestart.failedStarts("DB_KEY"))
        assertEquals(2, afterRestart.recordFailure("DB_KEY").starts)
        assertEquals(1, afterRestart.recordFailure("RETICULUM_IDENTITY").starts, "each kind is counted on its own")
        assertEquals(2, RecoveryLedger(file, token = { "start-3" }).failedStarts("DB_KEY"))
        afterRestart.clear()
        assertEquals(0, RecoveryLedger(file, token = { "start-3" }).failedStarts("DB_KEY"))
    }

    @Test
    fun `ledger ignores a damaged file and keeps counting when it cannot be written`() {
        val dir = newTempDir()
        val file = File(dir, RecoveryLedger.FILE_NAME).apply {
            printWriter().use { out -> listOf("garbage", "DB_KEY;x;y", ";;", "DB_KEY;2;old").forEach(out::println) }
        }
        assertEquals(2, RecoveryLedger(file, token = { "new" }).failedStarts("DB_KEY"))
        var token = "a"
        val unwritable = RecoveryLedger(File(File(dir, "missing-folder"), RecoveryLedger.FILE_NAME), token = { token })
        assertEquals(1, unwritable.recordFailure("DB_KEY").starts)
        token = "b"
        assertEquals(2, unwritable.recordFailure("DB_KEY").starts)
    }

    @Test
    fun `a transient failure that lasts three process starts and a phone restart allows a new database and keeps the identity`() {
        val dir = newTempDir()
        val dbFile = File(dir, "pulse4.db")
        val sealer = CountingSealer()
        val vault = vault(dir, sealer, dbFile)
        val secrets = SecretStore(dir, vault, MapOperationalStore())
        vault.databasePassphrase()
        dbFile.writeText("encrypted-db")
        secrets.putString(SecretStore.RETICULUM_IDENTITY, "identity")
        // Klíč databáze nejde otevřít chybou, kterou neumíme zařadit; hlavní klíč jinak funguje.
        val dbKey = File(dir, KeyVault.DB_KEY_NAME).readBytes()
        sealer.failFor = { blob -> if (blob.contentEquals(dbKey)) ProviderException("busy") else null }

        repeat(RecoveryPolicy.TRANSIENT_STARTS) { start ->
            // Restart telefonu až před posledním startem: do té doby se nesmí nic smazat ani po třech startech procesu.
            if (start + 1 == RecoveryPolicy.TRANSIENT_STARTS) ProcessStart.rebootForTest() else ProcessStart.renewForTest()
            SecretRecoveryState.clear()
            vault.reportCriticalFailure(CriticalSecretKind.DB_KEY, KeyVault.DB_KEY_NAME, ProviderException("busy"), recoverable = true)
            val issue = assertNotNull(vault.recoveryIssue.value)
            assertEquals(start + 1, issue.failedStarts)
            if (start + 1 < RecoveryPolicy.TRANSIENT_STARTS) {
                assertFalse(vault.resetCorruptedForRecovery(secrets, issue))
                assertTrue(dbFile.exists())
            }
        }
        assertTrue(vault.resetCorruptedForRecovery(secrets, vault.recoveryIssue.value))
        assertFalse(dbFile.exists())
        assertFalse(File(dir, KeyVault.DB_KEY_NAME).exists())
        assertEquals("identity", secrets.getString(SecretStore.RETICULUM_IDENTITY))
        assertNull(vault.recoveryIssue.value)
    }

    @Test
    fun `missing db key next to an existing database is reported instead of silently replaced by a new key`() {
        val dir = newTempDir()
        val dbFile = File(dir, "pulse4.db").apply { writeBytes(ByteArray(8 * 1024) { 7 }) }
        val vault = vault(dir, CountingSealer(), dbFile)
        assertFailsWith<CorruptedSecretException> { vault.databasePassphrase() }
        assertFalse(File(dir, KeyVault.DB_KEY_NAME).exists())
        val issue = assertNotNull(vault.recoveryIssue.value)
        assertEquals(CriticalSecretKind.DB_KEY, issue.kind)
        assertFalse(issue.recoverable)
        // I ověření při startu to najde, přestože soubor klíče neexistuje.
        SecretRecoveryState.clear()
        assertNotNull(vault.probeCriticalSecrets(SecretStore(dir, vault, MapOperationalStore())))
    }

    @Test
    fun `a key left without its database after an interrupted reset starts normally`() {
        val dir = newTempDir()
        val dbFile = File(dir, "pulse4.db")
        val vault = vault(dir, CountingSealer(), dbFile)
        val pass = vault.databasePassphrase()
        // Reset maže databázi dřív než klíč: po pádu uprostřed zbude klíč bez databáze.
        assertFalse(dbFile.exists())
        assertNull(vault.probeCriticalSecrets(SecretStore(dir, vault, MapOperationalStore())))
        assertEquals(pass.toList(), vault.databasePassphrase().toList())
    }

    @Test
    fun `probe does not clear an issue reported earlier and retry clears it only after success`() {
        val dir = newTempDir()
        val sealer = CountingSealer()
        val vault = vault(dir, sealer)
        val secrets = SecretStore(dir, vault, MapOperationalStore())
        vault.databasePassphrase()
        sealer.always = { ProviderException("busy") }
        assertFailsWith<TransientKeystoreException> { vault.databasePassphrase() }
        assertNotNull(vault.retryCriticalSecrets(secrets), "still failing: the issue stays")
        sealer.always = null
        assertNull(vault.probeCriticalSecrets(secrets))
        assertNotNull(vault.recoveryIssue.value, "a probe alone does not release the UI")
        assertNull(vault.retryCriticalSecrets(secrets))
        assertNull(vault.recoveryIssue.value)
    }
}
