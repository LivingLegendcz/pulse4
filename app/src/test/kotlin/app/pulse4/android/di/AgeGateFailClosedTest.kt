package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.SentRow
import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeState
import app.pulse4.sync.OutboxManager
import java.io.File
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Brána nezletilého pro práci na pozadí (zbytek „age gate maps read errors“): když stav věku nejde přečíst, importy
 * a synchronizace neběží. Volající četli bránu jako `runCatching { … }.getOrDefault(false)`, takže výjimka dřív
 * znamenala „není zamčeno“. Brána teď výjimku nevyhodí a náhradní hodnota volajících je „zamčeno“.
 */
class AgeGateFailClosedTest {
    private val dbFile = File.createTempFile("pulse4-agegate-", ".db").also { it.delete() }
    private val db: AppDatabase = Room.databaseBuilder(
        object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        },
        AppDatabase::class.java,
        dbFile.absolutePath,
    ).setDriver(TestJdbcSqliteDriver()).allowMainThreadQueries().build()

    @AfterTest
    fun cleanUp() {
        runCatching { db.close() }
        listOf("", "-wal", "-shm").forEach { File(dbFile.absolutePath + it).delete() }
    }

    private fun shareService(selfId: () -> String): ShareService {
        val settings = Settings(db)
        settings.ageProfileManager.declare(AgeState.ADULT, nowMs = 1L)
        return ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = OutboxManager(RoomOutboxStore(db)),
            sentLedger = RoomSentLedger(db),
            recordSent = { r, k, v, h -> db.inbox().putSent(SentRow(r, k, v, h)) },
            selfIdProvider = selfId,
        )
    }

    @Test
    fun `an adult device that reads its state is not gated`() {
        val share = shareService { "self" }
        assertFalse(share.isAppGatedForGuardian())
    }

    @Test
    fun `a failed read of the age state keeps background work gated`() {
        val share = shareService { throw IllegalStateException("identity store unavailable") }

        assertTrue(share.isAppGatedForGuardian(), "unreadable age state must gate, not release")
        // Tak bránu četli workery a start aplikace: ani s tehdejší náhradní hodnotou už výjimka bránu neotevře.
        assertTrue(runCatchingCancellable { share.isAppGatedForGuardian() }.getOrDefault(false))
    }

    /**
     * Druhá pojistka: kdyby brána po nějaké změně přece jen vyhodila výjimku, nesmí ji náhradní hodnota volajícího
     * otevřít. Sedm volajících mělo `getOrDefault(false)`.
     */
    @Test
    fun `no caller of the gate falls back to not gated when the call fails`() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).firstOrNull { it.isDirectory }
            ?: error("application sources not found from ${File(".").absolutePath}")
        val callers = root.walkTopDown().filter { it.isFile && it.extension == "kt" }.flatMap { file ->
            val lines = file.readLines()
            lines.indices
                .filter { GATE_CALL in lines[it] && "fun isAppGatedForGuardian" !in lines[it] }
                // Náhradní hodnota může stát až na dalším řádku.
                .map { i -> "${file.name}:${i + 1}" to lines.subList(i, minOf(i + FALLBACK_WINDOW, lines.size)).joinToString(" ") }
        }.toList()

        assertTrue(callers.size >= KNOWN_CALLERS, "the scan must find the callers of the gate, found ${callers.map { it.first }}")
        val open = callers.filter { (_, code) -> "getOrDefault(false)" in code || "getOrElse { false }" in code }
        assertTrue(open.isEmpty(), "callers that open the gate when reading it fails: ${open.map { it.first }}")
    }

    private companion object {
        const val GATE_CALL = "isAppGatedForGuardian()"
        const val FALLBACK_WINDOW = 3
        const val KNOWN_CALLERS = 10
    }
}
