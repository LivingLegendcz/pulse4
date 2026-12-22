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
import app.pulse4.android.security.ProcessStart
import app.pulse4.android.security.RecoveryPolicy
import app.pulse4.android.security.SecretRecoveryState
import app.pulse4.android.security.SecretSealer
import app.pulse4.android.security.SecretStore
import app.pulse4.android.ui.RootContent
import app.pulse4.android.ui.resolveRecoveryActions
import app.pulse4.android.ui.resolveRootContent
import app.pulse4.android.ui.runActivityStartup
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.security.ProviderException
import java.sql.DriverManager
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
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
 * Start a obnova úložiště na produkčním ServiceLocatoru a KeyVaultu (SQLCipher nahrazuje JDBC SQLite):
 * G-11 (databázi nejde otevřít z jiného důvodu než kvůli klíči), G-V01 (stav obnovy se maže až po známém výsledku),
 * G-10 (práce čekající na úložiště se po obnově spustí) a G-05 (ověření na pozadí, mazání až po opakování).
 */
class StorageRecoveryStartupTest {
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

    private fun newTempDir(): File = Files.createTempDirectory("pulse4-storage-").toFile().also { tempDirs += it }

    private class FakeSealer : SecretSealer {
        @Volatile var openError: (() -> Throwable)? = null
        @Volatile var beforeOpen: (() -> Unit)? = null

        override fun seal(plain: ByteArray): ByteArray = ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        override fun open(sealed: ByteArray): ByteArray {
            beforeOpen?.invoke()
            openError?.let { throw it() }
            // AES-GCM: poškozený text nebo značka se neověří.
            if (sealed.size <= 28 || (sealed.size - 16 until sealed.size).any { sealed[it] != 2.toByte() }) throw AEADBadTagException("mac check failed")
            return sealed.copyOfRange(12, sealed.size - 16)
        }
        override fun hasMasterKey(): Boolean = true
    }

