package app.pulse4.android.security

import java.io.File
import java.nio.file.Files
import java.security.ProviderException
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Ochrany před mazáním kvůli dočasnému selhání Android Keystore (revize dávky 2, ztráta hlavního klíče):
 * - `null` z Keystore není důkaz ztráty klíče ([MasterKeyGuard]);
 * - selhání Keystore se musí zopakovat i po restartu telefonu ([RecoveryLedger], [RecoveryPolicy]);
 * - těsně před mazáním se selhání ověří znovu ([KeyVault.checkBeforeReset]).
 */
class RecoveryWipeGuardTest {
    private val tempDirs = mutableListOf<File>()

    @AfterTest
    fun tearDown() {
        SecretRecoveryState.clear()
        tempDirs.forEach { it.deleteRecursively() }
    }

    private fun newTempDir(): File = Files.createTempDirectory("pulse4-wipe-guard-").toFile().also { tempDirs += it }

    /** Model Android Keystore: klíče podle aliasu; výpadek služby vrací `null` (Android 9 až 11) a zkouška selže. */
    private class FakeKeystore : KeystoreAccess<String> {
        val keys = HashMap<String, String>()
        var outage = false

        /** Výpadek skončí po tolika dalších čteních klíče. */
        var outageEndsAfterFinds: Int? = null
        var probes = 0
        var created = 0

        override fun find(alias: String): String? {
            outageEndsAfterFinds?.let { left ->
                if (left <= 0) outage = false.also { outageEndsAfterFinds = null } else outageEndsAfterFinds = left - 1
            }
            return if (outage) null else keys[alias]
        }

        override fun create(alias: String): String {
            if (outage) throw ProviderException("Keystore not available")
            created++
            return "key-$created".also { keys[alias] = it }
        }

        override fun probe(alias: String) {
            probes++
            if (outage) throw ProviderException("Keystore not available")
        }
    }

    private class Guarded(val keystore: FakeKeystore = FakeKeystore(), var sealedFiles: Boolean = true) {
        var nowMs = 0L
        val guard = MasterKeyGuard(keystore, ALIAS, PROBE, { sealedFiles }, { nowMs })
    }

    @Test
    fun `a keystore outage that hides the master key is an unavailable keystore, never a lost key`() {
        val g = Guarded()
        g.keystore.keys[ALIAS] = "master"
        g.keystore.outage = true

        val error = assertFailsWith<KeystoreUnavailableException> { g.guard.key() }

        // Přechodná chyba: obrazovka nabídne jen „Zkusit znovu“ a nic se nehlásí jako ztracený hlavní klíč.
        assertEquals(KeystoreFailureKind.TRANSIENT, classifyKeystoreFailure(error) { null })
        assertFalse(g.guard.provablyLost())
        assertEquals(0, g.keystore.created, "no new key is created over existing sealed files")
        // Výpadek skončil: klíč je zpátky.
        g.keystore.outage = false
        g.nowMs += 60_000
        assertEquals("master", g.guard.key())
    }

    @Test
    fun `an outage that ends while the keystore is being probed returns the key`() {
        val g = Guarded()
        g.keystore.keys[ALIAS] = "master"
        g.keystore.outage = true
        g.keystore.outageEndsAfterFinds = 1

        assertEquals("master", g.guard.key())
        assertEquals(1, g.keystore.probes)
    }

    @Test
    fun `the master key is lost only when the keystore works and has no such key`() {
        val g = Guarded()

        assertFailsWith<MasterKeyMissingException> { g.guard.key() }
        assertTrue(g.guard.provablyLost())
        assertEquals(0, g.keystore.created)

        // Bez zapečetěných souborů není co ztratit: vznikne nový klíč.
        g.sealedFiles = false
        assertEquals("key-1", g.guard.key())
        assertFalse(g.guard.provablyLost(), "the key exists now")
    }

    @Test
    fun `a lost key does not create a probe key for every read but the check before deleting is always fresh`() {
        val g = Guarded()

        repeat(10) { assertFailsWith<MasterKeyMissingException> { g.guard.key() } }
        assertEquals(1, g.keystore.probes)

        // Těsně před mazáním se nevěří paměti: klíč se mezitím vrátil.
        g.keystore.keys[ALIAS] = "master"
        assertFalse(g.guard.provablyLost())
        assertEquals(2, g.keystore.probes)
        assertEquals("master", g.guard.key())
    }

