package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.jdbcRoomDb
import app.pulse4.android.security.CorruptedSecretException
import app.pulse4.android.security.CriticalSecretKind
import app.pulse4.android.security.KeyVault
import app.pulse4.android.security.SecretRecoveryState
import app.pulse4.android.security.SecretSealer
import app.pulse4.android.security.SecretStore
import app.pulse4.android.testContext
import app.pulse4.android.ui.PulseIntroState
import app.pulse4.android.ui.PulseIntroTimeline
import app.pulse4.android.ui.RootContent
import app.pulse4.android.ui.resolveRootContent
import app.pulse4.android.ui.runActivityStartup
import java.io.File
import java.nio.file.Files
import java.security.KeyStoreException
import java.util.Base64
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.AEADBadTagException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/** Balíček L (R4-1, R4-3, R4-10): start a stabilita – testy volají produkční ServiceLocator / MainActivity cestu. */
class PackageLStartupTest {

    private val tempDirs = mutableListOf<File>()
    private val openDbs = mutableListOf<AppDatabase>()
    private val locators = mutableListOf<ServiceLocator>()

    @AfterTest
    fun tearDown() {
        locators.forEach { sl -> runCatching { sl.bridge.info?.let { sl.bridge.stop() } } }
        openDbs.forEach { runCatching { it.close() } }
        SecretRecoveryState.clear()
        tempDirs.forEach { it.deleteRecursively() }
        tempDirs.clear()
    }

    private fun newTempDir(): File = Files.createTempDirectory("pulse4-pkg-l-").toFile().also { tempDirs += it }

    /** Zapečetění jako v Keystore; `customError` simuluje poškozený `db.key` nebo zamčený Keystore. */
    private class FakeSealer(var customError: (() -> Throwable)? = null) : SecretSealer {
        override fun seal(plain: ByteArray): ByteArray = ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        override fun open(sealed: ByteArray): ByteArray {
            customError?.invoke()?.let { throw it }
            require(sealed.size > 28)
            return sealed.copyOfRange(12, sealed.size - 16)
        }
        override fun hasMasterKey(): Boolean = true
    }

    private fun openTestDb(dbFile: File): AppDatabase {
        return jdbcRoomDb(dbFile)
            .also { openDbs += it }
    }

    /**
     * ServiceLocator bez `dbOverride`: lazy `db` jde přes produkční [KeyVault.databasePassphrase] jako `AppDatabase.open`
     * (jen SQLCipher je v JVM nahrazen JDBC SQLite).
     */
    private fun locatorWithVaultDb(dir: File, sealer: SecretSealer): Pair<ServiceLocator, AtomicInteger> {
        val dbOpens = AtomicInteger(0)
        val dbFile = File(dir, "pulse4-test.db")
        val sl = ServiceLocator(
            testContext(dir),
            dbOverride = null,
            sealerOverride = sealer,
            dbOpener = { vault ->
                vault.databasePassphrase()
                dbOpens.incrementAndGet()
                openTestDb(dbFile)
            },
        )
        locators += sl
        return sl to dbOpens
    }

    private fun locatorWithDb(dir: File): ServiceLocator {
        val db = openTestDb(File(dir, "pulse4-test.db"))
        return ServiceLocator(testContext(dir), dbOverride = db, sealerOverride = FakeSealer()).also { locators += it }
    }

    private fun seedSelfIdentity(sl: ServiceLocator) {
        sl.secrets.putString(SecretStore.RETICULUM_IDENTITY, Base64.getEncoder().encodeToString(ByteArray(32) { (it + 7).toByte() }))
    }

    private fun rootOf(sl: ServiceLocator): RootContent =
        resolveRootContent(sl.recoveryIssue.value != null, sl.migrationsCompleted.value)

    @Test
    fun `R4-1 corrupted db key on first start and activity recreation shows recovery instead of crashing`() {
        val dir = newTempDir()
        val sealer = FakeSealer()
        val (sl, dbOpens) = locatorWithVaultDb(dir, sealer)
        // Existující instalace: zapečetěný db.key a identita.
        sl.vault.databasePassphrase()
        seedSelfIdentity(sl)
        // db.key se poškodí (AEAD tag nesedí).
        File(dir, KeyVault.DB_KEY_NAME).writeBytes(ByteArray(48) { 9 })
        sealer.customError = { AEADBadTagException("Corrupted db.key") }

        runBlocking {
            // 1. MainActivity.onCreate (první start) – nesmí vyhodit.
            runActivityStartup(sl)
            val issue = assertNotNull(sl.recoveryIssue.value)
            assertEquals(CriticalSecretKind.DB_KEY, issue.kind)
            assertFalse(issue.recoverable)
            assertTrue(sl.isMigrationsCompleted())
            assertFalse(sl.migrationsCompleted.value, "UI must not be released to MAIN with a corrupted key")
            assertEquals(RootContent.RECOVERY, rootOf(sl))

            // 2. Otočení obrazovky = nová activity, znovu onCreate → rychlá cesta awaitMigrations; dříve zde pád.
            runActivityStartup(sl)
            sl.awaitMigrations()
            assertFalse(sl.awaitStartupReady(), "Workers / service must see 'not ready' and retry later")
            assertEquals(RootContent.RECOVERY, rootOf(sl))
        }
        // Kontrola, že scénář je skutečný: otevření DB s tímto klíčem opravdu vyhazuje.
        assertFailsWith<CorruptedSecretException> { sl.db }
        assertEquals(0, dbOpens.get())
    }