    /** Jedna „instalace“: složka s klíči a databází, nad kterou se aplikace opakovaně spouští. */
    private inner class Install(val sealer: FakeSealer = FakeSealer()) {
        val dir = newTempDir()
        val dbFile = File(dir, "pulse4.db")
        val prefs = InMemoryPrefs()
        val dbOpens = AtomicInteger(0)

        /** Chyba, kterou otevření databáze selže (plné úložiště), dokud je nastavená. */
        @Volatile var openFailure: (() -> Throwable)? = null

        private val context: Context = object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = dir
            override fun getFilesDir(): File = dir
            override fun getCacheDir(): File = dir
            override fun getDatabasePath(name: String): File = File(dir, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
            override fun getSystemService(name: String): Any? = null
        }

        /** Nový start procesu nad stejnými soubory. */
        fun start(): ServiceLocator {
            ProcessStart.renewForTest()
            SecretRecoveryState.clear()
            openDbs.forEach { runCatching { it.close() } }
            openDbs.clear()
            val sl = ServiceLocator(
                context,
                dbOverride = null,
                sealerOverride = sealer,
                dbOpener = { vault ->
                    vault.databasePassphrase().fill(0)
                    openFailure?.let { throw it() }
                    dbOpens.incrementAndGet()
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

        /** Existující instalace: klíč databáze, identita a databáze s jedním měřením. */
        fun seed() {
            val sl = start()
            sl.secrets.putString(SecretStore.RETICULUM_IDENTITY, Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() }))
            assertTrue(runBlocking { sl.awaitStartupReady() }, "setup: healthy first start")
            sl.db.observations().upsert(listOf(BackupFixtures.obs("seed-1", "WEIGHT", 80.0)))
        }

        fun startAndRunActivity(): ServiceLocator = start().also { sl -> runBlocking { runActivityStartup(sl) } }

        /**
         * Spouští aplikaci, dokud obrazovka obnovy nenabídne akce, které něco mažou. Selhání, za kterým může být
         * Keystore, se musí zopakovat i po restartu telefonu, proto se mezi starty „restartuje telefon“.
         */
        fun startUntilEscalated(): ServiceLocator {
            var sl = startAndRunActivity()
            var starts = 1
            while (resolveRecoveryActions(assertNotNull(sl.recoveryIssue.value)).showRetryOnly) {
                check(starts++ < RecoveryPolicy.TRANSIENT_STARTS) { "setup: no escalation after $starts starts" }
                if (RecoveryPolicy.bootsNeeded(assertNotNull(sl.recoveryIssue.value).kind) > 1) ProcessStart.rebootForTest()
                sl = startAndRunActivity()
            }
            return sl
        }
    }

    private fun rootOf(sl: ServiceLocator): RootContent = resolveRootContent(sl.recoveryIssue.value != null, sl.migrationsCompleted.value)

    private fun Job?.await() = runBlocking { checkNotNull(this@await) { "akce se nespustila" }.join() }

    private fun observationCount(sl: ServiceLocator): Int = sl.db.observations().forRange("0000-01-01", "9999-12-31").size

    private fun coordinator(sl: ServiceLocator, install: Install, backup: ByteArray?) = RecoveryCoordinator(
        sl = sl,
        scope = scope,
        documents = {
            object : BackupDocuments {
                override fun openForWrite(document: String): OutputStream? = null
                override fun openForRead(document: String): InputStream? = backup?.let { ByteArrayInputStream(it) }
                override fun delete(document: String): Boolean = false
            }
        },
        workDir = { File(install.dir, "backup") },
    )

    private fun backupWithOneObservation(): ByteArray = app.pulse4.android.withJdbcRoomDb { source ->
        source.observations().upsert(listOf(BackupFixtures.obs("from-backup", "WEIGHT", 79.5)))
        java.io.ByteArrayOutputStream().also { BackupFixtures.service(source).export(it, BackupFixtures.pass.copyOf()) }.toByteArray()
    }

    // ----- G-11 ------------------------------------------------------------------------------------------------

    @Test
    fun `damaged database file with a good key shows the recovery screen instead of the main UI`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        install.dbFile.writeBytes(ByteArray(16 * 1024) { 0x5A })
        val sl = install.startAndRunActivity()
        assertFalse(runBlocking { sl.awaitStartupReady() })
        assertEquals(RootContent.RECOVERY, rootOf(sl))
        val issue = assertNotNull(sl.recoveryIssue.value)
        assertEquals(CriticalSecretKind.DB_UNREADABLE, issue.kind)
        assertNotNull(issue.detail)
        assertTrue(resolveRecoveryActions(issue).showRetryOnly, "a single failed start offers only the retry")
    }

