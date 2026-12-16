package app.pulse4.android.di

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.backup.BackupFixtures
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.security.CriticalSecretKind
import app.pulse4.android.security.KeyVault
import app.pulse4.android.security.MasterKeyMissingException
import app.pulse4.android.security.ProcessStart
import app.pulse4.android.security.RecoveryPolicy
import app.pulse4.android.security.SealedFiles
import app.pulse4.android.security.SecretRecoveryState
import app.pulse4.android.security.SecretSealer
import app.pulse4.android.security.SecretStore
import app.pulse4.android.ui.resolveRecoveryActions
import app.pulse4.android.ui.runActivityStartup
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Base64
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking

/**
 * Ztráta hlavního klíče v Keystore (zbytek „MasterKeyMissingException is a dead end“). Hlavní klíč zmizí, zapečetěné
 * soubory zůstanou: dřív se to hlásilo jako poškozený klíč databáze, „nová databáze“ smazala jen databázi s jejím
 * klíčem a nový klíč databáze se pak nedal zapečetit, protože identita a klíč souborů ztracený klíč pořád „držely“.
 * Obrazovka obnovy pak navždy končila chybou. Teď jde o vlastní druh selhání, po kterém obnova smaže všechno, co
 * ztracený klíč zapečetil, a začne s novým klíčem (nebo doplní data ze zálohy).
 */