    @Test
    fun `boot marks tell a phone restart from an app restart`() {
        assertEquals(DeviceBoot.Relation.SAME, DeviceBoot.relation("c:41", "c:41"))
        assertEquals(DeviceBoot.Relation.DIFFERENT, DeviceBoot.relation("c:41", "c:42"))
        // Odhad času startu: v jednom startu se liší jen o seřízení hodin.
        assertEquals(DeviceBoot.Relation.SAME, DeviceBoot.relation("t:1700000000000", "t:1700000004000"))
        assertEquals(DeviceBoot.Relation.DIFFERENT, DeviceBoot.relation("t:1700000000000", "t:1700000120000"))
        // Co nejde porovnat, restart neprokazuje.
        assertEquals(DeviceBoot.Relation.UNKNOWN, DeviceBoot.relation("", "c:42"))
        assertEquals(DeviceBoot.Relation.UNKNOWN, DeviceBoot.relation("c:42", "t:1700000000000"))
        assertEquals(DeviceBoot.Relation.UNKNOWN, DeviceBoot.relation("garbage", "c:1"))

        assertEquals("c:7", DeviceBoot.id(bootCount = { 7 }, bootWallClockMs = { 123L }))
        assertEquals("t:123", DeviceBoot.id(bootCount = { error("no BOOT_COUNT on this device") }, bootWallClockMs = { 123L }))
    }

    @Test
    fun `the ledger counts phone restarts apart from process starts and survives the older file format`() {
        val file = File(newTempDir(), RecoveryLedger.FILE_NAME)
        var token = "p1"
        var boot = "c:10"
        fun ledger() = RecoveryLedger(file, { token }, { boot })

        assertEquals(FailureCount(1, 1), ledger().recordFailure("MASTER_KEY_LOST"))
        token = "p2"
        assertEquals(FailureCount(2, 1), ledger().recordFailure("MASTER_KEY_LOST"), "an app restart is not a phone restart")
        token = "p3"
        boot = "c:11"
        assertEquals(FailureCount(3, 2), ledger().recordFailure("MASTER_KEY_LOST"))
        assertEquals(FailureCount(3, 2), ledger().failures("MASTER_KEY_LOST"))
        token = "p4"
        assertEquals(FailureCount(4, 2), ledger().recordFailure("MASTER_KEY_LOST"), "the same boot again")

        // Soubor starší verze (bez značky zařízení): restart se nepřičte, dokud ho značky neprokážou.
        file.writeText("DB_KEY;2;old-token")
        token = "p5"
        assertEquals(FailureCount(3, 1), ledger().recordFailure("DB_KEY"))
        token = "p6"
        boot = "c:12"
        assertEquals(FailureCount(4, 2), ledger().recordFailure("DB_KEY"))
    }

    @Test
    fun `keystore failures need a phone restart before anything may be deleted and an unreadable database does not`() {
        fun issue(kind: CriticalSecretKind, recoverable: Boolean, starts: Int, boots: Int) =
            CorruptedSecretIssue(kind, "x", "E", recoverable = recoverable, failedStarts = starts, failedBoots = boots)

        for (kind in listOf(CriticalSecretKind.MASTER_KEY_LOST, CriticalSecretKind.DB_KEY, CriticalSecretKind.RETICULUM_IDENTITY)) {
            val sameBoot = issue(kind, recoverable = false, starts = 50, boots = 1)
            assertFalse(RecoveryPolicy.destructiveAllowed(sameBoot), "$kind: 50 app starts in one boot")
            assertTrue(RecoveryPolicy.waitingForReboot(sameBoot))
            val afterReboot = issue(kind, recoverable = false, starts = 2, boots = 2)
            assertTrue(RecoveryPolicy.destructiveAllowed(afterReboot))
            assertFalse(RecoveryPolicy.waitingForReboot(afterReboot))
            assertFalse(RecoveryPolicy.destructiveAllowed(issue(kind, recoverable = true, starts = 2, boots = 2)), "transient needs three starts")
        }
        assertFalse(RecoveryPolicy.waitingForReboot(issue(CriticalSecretKind.DB_KEY, recoverable = false, starts = 1, boots = 1)))
        assertTrue(RecoveryPolicy.destructiveAllowed(issue(CriticalSecretKind.DB_UNREADABLE, recoverable = true, starts = 3, boots = 1)))
    }

    /** Zapečetěný blok nese značku; cizí bajty se neověří. [outage] = úložiště klíčů neodpovídá vůbec. */
    private class TaggingSealer : SecretSealer {
        var outage = false
        override fun seal(plain: ByteArray): ByteArray {
            if (outage) throw ProviderException("Keystore not available")
            return ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        }