    @Test
    fun `R4-1 fast path exception from lazy db is caught and turned into recovery issue`() {
        val dir = newTempDir()
        val sealer = FakeSealer()
        val (sl, _) = locatorWithVaultDb(dir, sealer)
        sl.vault.databasePassphrase()
        seedSelfIdentity(sl)

        // Keystore je při startu zamčený → první průchod nahlásí přechodnou chybu, settings se nenahřejí.
        sealer.customError = { KeyStoreException("Keystore locked") }
        runBlocking { sl.awaitMigrations() }
        assertTrue(assertNotNull(sl.recoveryIssue.value).recoverable)

        // Jiná komponenta stav obnovy vyčistí (např. úspěšný probe), Keystore je ale pořád zamčený.
        SecretRecoveryState.clear()
        runBlocking {
            // Rychlá cesta: needsDeferredMigration → getRaw → lazy db → databasePassphrase → TransientKeystoreException.
            sl.awaitMigrations()
            runActivityStartup(sl)
            assertFalse(sl.awaitStartupReady())
        }
        val issue = assertNotNull(sl.recoveryIssue.value, "Exception must be converted into a recovery issue")
        assertTrue(issue.recoverable)
        assertEquals(KeyVault.DB_KEY_NAME, issue.secretName)

        // Po odemčení a „Zkusit znovu“ v overlay se UI uvolní a migrace doběhne.
        sealer.customError = null
        assertNull(sl.vault.retryCriticalSecrets(sl.secrets))
        runBlocking { sl.runMigrationsAfterRecovery() }
        assertTrue(sl.migrationsCompleted.value)
        assertEquals(RootContent.MAIN, rootOf(sl))
        assertTrue(runBlocking { sl.awaitStartupReady() })
    }

    @Test
    fun `R4-3 healthy start opens db inside awaitMigrations and releases UI only afterwards`() {
        val dir = newTempDir()
        val (sl, dbOpens) = locatorWithVaultDb(dir, FakeSealer())
        val release = CountDownLatch(1)
        val started = CountDownLatch(1)
        sl.migrationRunner = { started.countDown(); assertTrue(release.await(5, TimeUnit.SECONDS)) }

        assertEquals(RootContent.SPLASH, rootOf(sl))
        val worker = Thread { runBlocking { sl.awaitMigrations() } }.apply { start() }
        assertTrue(started.await(5, TimeUnit.SECONDS))
        // DB otevřel worker (IO) ještě před migrací; UI je stále ve splash.
        assertEquals(1, dbOpens.get())
        assertFalse(sl.migrationsCompleted.value)
        assertEquals(RootContent.SPLASH, rootOf(sl))
        release.countDown()
        worker.join(5_000)
        assertTrue(sl.migrationsCompleted.value)
        assertEquals(RootContent.MAIN, rootOf(sl))
        // Nahřátá nastavení se čtou z cache – žádné další otevírání DB.
        sl.settings.unitSystem
        assertEquals(1, dbOpens.get())
    }

    @Test
    fun `R4-10 failing deferred migration is retried at most three times per process`() {
        val dir = newTempDir()
        val sl = locatorWithDb(dir)
        seedSelfIdentity(sl)
        val runs = AtomicInteger(0)
        // Migrace nikdy nenastaví příznaky (a někdy vyhodí) → needsDeferredMigration zůstává true.
        sl.migrationRunner = {
            val n = runs.incrementAndGet()
            if (n % 2 == 0) error("migration boom #$n")
        }
        runBlocking {
            sl.awaitMigrations() // počáteční běh
            assertEquals(1, runs.get())
            repeat(10) { sl.awaitMigrations() } // nesmí vyhodit ani běžet donekonečna
            sl.runDeferredMigrationsIfNeeded()
            runActivityStartup(sl)
        }
        assertEquals(1 + ServiceLocator.MAX_MIGRATION_FAILURES, runs.get())
        assertEquals(ServiceLocator.MAX_MIGRATION_FAILURES, sl.migrationFailureCount)

        // Explicitní obnova uživatelem začíná nové kolo pokusů.
        runBlocking {
            runCatching { sl.runMigrationsAfterRecovery() }
            repeat(5) { sl.awaitMigrations() }
        }
        assertEquals(2 * (1 + ServiceLocator.MAX_MIGRATION_FAILURES), runs.get())
    }