    @Test
    fun `database written by a newer schema version shows the recovery screen and loses nothing`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        DriverManager.getConnection("jdbc:sqlite:${install.dbFile.absolutePath}").use { c ->
            c.createStatement().use { it.execute("PRAGMA user_version = 99") }
        }
        val sl = install.startAndRunActivity()
        assertFalse(runBlocking { sl.awaitStartupReady() })
        assertEquals(CriticalSecretKind.DB_UNREADABLE, sl.recoveryIssue.value?.kind)
        assertTrue(install.dbFile.length() > 0)
        assertFalse(sl.recovery.createNew().let { it.await(); sl.recoveryIssue.value == null }, "nothing is replaced after one failure")
        assertEquals(RecoveryProblem.NOT_ALLOWED, sl.recovery.state.value.problem)
        assertTrue(install.dbFile.length() > 0)
    }

    @Test
    fun `database that cannot be opened once opens on retry and the data is still there`() {
        val install = Install().apply { seed() }
        install.openFailure = { IOException("database or disk is full") }
        val sl = install.startAndRunActivity()
        assertEquals(CriticalSecretKind.DB_UNREADABLE, sl.recoveryIssue.value?.kind)
        var ready = 0
        sl.onStorageReady = { ready++ }

        sl.recovery.retry().await()
        assertEquals(RecoveryProblem.STILL_FAILING, sl.recovery.state.value.problem)
        assertEquals(RootContent.RECOVERY, rootOf(sl))
        assertEquals(0, ready)

        install.openFailure = null
        sl.recovery.retry().await()
        assertNull(sl.recoveryIssue.value)
        assertEquals(RootContent.MAIN, rootOf(sl))
        assertEquals(1, observationCount(sl))
        assertEquals(1, ready, "work waiting for the storage starts once (G-10)")
        assertNull(sl.recovery.state.value.problem)
    }

    @Test
    fun `unreadable database may be replaced only after it failed in three process starts and the identity stays`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        install.dbFile.writeBytes(ByteArray(16 * 1024) { 0x5A })
        val identity = File(install.dir, "secrets/${SecretStore.RETICULUM_IDENTITY}").readBytes()
        val sl = install.startUntilEscalated()
        assertEquals(RecoveryPolicy.TRANSIENT_STARTS, sl.recoveryIssue.value?.failedStarts)

        sl.recovery.createNew().await()
        assertNull(sl.recoveryIssue.value)
        assertEquals(RootContent.MAIN, rootOf(sl))
        assertEquals(0, observationCount(sl))
        assertTrue(identity.contentEquals(File(install.dir, "secrets/${SecretStore.RETICULUM_IDENTITY}").readBytes()))
        // Další start je zdravý a evidence selhání začíná od nuly.
        val next = install.startAndRunActivity()
        assertEquals(RootContent.MAIN, rootOf(next))
    }

    // ----- G-V01, G-10 -----------------------------------------------------------------------------------------

    @Test
    fun `retry keeps the recovery screen until the Keystore answers and then goes straight to the main UI`() {
        val install = Install().apply { seed() }
        install.sealer.openError = { ProviderException("Keystore backend busy") }
        val sl = install.startAndRunActivity()
        assertTrue(assertNotNull(sl.recoveryIssue.value).recoverable)
        var ready = 0
        sl.onStorageReady = { ready++ }
        install.sealer.openError = null
        val probeRunning = CountDownLatch(1)
        val keystoreAnswers = CountDownLatch(1)
        install.sealer.beforeOpen = {
            probeRunning.countDown()
            keystoreAnswers.await(10, TimeUnit.SECONDS)
        }

        val job = sl.recovery.retry()
        assertTrue(probeRunning.await(5, TimeUnit.SECONDS), "setup: the retry reached the Keystore")
        // Dřív se stav chyby smazal před ověřením: obrazovka přešla na splash a výsledek se zahodil.
        assertEquals(RootContent.RECOVERY, rootOf(sl))
        assertEquals(RecoveryStep.RETRYING, sl.recovery.state.value.step)
        assertNull(sl.recovery.retry(), "a second tap while the first one runs does nothing")
        keystoreAnswers.countDown()
        job.await()

        assertEquals(RootContent.MAIN, rootOf(sl))
        assertTrue(runBlocking { sl.awaitStartupReady() })
        assertEquals(1, ready)
        assertEquals(1, observationCount(sl))
        assertEquals(RecoveryUiState(), sl.recovery.state.value)
    }

    @Test
    fun `a restore that fails after the database was replaced stays on the recovery screen with the error`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        // db.key se už neověří: výslovné poškození.
        File(install.dir, KeyVault.DB_KEY_NAME).let { f -> f.writeBytes(f.readBytes().also { it[it.size - 1] = 0x55 }) }
        val sl = install.startUntilEscalated()
        val issue = assertNotNull(sl.recoveryIssue.value)
        assertEquals(CriticalSecretKind.DB_KEY, issue.kind)
        assertEquals(RecoveryPolicy.DAMAGED_STARTS, issue.failedStarts)
        assertTrue(resolveRecoveryActions(issue).allowBackupRestore)
        var ready = 0
        sl.onStorageReady = { ready++ }
        val recovery = coordinator(sl, install, backupWithOneObservation())

        // Nová databáze nejde vytvořit (plné úložiště): obnova selže až po smazání té staré.
        install.openFailure = { IOException("database or disk is full") }
        recovery.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()
        assertEquals(RootContent.RECOVERY, rootOf(sl), "never the splash screen with no way out")
        assertEquals(RecoveryProblem.RESTORE_FAILED, recovery.state.value.problem)
        assertTrue(recovery.state.value.databaseReplaced)
        assertEquals(0, ready)
        // Znovuvytvořená aktivita uvidí totéž.
        runBlocking { runActivityStartup(sl) }
        assertEquals(RootContent.RECOVERY, rootOf(sl))

        // Druhý pokus už nic nemaže a dokončí obnovu.
        install.openFailure = null
        recovery.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()
        assertNull(sl.recoveryIssue.value)
        assertEquals(RootContent.MAIN, rootOf(sl))
        assertEquals(listOf("from-backup"), sl.db.observations().forRange("0000-01-01", "9999-12-31").map { it.id })
        assertEquals(1, ready)
    }

    @Test
    fun `wrong passphrase or unreadable backup deletes nothing`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        File(install.dir, KeyVault.DB_KEY_NAME).let { f -> f.writeBytes(f.readBytes().also { it[it.size - 1] = 0x55 }) }
        val sl = install.startUntilEscalated()
        val before = install.dbFile.readBytes()

        val wrongPass = coordinator(sl, install, backupWithOneObservation())
        wrongPass.restoreBackup("content://backup", "not the passphrase".toCharArray()).await()
        assertEquals(RecoveryProblem.BACKUP_REJECTED, wrongPass.state.value.problem)

        val noStream = coordinator(sl, install, null)
        noStream.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()
        assertEquals(RecoveryProblem.BACKUP_UNREADABLE, noStream.state.value.problem)

        val empty = coordinator(sl, install, backupWithOneObservation())
        assertNull(empty.restoreBackup("content://backup", CharArray(0)))
        assertEquals(RecoveryProblem.PASSPHRASE_MISSING, empty.state.value.problem)

        assertTrue(before.contentEquals(install.dbFile.readBytes()))
        assertTrue(File(install.dir, KeyVault.DB_KEY_NAME).exists())
        assertEquals(RootContent.RECOVERY, rootOf(sl))
    }

    @Test
    fun `backup restore is refused for an identity failure and before the failure repeated`() {
        val install = Install().apply { seed() }
        openDbs.forEach { it.close() }
        File(install.dir, KeyVault.DB_KEY_NAME).let { f -> f.writeBytes(f.readBytes().also { it[it.size - 1] = 0x55 }) }
        val first = install.startAndRunActivity()
        val early = coordinator(first, install, backupWithOneObservation())
        early.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()
        assertEquals(RecoveryProblem.NOT_ALLOWED, early.state.value.problem)
        assertTrue(install.dbFile.exists())

        // Selhání identity (G-06): záloha identitu neobsahuje, obnova by jen smazala identitu.
        val other = Install().apply { seed() }
        File(other.dir, "secrets/${SecretStore.RETICULUM_IDENTITY}").let { f -> f.writeBytes(f.readBytes().also { it[it.size - 1] = 0x55 }) }
        val sl = other.startUntilEscalated()
        assertEquals(CriticalSecretKind.RETICULUM_IDENTITY, sl.recoveryIssue.value?.kind)
        val recovery = coordinator(sl, other, backupWithOneObservation())
        recovery.restoreBackup("content://backup", BackupFixtures.pass.copyOf()).await()
        assertEquals(RecoveryProblem.NOT_ALLOWED, recovery.state.value.problem)
        assertTrue(File(other.dir, "secrets/${SecretStore.RETICULUM_IDENTITY}").exists())
        assertTrue(other.dbFile.exists())
    }

    // ----- G-05: ověření na pozadí ------------------------------------------------------------------------------

    @Test
    fun `background work re-checks the storage at most once a minute and recovers without the user`() {
        val install = Install().apply { seed() }
        install.sealer.openError = { ProviderException("Keystore backend busy") }
        val sl = install.start()
        var now = 1_000L
        sl.recovery.elapsedMs = { now }
        var ready = 0
        sl.onStorageReady = { ready++ }
        assertFalse(runBlocking { sl.awaitStartupReady() })
        val probesAfterStart = AtomicInteger(0)
        install.sealer.beforeOpen = { probesAfterStart.incrementAndGet() }

        // První ověření na pozadí: Keystore pořád neodpovídá.
        assertFalse(runBlocking { sl.awaitStartupReady() })
        val firstRound = probesAfterStart.get()
        assertTrue(firstRound > 0)
        install.sealer.openError = null
        now += 10_000L
        assertFalse(runBlocking { sl.awaitStartupReady() }, "not re-checked sooner than after a minute")
        assertEquals(firstRound, probesAfterStart.get())

        now += 60_000L
        assertTrue(runBlocking { sl.awaitStartupReady() })
        assertNull(sl.recoveryIssue.value)
        assertEquals(1, ready)
    }

    private class InMemoryPrefs : SharedPreferences {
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
