package app.pulse4.android

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.DbMaintenance
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.ReceiptRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.TrackRow
import app.pulse4.sync.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.sql.DriverManager
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Celý řetězec migrací 1 → aktuální verze na skutečném SQLite (JDBC driver), bez emulátoru (audit G-44).
 * Stará schémata se staví z exportovaných `app/schemas/…/N.json`; v1 a v2 (soubory chybí) se odvozují z v3
 * podle MIGRATION_1_2 / MIGRATION_2_3. Room po migraci sám ověří, že výsledné tabulky, sloupce a indexy přesně
 * odpovídají entitám (jinak `IllegalStateException: Migration didn't properly handle …`).
 */
class DatabaseMigrationChainTest {
    private val schemaDir = File("schemas/app.pulse4.android.data.AppDatabase")

    private fun entities(version: Int): List<JsonObject> =
        Wire.json.parseToJsonElement(File(schemaDir, "$version.json").readText())
            .jsonObject.getValue("database").jsonObject.getValue("entities").jsonArray.map { it.jsonObject }

    /** CREATE TABLE + CREATE INDEX příkazy schématu [version] (1 a 2 odvozené z 3). */
    private fun schemaSql(version: Int): List<String> {
        val base = when (version) {
            1, 2, 3 -> entities(3)
            else -> entities(version)
        }.filterNot { version < 3 && it.str("tableName") in setOf("family_link", "pending_request") }
        return base.flatMap { e ->
            val table = e.str("tableName")
            val create = if (version == 1 && table == "activity") {
                "CREATE TABLE IF NOT EXISTS `activity` (`id` TEXT NOT NULL, `startUtcMs` INTEGER NOT NULL, `sport` TEXT NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`id`))"
            } else {
                e.str("createSql").replace("\${TABLE_NAME}", table)
            }
            val indices = (e["indices"] as? JsonArray).orEmpty().map { it.jsonObject.str("createSql").replace("\${TABLE_NAME}", table) }
            listOf(create) + indices
        }
    }

    private fun JsonObject.str(key: String) = getValue(key).jsonPrimitive.content