    @Test
    fun `R4-10 successful deferred migration does not count as failure`() {
        val dir = newTempDir()
        val sl = locatorWithDb(dir)
        val runs = AtomicInteger(0)
        sl.migrationRunner = { runs.incrementAndGet(); ServiceMigrations.runOnce(it) }
        runBlocking {
            sl.awaitMigrations() // bez identity: migrace se odloží
            seedSelfIdentity(sl)
            sl.awaitMigrations() // identita už existuje → doběhne
            repeat(3) { sl.awaitMigrations() }
        }
        assertEquals(2, runs.get())
        assertEquals(0, sl.migrationFailureCount)
        assertFalse(ServiceMigrations.needsDeferredMigration(sl))
    }

    @Test
    fun `L3 bridge ensureStarted waits for startup migration and never starts before it`() {
        val dir = newTempDir()
        val sl = locatorWithDb(dir)
        sl.settings.networkMode = NetworkMode.MANUAL
        val release = CountDownLatch(1)
        val migrationRunning = CountDownLatch(1)
        val bridgeStartedDuringMigration = AtomicReference<Boolean?>(null)
        sl.migrationRunner = {
            migrationRunning.countDown()
            assertTrue(release.await(5, TimeUnit.SECONDS))
            bridgeStartedDuringMigration.set(it.bridge.info != null)
        }
        val migration = Thread { runBlocking { sl.awaitMigrations() } }.apply { start() }
        assertTrue(migrationRunning.await(5, TimeUnit.SECONDS))

        val startedInfo = AtomicReference<Any?>(null)
        val caller = Thread { startedInfo.set(sl.bridge.ensureStarted()) }.apply { start() }
        caller.join(400)
        assertTrue(caller.isAlive, "ensureStarted must block until migrations finish")
        assertNull(sl.bridge.info)

        release.countDown()
        migration.join(5_000)
        caller.join(5_000)
        assertFalse(caller.isAlive)
        assertEquals(false, bridgeStartedDuringMigration.get())
        assertNotNull(startedInfo.get())
        assertNotNull(sl.bridge.info)
    }

    @Test
    fun `L3 ensureStarted called from inside the migration does not deadlock`() {
        val dir = newTempDir()
        val sl = locatorWithDb(dir)
        sl.settings.networkMode = NetworkMode.MANUAL
        val inner = AtomicReference<Any?>(null)
        sl.migrationRunner = { inner.set(it.bridge.ensureStarted()) }
        val t = Thread { runBlocking { sl.awaitMigrations() } }.apply { start() }
        t.join(5_000)
        assertFalse(t.isAlive, "Migration calling bridge.ensureStarted() deadlocked")
        assertNotNull(inner.get())
    }

    @Test
    fun `R4-3 root content precedence recovery over splash over main`() {
        assertEquals(RootContent.RECOVERY, resolveRootContent(hasRecoveryIssue = true, migrationsCompleted = false))
        assertEquals(RootContent.RECOVERY, resolveRootContent(hasRecoveryIssue = true, migrationsCompleted = true))
        assertEquals(RootContent.SPLASH, resolveRootContent(hasRecoveryIssue = false, migrationsCompleted = false))
        assertEquals(RootContent.MAIN, resolveRootContent(hasRecoveryIssue = false, migrationsCompleted = true))
    }

    @Test
    fun `intro plays to the four only once and never holds a normal start`() {
        var played = 0
        val first = PulseIntroState(animated = true, playToEnd = true) { played++ }
        assertTrue(first.holdsScreen)
        assertEquals(0f, PulseIntroTimeline.settled(first.elapsedMs))
        while (!first.finished) first.moveTo(PulseIntroTimeline.advance(first.elapsedMs, 900f)) // zaseknutý start nic nepřeskočí
        assertEquals(1f, PulseIntroTimeline.settled(first.elapsedMs))
        first.moveTo(first.elapsedMs + 500f)
        first.skip()
        assertFalse(first.holdsScreen)
        assertEquals(1, played)

        assertFalse(PulseIntroState(animated = true, playToEnd = false) {}.holdsScreen, "normal start does not wait")
        val still = PulseIntroState(animated = false, playToEnd = true) {}
        assertFalse(still.holdsScreen, "animations off: no waiting")
        assertEquals(1f, PulseIntroTimeline.settled(still.elapsedMs), "animations off: the finished 4 at once")
        val skipped = PulseIntroState(animated = true, playToEnd = true) { played++ }
        skipped.skip()
        assertFalse(skipped.holdsScreen)
        assertEquals(2, played)
    }
}