class MasterKeyLossRecoveryTest {
    private val tempDirs = mutableListOf<File>()
    private val openDbs = mutableListOf<AppDatabase>()
    private val locators = mutableListOf<ServiceLocator>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        locators.forEach { sl -> runCatching { sl.bridge.info?.let { sl.bridge.stop() } } }
        openDbs.forEach { runCatching { it.close() } }
        SecretRecoveryState.clear()
        tempDirs.forEach { it.deleteRecursively() }
    }

    /**
     * Model Android Keystore pro jeden alias: zapečetěný blok nese generaci klíče. Chybí-li klíč a existují soubory
     * jím zapečetěné, nový klíč nevznikne (stejné pravidlo jako `KeyVault.masterKey()`).
     */
    private class KeystoreModel(private val dir: File) : SecretSealer {
        @Volatile var generation: Int? = null
        private var next = 1

        private fun sealedFilesExist(): Boolean =
            File(dir, KeyVault.DB_KEY_NAME).exists() || File(dir, SealedFiles.KEY_NAME).exists() ||
                File(dir, "secrets").listFiles()?.any { it.isFile && !it.name.endsWith(".tmp") } == true

        @Synchronized
        private fun masterKey(): Int {
            generation?.let { return it }
            if (sealedFilesExist()) throw MasterKeyMissingException("Hlavní klíč v Keystore chybí, ale existují zapečetěné soubory")
            return next++.also { generation = it }
        }

        override fun seal(plain: ByteArray): ByteArray = byteArrayOf(masterKey().toByte()) + ByteArray(11) + plain + ByteArray(16) { 2 }

        override fun open(sealed: ByteArray): ByteArray {
            val key = masterKey()
            if (sealed.size <= 28 || sealed[0] != key.toByte()) throw AEADBadTagException("mac check failed")
            return sealed.copyOfRange(12, sealed.size - 16)
        }

        override fun hasMasterKey(): Boolean = generation != null

        fun loseKey() {
            generation = null
        }
    }

    private inner class Install {
        val dir: File = Files.createTempDirectory("pulse4-masterkey-").toFile().also { tempDirs += it }
        val dbFile = File(dir, "pulse4.db")
        val keystore = KeystoreModel(dir)
        private val prefs = MemoryPrefs()

        private val context: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = dir
            override fun getFilesDir(): File = dir
            override fun getCacheDir(): File = dir
            override fun getDatabasePath(name: String): File = File(dir, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getSystemService(name: String): Any? = null
        }

        fun start(): ServiceLocator {
            ProcessStart.renewForTest()
            SecretRecoveryState.clear()
            openDbs.forEach { runCatching { it.close() } }
            openDbs.clear()
            val sl = ServiceLocator(
                context,
                dbOverride = null,
                sealerOverride = keystore,
                dbOpener = { vault ->
                    vault.databasePassphrase().fill(0)
                    val roomContext = object : ContextWrapper(null) {
                        override fun getApplicationContext() = this
                        override fun getDatabasePath(name: String): File = File(name)
                    }
                    Room.databaseBuilder(roomContext, AppDatabase::class.java, dbFile.absolutePath)
                        .setDriver(TestJdbcSqliteDriver())
                        .allowMainThreadQueries()
                        .build()
                        .also { openDbs += it }
                },
            )
            sl.vault.transientRetryDelayMs = 0
            locators += sl
            return sl
        }

        /** Zdravá instalace: klíč databáze, identita, zapečetěný soubor z hodinek a jedno měření. */
        fun seed() {
            val sl = start()
            sl.secrets.putString(SecretStore.RETICULUM_IDENTITY, Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() }))
            assertTrue(runBlocking { sl.awaitStartupReady() }, "setup: healthy first start")
            sl.db.observations().upsert(listOf(BackupFixtures.obs("seed-1", "WEIGHT", 80.0)))
            File(dir, "fit").apply { mkdirs() }.resolve("abc.fit.enc").writeBytes(sl.sealedFiles.seal(byteArrayOf(1, 2, 3)))
        }

        fun startAndRunActivity(): ServiceLocator = start().also { sl -> runBlocking { runActivityStartup(sl) } }

        fun startUntilEscalated(): ServiceLocator {
            var sl = startAndRunActivity()
            var starts = 1
            while (resolveRecoveryActions(assertNotNull(sl.recoveryIssue.value)).showRetryOnly) {
                check(starts++ < RecoveryPolicy.TRANSIENT_STARTS) { "setup: no escalation after $starts starts" }
                sl = startAndRunActivity()
            }
            return sl
        }
    }

    private fun Job?.await() = runBlocking { checkNotNull(this@await) { "akce se nespustila" }.join() }

    private fun observationIds(sl: ServiceLocator): List<String> = sl.db.observations().forRange("0000-01-01", "9999-12-31").map { it.id }

    @Test
    fun `a lost master key is reported as its own kind, not as a damaged database key`() {
        val install = Install().apply { seed() }
        install.keystore.loseKey()

        val sl = install.startAndRunActivity()

        assertFalse(runBlocking { sl.awaitStartupReady() })
        val issue = assertNotNull(sl.recoveryIssue.value)
        assertEquals(CriticalSecretKind.MASTER_KEY_LOST, issue.kind)
        assertFalse(issue.recoverable)
        assertTrue(resolveRecoveryActions(issue).showRetryOnly, "nothing is offered for deletion after one start")
        assertTrue(File(install.dir, KeyVault.DB_KEY_NAME).exists(), "nothing was deleted")
    }

    @Test
    fun `starting over after a lost master key ends in a working app with new keys`() {
        val install = Install().apply { seed() }
        install.keystore.loseKey()
        val sl = install.startUntilEscalated()
        assertEquals(RecoveryPolicy.DAMAGED_STARTS, sl.recoveryIssue.value?.failedStarts)
        val actions = resolveRecoveryActions(assertNotNull(sl.recoveryIssue.value))
        assertTrue(actions.allowDatabaseReset && actions.allowBackupRestore && !actions.allowIdentityReset)

        sl.recovery.createNew().await()

        assertNull(sl.recoveryIssue.value, "recovery finished instead of failing again on the missing key")
        assertNull(sl.recovery.state.value.problem)
        assertTrue(runBlocking { sl.awaitStartupReady() })
        assertEquals(emptyList(), observationIds(sl))
        assertFalse(File(install.dir, "fit/abc.fit.enc").exists(), "files sealed with the lost key are gone")
        // Nový klíč funguje i pro nová tajemství a soubory.
        sl.secrets.putString("probe", "ok")
        assertEquals("ok", sl.secrets.getString("probe"))
        assertTrue(sl.sealedFiles.open(sl.sealedFiles.seal(byteArrayOf(9))).contentEquals(byteArrayOf(9)))
        // Další start je zdravý.
        val next = install.startAndRunActivity()
        assertTrue(runBlocking { next.awaitStartupReady() })
        assertNull(next.recoveryIssue.value)
    }

    @Test
    fun `a backup restores the data after a lost master key`() {
        val backup = app.pulse4.android.withJdbcRoomDb { source ->
            source.observations().upsert(listOf(BackupFixtures.obs("from-backup", "WEIGHT", 79.5)))
            java.io.ByteArrayOutputStream().also { BackupFixtures.service(source).export(it, BackupFixtures.pass.copyOf()) }.toByteArray()
        }
        val install = Install().apply { seed() }
        install.keystore.loseKey()
        val sl = install.startUntilEscalated()
        val recovery = RecoveryCoordinator(
            sl = sl,
            scope = scope,
            documents = {
                object : BackupDocuments {
                    override fun openForWrite(document: String): OutputStream? = null
                    override fun openForRead(document: String): InputStream = ByteArrayInputStream(backup)
                    override fun delete(document: String): Boolean = false
                }
            },
            workDir = { File(install.dir, "backup") },
        )

        recovery.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()

        assertNull(sl.recoveryIssue.value)
        assertNull(recovery.state.value.problem)
        assertEquals(listOf("from-backup"), observationIds(sl))
    }

    private class MemoryPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { removals.addAll(data.keys) }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    }
}