    private fun createLegacyDb(version: Int): File {
        val file = File.createTempFile("pulse4-chain-v$version-", ".db").apply { delete() }
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.createStatement().use { st ->
                schemaSql(version).forEach(st::execute)
                st.execute("CREATE TABLE IF NOT EXISTS room_master_table (id INTEGER PRIMARY KEY,identity_hash TEXT)")
                st.execute("INSERT OR REPLACE INTO room_master_table (id,identity_hash) VALUES(42, 'legacy-v$version')")
                // Data, která musí migrace zachovat.
                st.execute("INSERT INTO activity (id, startUtcMs, sport, json) VALUES ('act-1', 1000, 'RUNNING', '{}')")
                st.execute(
                    "INSERT INTO observation (id, provider, accountId, externalId, type, startUtcMs, endUtcMs, value, zoneId, localDate, quality, sourceVersion, deleted, origin) " +
                        "VALUES ('obs-1', 'GARMIN_PERSONAL', 'acc', NULL, 'WEIGHT', 2000, NULL, 72.4, 'Europe/Prague', '2026-12-01', 'OK', 1, 0, NULL)"
                )
                st.execute("INSERT INTO receipt (eventId, contentHash, author, appliedAtMs) VALUES ('ev-1', 'h', 'josef', 3000)")
                st.execute("INSERT INTO received_object (author, objectType, objectId, version, payload) VALUES ('josef', 'daily', '2026-12-01', 4, '{}')")
                st.execute("INSERT INTO setting (`key`, `value`) VALUES ('displayName', 'Test')")
                st.execute("PRAGMA user_version = $version")
            }
        }
        return file
    }

    private fun open(file: File): AppDatabase {
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        return Room.databaseBuilder(ctx, AppDatabase::class.java, file.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .addMigrations(*AppDatabase.ALL_MIGRATIONS)
            .allowMainThreadQueries()
            .build()
    }

    private fun indexNames(file: File): Set<String> =
        DriverManager.getConnection("jdbc:sqlite:${file.absolutePath}").use { c ->
            c.createStatement().use { st ->
                st.executeQuery("SELECT name FROM sqlite_master WHERE type = 'index'").use { rs ->
                    buildSet { while (rs.next()) add(rs.getString(1)) }
                }
            }
        }

    @Test
    fun `every historical version migrates to the current schema and keeps data`() {
        for (from in 1..4) {
            val file = createLegacyDb(from)
            try {
                val db = open(file)
                try {
                    // Otevření spustí migrace a Roomovou validaci schématu; první dotaz ji vynutí.
                    assertEquals("RUNNING", db.activities().get("act-1")?.sport, "v$from: aktivita")
                    assertEquals(72.4, db.observations().latest("WEIGHT")?.value, "v$from: pozorování")
                    assertEquals("h", db.inbox().receiptHash("ev-1"), "v$from: záznam přijetí")
                    assertEquals(4L, db.inbox().version("josef", "daily", "2026-12-01"), "v$from: přijatý objekt")
                    assertEquals("Test", db.settings().get("displayName"), "v$from: nastavení")
                    // Nová tabulka v5 je použitelná.
                    val store = RoomReceiverStore(db)
                    store.removeObject("josef", "daily", "2026-12-01", 7)
                    assertEquals(7L, store.objectVersion("josef", "daily", "2026-12-01"), "v$from: tombstone")
                } finally {
                    db.close()
                }
                val idx = indexNames(file)
                assertTrue("index_receipt_author_appliedAtMs" in idx, "v$from: $idx")
                assertTrue("index_observation_provider_accountId_startUtcMs" in idx, "v$from: $idx")
                assertTrue("index_observation_type_localDate" in idx, "v$from: $idx")
            } finally {
                file.delete()
            }
        }
    }

    @Test
    fun `revoked share stays removed against a late older upsert in Room`() = withJdbcRoomDb { db ->
        val store = RoomReceiverStore(db)
        store.putObject("josef", "daily", "2026-12-01", 2, "{\"v\":2}")
        store.removeObject("josef", "daily", "2026-12-01", 3)
        assertNull(db.inbox().received("josef", "daily", "2026-12-01"))
        // Starší verze (2) nesmí projít kontrolou verze v handleru: objectVersion vrací verzi odebrání.
        assertEquals(3L, store.objectVersion("josef", "daily", "2026-12-01"))
        // Re-grant s vyšší verzí tombstone nahradí.
        store.putObject("josef", "daily", "2026-12-01", 4, "{\"v\":4}")
        assertEquals(4L, store.objectVersion("josef", "daily", "2026-12-01"))
        assertNull(db.inbox().tombstoneVersion("josef", "daily", "2026-12-01"))
    }

    @Test
    fun `maintenance prunes old rows but keeps what still matters`() = withJdbcRoomDb { db ->
        val day = 24L * 3600 * 1000
        val now = 1_000L * day
        db.inbox().insertReceipt(ReceiptRow("old-josef", "h", "josef", now - 400 * day))
        db.inbox().insertReceipt(ReceiptRow("old-eva-latest", "h", "eva", now - 400 * day))
        db.inbox().insertReceipt(ReceiptRow("new-josef", "h", "josef", now - day))
        db.observations().upsert(
            listOf(
                ObservationRow("del-old", "GARMIN_PERSONAL", "a", null, "WEIGHT", now - 4 * 365 * day, null, 1.0, "UTC", "2023-01-01", "OK", 1, true),
                ObservationRow("del-recent", "GARMIN_PERSONAL", "a", null, "WEIGHT", now - 30 * day, null, 1.0, "UTC", "2026-01-01", "OK", 1, true),
                ObservationRow("live-old", "GARMIN_PERSONAL", "a", null, "WEIGHT", now - 4 * 365 * day, null, 1.0, "UTC", "2023-01-02", "OK", 1, false),
            )
        )
        val report = DbMaintenance.run(db, now)
        assertEquals(1, report.receipts)
        assertNull(db.inbox().receiptHash("old-josef"))
        assertEquals("h", db.inbox().receiptHash("old-eva-latest"), "poslední záznam kontaktu zůstává")
        assertEquals(1, report.observations)
        val left = db.observations().ofTypesIncludingDeleted(listOf("WEIGHT"), "2000-01-01", "2999-01-01").map { it.id }.toSet()
        assertEquals(setOf("del-recent", "live-old"), left)
    }

    @Test
    fun `finished outbox items are purged after retention, open ones never`() = withJdbcRoomDb { db ->
        val now = 100L * 24 * 3600 * 1000
        fun row(id: String, state: String, at: Long) = OutboxRow(id, "bob", "k", "daily", id, 1, null, ByteArray(1), at, state, 0, 0, null)
        db.outbox().insert(row("acked-old", "ACKED", now - 8L * 24 * 3600 * 1000))
        db.outbox().insert(row("failed-old", "FAILED_PERMANENT", now - 8L * 24 * 3600 * 1000))
        db.outbox().insert(row("acked-new", "ACKED", now - 3600_000))
        db.outbox().insert(row("queued-old", "QUEUED", now - 30L * 24 * 3600 * 1000))
        assertEquals(2, db.outbox().purgeFinished(now - 7L * 24 * 3600 * 1000))
        assertEquals(setOf("acked-new", "queued-old"), db.outbox().all().map { it.eventId }.toSet())
        assertEquals(setOf("acked-new"), db.outbox().terminalKeys().map { it.eventId }.toSet())
        assertEquals(setOf("queued-old"), app.pulse4.android.data.RoomOutboxStore(db).openItems().map { it.eventId }.toSet())
    }

    @Test
    fun `delivered keys live in their own table and follow identity remap`() = withJdbcRoomDb { db ->
        val dao = db.deliveredKeys()
        dao.insert(app.pulse4.android.data.DeliveredKeyRow("g1", "legacy", "daily/2026-12-01"))
        dao.insert(app.pulse4.android.data.DeliveredKeyRow("g1", "legacy", "daily/2026-12-01"))
        dao.insert(app.pulse4.android.data.DeliveredKeyRow("g1", "lxmf", "daily/2026-12-01"))
        dao.insert(app.pulse4.android.data.DeliveredKeyRow("g1", "legacy", "daily/2026-12-02"))
        assertEquals(3, dao.forGrant("g1").size)
        dao.renameRecipient("legacy", "lxmf")
        dao.deleteForRecipient("legacy")
        assertEquals(setOf("daily/2026-12-01", "daily/2026-12-02"), dao.forGrant("g1").filter { it.recipient == "lxmf" }.map { it.objectKey }.toSet())
        assertEquals(2, dao.forGrant("g1").size)
        dao.deleteForGrant("g1")
        assertTrue(dao.forGrant("g1").isEmpty())
    }

    @Test
    fun `tracks are stored compressed and read back transparently`() = withJdbcRoomDb { db ->
        val json = (0 until 1_000).joinToString(",", "[", "]") { """{"tMs":$it,"lat":50.0,"lon":14.0}""" }
        db.activities().upsertTrack(TrackRow("a1", json))
        assertTrue(db.activities().trackStored("a1")!!.json.startsWith("gz1:"))
        assertEquals(json, db.activities().track("a1")?.json)
    }
}
