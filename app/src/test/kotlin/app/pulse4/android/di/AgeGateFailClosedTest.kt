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
 * a synchronizace neběží. Volající čtou bránu jako `runCatching { … }.getOrDefault(false)`, takže výjimka dřív
 * znamenala „není zamčeno“.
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
        // Tak bránu čtou workery a start aplikace: i jejich výchozí hodnota teď znamená „zamčeno“.
        assertTrue(runCatchingCancellable { share.isAppGatedForGuardian() }.getOrDefault(false))
    }
}
