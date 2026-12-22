package app.pulse4.android.backup

import androidx.room.useReaderConnection
import app.pulse4.android.backup.BackupFixtures.FAST_ITERATIONS
import app.pulse4.android.backup.BackupFixtures.pass
import app.pulse4.android.backup.BackupFixtures.restoreBlob
import app.pulse4.android.backup.BackupFixtures.service
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.OutboxRow
import app.pulse4.android.data.Settings
import app.pulse4.android.di.BackupContent
import app.pulse4.android.di.BackupService
import app.pulse4.android.di.SharePhone
import app.pulse4.android.di.SharePhones
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.sharing.Field
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Kinds
import java.time.LocalDate
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Obnova zálohy do telefonu, který právě sdílí (g-backup × a-sync). Plánovač sdílení přepočítává jen dny, které mu
 * nahlásí evidence změn; obnova zapisuje vlastní cestou (vkládá jen chybějící řádky a uplatňuje vyloučení), a přesto
 * se o jejích změnách musí příjemci dozvědět stejně jako o změnách z importu.
 */
class BackupRestoreSharingTest {
    private val phones = SharePhones()
    private val owner = "aa00aa00aa00aa00aa00aa00aa00aa00"
    private val coach = "cc00cc00cc00cc00cc00cc00cc00cc00"

    @AfterTest
    fun tearDown() = phones.close()

    private fun sharingPhone(): SharePhone = phones.phone(owner, coach).also { phone ->
        phone.share.saveGrantWithPolicy(
            ShareGrant(
                id = "g1", ownerId = owner, recipients = setOf(coach), fields = setOf(Field.WEIGHT),
                scope = TimeScope.continuousFrom(phone.today.minusDays(10)), createdAtMs = 1L,
            ),
        ).getOrThrow()
    }

    private fun SharePhone.restore(blob: ByteArray) =
        BackupService(dbProvider = { db }, settings = { settings }, iterations = FAST_ITERATIONS).restoreBlob(blob)

    private fun SharePhone.kindsFor(day: LocalDate): List<String> =
        rowsTo(coach, day.toString()).sortedBy(OutboxRow::objectVersion).map(OutboxRow::kind)

    @Test
    fun `tables the app creates outside the Room schema are classified for the backup as well`() {
        val phone = sharingPhone()
        phone.share.planAndEnqueue(System.currentTimeMillis())
        val tables = runBlocking {
            phone.db.useReaderConnection { conn ->
                conn.usePrepared("SELECT name FROM sqlite_master WHERE type = 'table'") { st -> buildSet { while (st.step()) add(st.getText(0)) } }
            }
        }
        val internal = tables.filter { it.startsWith("sqlite_") || it == "room_master_table" || it == "android_metadata" }.toSet()
        assertTrue(BackupContent.excludedRawTables.keys.all { it in tables }, "precondition: the planner has created its own table ($tables)")
        assertEquals(
            emptySet(),
            tables - internal - BackupContent.exportedTables.keys - BackupContent.excludedTables.keys - BackupContent.excludedRawTables.keys,
            "tabulka mimo schéma Room není zařazená: přidejte ji s důvodem do BackupContent.excludedRawTables",
        )
    }

    @Test
    fun `a day restored from a backup reaches the recipient of a running share`() {
        val phone = sharingPhone()
        val recent = phone.today.minusDays(1)
        val older = phone.today.minusDays(4)
        phone.putWeights(phone.weight("w-recent", recent, 80.0))
        val now = System.currentTimeMillis()
        assertEquals(1, phone.share.planAndEnqueue(now))
        phone.ackAllTo(coach, now)
        assertEquals(0, phone.share.planAndEnqueue(now + 30_000), "precondition: nothing changed, nothing is planned")

        // Záloha ze starého telefonu nese den, který v tomto telefonu chybí.
        val blob = withJdbcRoomDb { old ->
            old.observations().upsert(listOf(phone.weight("w-older", older, 81.5)))
            service(old).export(pass)
        }
        assertEquals(1, phone.restore(blob).observations)

        assertEquals(1, phone.share.planAndEnqueue(now + 60_000), "the restored day is planned without a full replan being asked for")
        assertEquals(listOf(Kinds.PROJECTION_UPSERT), phone.kindsFor(older))
    }

    @Test
    fun `a weighing excluded in the backup is taken back from the recipient who already has it`() {
        val phone = sharingPhone()
        val day = phone.today.minusDays(2)
        phone.putWeights(phone.weight("w-child", day, 24.6))
        val now = System.currentTimeMillis()
        assertEquals(1, phone.share.planAndEnqueue(now))
        phone.ackAllTo(coach, now)

        // Na starém telefonu uživatel totéž vážení označil jako cizí; záloha nese vyloučení a obnova ho uplatní.
        val blob = withJdbcRoomDb { old ->
            old.observations().upsert(listOf(phone.weight("w-child", day, 24.6).copy(deleted = true)))
            old.exclusions().put(ExcludedRow("w-child", now))
            service(old).export(pass)
        }
        phone.restore(blob)
        assertTrue(phone.db.observations().byIds(listOf("w-child")).single().deleted, "precondition: the restore applied the exclusion")

        assertEquals(1, phone.share.planAndEnqueue(now + 60_000))
        assertEquals(listOf(Kinds.PROJECTION_UPSERT, Kinds.PROJECTION_REMOVE), phone.kindsFor(day))
    }

    @Test
    fun `privacy zones restored from a backup are applied to tracks that are already shared`() {
        val phone = phones.phone(owner, coach)
        phone.share.saveGrantWithPolicy(
            ShareGrant(
                id = "g1", ownerId = owner, recipients = setOf(coach), fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE),
                scope = TimeScope.continuousFrom(phone.today.minusDays(10)), createdAtMs = 1L,
            ),
        ).getOrThrow()
        val start = phone.today.minusDays(1).atTime(8, 0).atZone(phone.zone).toInstant().toEpochMilli()
        val track = (0 until 120).map { i -> app.pulse4.domain.TrackPoint(tMs = start + i * 5_000L, lat = 50.0875 + i * 2e-4, lon = 14.4213) }
        phone.putActivity("run-1", start, track)
        val now = System.currentTimeMillis()
        assertTrue(phone.share.planAndEnqueue(now) > 0)
        phone.ackAllTo(coach, now)
        assertEquals(0, phone.share.planAndEnqueue(now + 30_000), "precondition: nothing changed, nothing is planned")
        val before = phone.rowsTo(coach, "run-1").size

        // Zóna kolem začátku trasy přijde až ze zálohy starého telefonu.
        val blob = withJdbcRoomDb { old ->
            Settings(old).privacyZones = listOf(PrivacyZone(50.0875, 14.4213, 300.0))
            service(old).export(pass)
        }
        assertEquals(1, phone.restore(blob).preferences)
        assertTrue(phone.settings.privacyZones.single().isCloaked, "precondition: the running app sees the restored zone")

        assertTrue(phone.share.planAndEnqueue(now + 60_000) > 0, "restored zones change what may be shared, so the track is planned again")
        assertTrue(phone.rowsTo(coach, "run-1").size > before, "the recipient gets the track again, now cut by the zone")
    }
}