        override fun open(sealed: ByteArray): ByteArray {
            if (outage) throw ProviderException("Keystore not available")
            if (sealed.size <= 28 || sealed.takeLast(16).any { it != 2.toByte() }) throw AEADBadTagException("mac check failed")
            return sealed.copyOfRange(12, sealed.size - 16)
        }

        override fun hasMasterKey(): Boolean = !outage
    }

    private class MapStore : OperationalStateStore {
        private val data = HashMap<String, String>()
        override fun getString(key: String): String? = data[key]
        override fun putString(key: String, value: String) { data[key] = value }
        override fun delete(key: String) { data.remove(key) }
    }

    private class Damaged(dir: File) {
        val sealer = TaggingSealer()
        val dbFile = File(dir, "pulse4.db")
        val dbKey = File(dir, KeyVault.DB_KEY_NAME)
        val vault = KeyVault(dir, { dbFile }, sealer).also { it.transientRetryDelayMs = 0 }
        val secrets = SecretStore(dir, vault, MapStore())
        private val goodKey: ByteArray

        init {
            vault.databasePassphrase()
            goodKey = dbKey.readBytes()
            dbFile.writeText("encrypted-db")
            dbKey.writeBytes(ByteArray(64) { 7 })
        }

        /** Selhání klíče databáze v novém startu procesu; [reboot] = po restartu telefonu. */
        fun failInNewStart(reboot: Boolean): CorruptedSecretIssue {
            if (reboot) ProcessStart.rebootForTest() else ProcessStart.renewForTest()
            SecretRecoveryState.clear()
            assertFailsWith<RuntimeException> { vault.databasePassphrase() }
            return assertNotNull(vault.recoveryIssue.value)
        }

        fun repair() = dbKey.writeBytes(goodKey)
    }

    @Test
    fun `a damaged database key is not deleted after app restarts alone`() {
        val d = Damaged(newTempDir())
        var issue = d.failInNewStart(reboot = true)
        repeat(6) { issue = d.failInNewStart(reboot = false) }

        assertEquals(ResetCheck.NOT_REPEATED, d.vault.checkBeforeReset(issue))
        assertFalse(d.vault.resetCorruptedForRecovery(d.secrets, issue))
        assertTrue(d.dbFile.exists() && d.dbKey.exists())

        issue = d.failInNewStart(reboot = true)
        assertEquals(ResetCheck.PROCEED, d.vault.checkBeforeReset(issue))
        assertTrue(d.vault.resetCorruptedForRecovery(d.secrets, issue))
        assertFalse(d.dbFile.exists() || d.dbKey.exists())
    }

    @Test
    fun `nothing is deleted when the failed file can be read again at the moment of the action`() {
        val d = Damaged(newTempDir())
        d.failInNewStart(reboot = true)
        val issue = d.failInNewStart(reboot = true)
        assertTrue(RecoveryPolicy.destructiveAllowed(issue), "setup: the screen offers the new database")

        // Verdikt na obrazovce je starý; soubor jde teď přečíst.
        d.repair()

        assertEquals(ResetCheck.RECOVERED, d.vault.checkBeforeReset(issue))
        assertFalse(d.vault.resetCorruptedForRecovery(d.secrets, issue))
        assertTrue(d.dbFile.exists() && d.dbKey.exists())
    }

    @Test
    fun `nothing is deleted while the keystore does not respond because no replacement could be created`() {
        val d = Damaged(newTempDir())
        d.failInNewStart(reboot = true)
        val issue = d.failInNewStart(reboot = true)

        d.sealer.outage = true

        assertEquals(ResetCheck.KEYSTORE_UNAVAILABLE, d.vault.checkBeforeReset(issue))
        assertFalse(d.vault.resetCorruptedForRecovery(d.secrets, issue))
        assertTrue(d.dbFile.exists() && d.dbKey.exists())
    }

    @Test
    fun `plain state tied to the lost key names the garmin ledger files of the app`() {
        val dir = newTempDir()
        val names = lostKeyLeftovers(dir, dir).map { it.relativeTo(dir).path }
        assertTrue("garmin-ble/synced.txt" in names && "garmin-ble/usb-synced.txt" in names)
        assertTrue("rns_peer_ratchets.json" in names && "rns_deposit_cache" in names)
        // Bez složky filesDir (testy) zůstává aspoň evidence z hodinek.
        assertEquals(2, lostKeyLeftovers(dir, null).size)
    }

    private companion object {
        const val ALIAS = "pulse4.master.v1"
        const val PROBE = "pulse4.probe.v1"
    }
}
