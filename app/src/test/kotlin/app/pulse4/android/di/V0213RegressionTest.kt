package app.pulse4.android.di

import android.content.ContextWrapper
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.data.RoomSentLedger
import app.pulse4.android.data.Settings
import app.pulse4.android.ui.OuraPillar
import app.pulse4.android.ui.OuraRating
import app.pulse4.android.ui.OuraScoreCalculator
import app.pulse4.android.ui.getMetricUiConfig
import app.pulse4.android.ui.isDateInMetricsWindow
import app.pulse4.android.ui.metricsPeriodLabel
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.sharing.AgeState
import app.pulse4.sharing.CircleAdminPolicy
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.AckSink
import app.pulse4.sync.DeliveryState
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.OutboxItem
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire
import app.pulse4.ui.Fmt
import app.pulse4.ui.MetricSeries
import app.pulse4.ui.UnitSystem
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class V0213RegressionTest {
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()
    private val now = 1_760_000_000_000L

    @AfterTest
    fun tearDown() {
        for ((db, file) in openDbs) {
            runCatching { db.close() }
            runCatching { file.delete() }
        }
        openDbs.clear()
    }

    private fun openTestDb(): AppDatabase {
        val file = File.createTempFile("pulse4-v0213-", ".db")
        file.delete()
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val db = Room.databaseBuilder(ctx, AppDatabase::class.java, file.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .allowMainThreadQueries()
            .build()
        openDbs += db to file
        return db
    }

    private fun createShareService(
        db: AppDatabase,
        selfId: String,
        removedContacts: MutableList<String> = mutableListOf(),
    ): Triple<ShareService, OutboxManager, Settings> {
        val settings = Settings(db)
        val outbox = OutboxManager(RoomOutboxStore(db))
        val ledger = RoomSentLedger(db)
        val service = ShareService(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(settings),
            outbox = outbox,
            sentLedger = ledger,
            recordSent = { r, k, v, h -> ledger.record(r, k, v, h) },
            selfIdProvider = { selfId },
            signDetached = { ByteArray(64) { 1 } },
            onRemoveContact = { removedContacts += it },
        )
        return Triple(service, outbox, settings)
    }

    @Test
    fun `3D body playback date window matches exact Metrics daysCount boundaries`() {
        val today = LocalDate.of(2026, 12, 1)
        // 7-day window is [2026-11-25, 2026-12-01] inclusive
        assertTrue(isDateInMetricsWindow("2026-12-01", today, 7))
        assertTrue(isDateInMetricsWindow("2026-11-25", today, 7))
        assertFalse(isDateInMetricsWindow("2026-11-24", today, 7))
        assertFalse(isDateInMetricsWindow("2026-12-02", today, 7))
        assertFalse(isDateInMetricsWindow(null, today, 7))
        assertFalse(isDateInMetricsWindow("not-a-date", today, 7))

        assertEquals("7 dní", metricsPeriodLabel(7))
        assertEquals("30 dní", metricsPeriodLabel(30))
        assertEquals("1 rok", metricsPeriodLabel(365))
    }

    @Test
    fun `A5-4 A5-5 A5-12 AFib has dedicated warning label, ECG disclaimer is truthful, and body fat picks latest non-null`() {
        val today = LocalDate.of(2026, 12, 1)
        val fatObs = MetricObservation(
            id = "fat-1",
            provider = Provider.WITHINGS_API,
            accountId = "1",
            externalId = "fat-1",
            type = MetricType.BODY_FAT,
            startUtcMs = now - 3 * 86_400_000L,
            endUtcMs = null,
            value = 18.4,
            zoneId = "Europe/Prague",
            localDate = "2026-11-28",
            quality = Quality.OK,
        )
        val afibObs = MetricObservation(
            id = "ecg-1",
            provider = Provider.WITHINGS_API,
            accountId = "1",
            externalId = "ecg-1",
            type = MetricType.ECG_AFIB,
            startUtcMs = now,
            endUtcMs = null,
            value = 1.0,
            zoneId = "Europe/Prague",
            localDate = "2026-12-01",
            quality = Quality.OK,
        )
        val series = mapOf(
            MetricType.BODY_FAT to MetricSeries.build(MetricType.BODY_FAT, listOf(fatObs), today, 14)
        )
        val pillars = OuraScoreCalculator.calculate(
            seriesByType = series,
            todaySleepScore = null,
            latestWeightObs = null,
            latestEcgObs = afibObs,
            fmt = Fmt(zone = ZoneId.of("Europe/Prague"), units = UnitSystem.METRIC),
            todayActivities = emptyList(),
        )
        val body = assertNotNull(pillars[OuraPillar.BODY])
        assertEquals(OuraRating.NO_DATA, body.rating)
        assertEquals("EKG: proberte s lékařem", body.ratingLabel)
        assertTrue(body.narrative.contains("AFib"))
        assertTrue(body.narrative.contains("lékař"))
        assertTrue(body.deltaLabel.contains("18"))

        val ecgText = getMetricUiConfig(MetricType.ECG).explanation
        assertFalse(ecgText.contains("vylučuje fibrilaci", ignoreCase = true))
        assertTrue(ecgText.contains("nenahrazuje lékařské", ignoreCase = true))
    }

    @Test
    fun `A5-9 deleteContact revokes grants, narrows shared grants, updates groups, cancels outbox and blocks verified guardian removal`() {
        val db = openTestDb()
        val removedCallbacks = mutableListOf<String>()
        val (share, outbox, _) = createShareService(db, selfId = "alice", removedContacts = removedCallbacks)
        share.declareAge(AgeState.ADULT, now)

        db.contacts().upsert(ContactRow("bob", "Bob", "pubB", "FP-B", now))
        db.contacts().upsert(ContactRow("carol", "Carol", "pubC", "FP-C", now))
        db.inbox().putObject(ReceivedRow("bob", "daily", "2026-12-01", 1, "{}"))

        val scope = TimeScope.from(LocalDate.of(2026, 1, 1))
        val gSingle = ShareGrant(id = "g1", ownerId = "alice", recipients = setOf("bob"), fields = setOf(Field.WEIGHT), scope = scope, createdAtMs = now)
        val gMulti = ShareGrant(id = "g2", ownerId = "alice", recipients = setOf("bob", "carol"), fields = setOf(Field.HRV_DAILY), scope = scope, createdAtMs = now)
        assertTrue(share.saveGrantWithPolicy(gSingle).isSuccess)
        assertTrue(share.saveGrantWithPolicy(gMulti).isSuccess)

        val circle = Group("grp-1", "Runners", "alice", "alice", setOf("alice", "bob", "carol"), 1)
        share.saveGroup(circle)

        val msg = MessageBuilder("alice").build("bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-01", 1, "{}", now)
        outbox.enqueue(OutboxItem(msg.envelope.eventId, "bob", Kinds.PROJECTION_UPSERT, "daily", "2026-12-01", 1, "g1", Wire.encode(msg), now))

        val summary = share.deleteContact("bob", now + 1000L).getOrThrow()
        assertEquals(1, summary.revokedGrants)
        assertEquals(1, summary.narrowedGrants)
        assertEquals(1, summary.updatedGroups)
        assertTrue(summary.cancelledOutbox >= 1)
        assertNull(db.contacts().get("bob"))
        assertTrue(db.inbox().allReceivedNow().none { it.author == "bob" })
        assertFalse(share.grants().first { it.id == "g1" }.active)
        assertEquals(setOf("carol"), share.grants().first { it.id == "g2" }.recipients)
        assertEquals(setOf("alice", "carol"), share.groups()["grp-1"]!!.members)
        assertEquals(listOf("bob"), removedCallbacks)
        assertEquals(DeliveryState.CANCELLED, DeliveryState.valueOf(db.outbox().find(msg.envelope.eventId)!!.state))

        // Child cannot delete a VERIFIED guardian
        val childDb = openTestDb()
        val (childShare, _, _) = createShareService(childDb, selfId = "kid")
        childDb.contacts().upsert(ContactRow("parent", "Parent", "pubP", "FP-P", now))
        val verifiedLink = FamilyLink(
            id = "link-1",
            parentId = "parent",
            childId = "kid",
            initiatorId = "parent",
            status = FamilyLinkStatus.VERIFIED,
            childAgeProfile = app.pulse4.sharing.AgeProfile.MINOR,
            createdAtMs = now,
            version = 2,
        )
        childDb.familyLinks().upsert(
            FamilyLinkRow(verifiedLink.id, verifiedLink.parentId, verifiedLink.childId, verifiedLink.status.name, verifiedLink.version, Wire.json.encodeToString(FamilyLink.serializer(), verifiedLink))
        )
        val blocked = childShare.deleteContact("parent", now + 2000L)
        assertTrue(blocked.isFailure)
        assertNotNull(childDb.contacts().get("parent"))
    }

    @Test
    fun `A5-10 production ADMIN_HANDOVER_REQUEST and ADMIN_HANDOVER_ACCEPT handlers validate authority, payload and minor gate`() {
        val db = openTestDb()
        val (share, _, _) = createShareService(db, selfId = "bob")
        share.declareAge(AgeState.ADULT, now)
        db.contacts().upsert(ContactRow("alice", "Alice", "pubA", "FP-A", now))
        db.contacts().upsert(ContactRow("carol", "Carol", "pubC", "FP-C", now))
        val handlers = buildAdminHandoverHandlers(RoomPulseDataAccess(db), share)
        val acks = mutableListOf<Ack>()
        val receiver = Receiver(
            selfId = "bob",
            store = RoomReceiverStore(db),
            handlers = handlers,
            ackSink = AckSink { _, ack -> acks += ack },
            builder = MessageBuilder("bob"),
        )

        val initialGroup = Group("grp-h", "Team", "alice", "alice", setOf("alice", "bob", "carol"), 1)
        share.saveGroup(initialGroup)

        // 1. Non-admin ("carol") cannot initiate handover
        val badHandover = CircleAdminPolicy.initiateHandover(initialGroup.copy(adminId = "carol", admins = setOf("carol")), "carol", "bob", now)!!
        val badMsg = MessageBuilder("carol").build("bob", Kinds.ADMIN_HANDOVER_REQUEST, "group", "grp-h", badHandover.version, Wire.json.encodeToString(Group.serializer(), badHandover), now)
        val badRes = receiver.receive("carol", Wire.encode(badMsg), now)
        assertTrue(badRes is Outcome.Rejected && badRes.reason == RejectReason.NOT_PERMITTED)

        // 2. Valid admin ("alice") initiates handover -> group updated + PENDING request stored
        val reqGroup = CircleAdminPolicy.initiateHandover(initialGroup, "alice", "bob", now)!!
        val reqMsg = MessageBuilder("alice").build("bob", Kinds.ADMIN_HANDOVER_REQUEST, "group", "grp-h", reqGroup.version, Wire.json.encodeToString(Group.serializer(), reqGroup), now)
        val reqRes = receiver.receive("alice", Wire.encode(reqMsg), now)
        assertTrue(reqRes is Outcome.Applied)
        assertNotNull(db.pendingRequests().get("handover-grp-h"))
        assertEquals("PENDING", db.pendingRequests().get("handover-grp-h")!!.status)

        // 3. Unauthorized member ("carol") cannot ACCEPT handover targeted at "bob"
        val forgedAccept = CircleAdminPolicy.acceptHandover(reqGroup, "bob", now + 1000L, removeInitiator = false)!!
        val forgedMsg = MessageBuilder("carol").build("bob", Kinds.ADMIN_HANDOVER_ACCEPT, "group", "grp-h", forgedAccept.version, Wire.json.encodeToString(Group.serializer(), forgedAccept), now + 1000L)
        val forgedRes = receiver.receive("carol", Wire.encode(forgedMsg), now + 1000L)
        assertTrue(forgedRes is Outcome.Rejected && forgedRes.reason == RejectReason.NOT_PERMITTED)

        // 4. Target member ("bob") accepts handover on alice's device -> APPLIED and handover cleared
        val aliceDb = openTestDb()
        val (aliceShare, _, _) = createShareService(aliceDb, selfId = "alice")
        aliceShare.declareAge(AgeState.ADULT, now)
        aliceDb.contacts().upsert(ContactRow("bob", "Bob", "pubB", "FP-B", now))
        aliceShare.saveGroup(reqGroup)
        val aliceReceiver = Receiver(
            selfId = "alice",
            store = RoomReceiverStore(aliceDb),
            handlers = buildAdminHandoverHandlers(RoomPulseDataAccess(aliceDb), aliceShare),
            ackSink = AckSink { _, _ -> },
            builder = MessageBuilder("alice"),
        )
        val acceptMsg = MessageBuilder("bob").build("alice", Kinds.ADMIN_HANDOVER_ACCEPT, "group", "grp-h", forgedAccept.version, Wire.json.encodeToString(Group.serializer(), forgedAccept), now + 2000L)
        val acceptRes = aliceReceiver.receive("bob", Wire.encode(acceptMsg), now + 2000L)
        assertTrue(acceptRes is Outcome.Applied)
        val updatedGroup = assertNotNull(aliceShare.groups()["grp-h"])
        assertTrue("bob" in updatedGroup.effectiveAdmins)
        assertNull(updatedGroup.pendingAdminHandover)
    }
}
