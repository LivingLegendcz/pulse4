package app.pulse4.android.ui

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.NewestSharedDays
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.Category
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Ack
import app.pulse4.sync.Kinds
import app.pulse4.sync.MessageBuilder
import app.pulse4.sync.Outcome
import app.pulse4.sync.Receiver
import app.pulse4.sync.Wire
import app.pulse4.ui.GrantEditor
import java.io.File
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.launch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Sdílené aktivity na svém dni (H1-V01) a čerstvost sdílených dat podle dne nejnovějších dat, ne podle posledního
 * přijetí zprávy (H1-V04, H1-V08). Porty `VerifyUiDataH1Test.sharedActivityWithoutExactTimeIsListedOnItsDay`
 * a `ackOfMyOwnMessageIsNotShownAsDataSharedWithMe` na skutečný kód.
 */
class SharedDataFreshnessAppTest {
    private val zone = ZoneId.of("Europe/Prague")
    private val today = LocalDate.of(2026, 3, 20)

    private fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(zone).toInstant().toEpochMilli()

    private fun source(name: String): String {
        val rel = "src/main/kotlin/app/pulse4/android/ui/$name"
        return assertNotNull(listOf(File(rel), File("app/$rel")).firstOrNull { it.isFile }, rel).readText()
    }

    private fun item(key: String, shared: Boolean, startUtcMs: Long?, localDate: String) = UnifiedActivityItem(
        key = key, sport = Sport.RUNNING, title = key, ownerName = if (shared) "Coach" else "Já", isShared = shared,
        startUtcMs = startUtcMs, localDate = localDate, distanceM = 10_000.0, movingTimeS = 3000.0, ascentM = null,
        avgHeartRate = null, maxHeartRate = null,
    )

    private fun defaultShareOf(activity: Activity): ActivityProjection {
        val grant = ShareGrant(
            id = "g", ownerId = "coach", recipients = setOf("me"),
            fields = GrantEditor.defaultFieldsFor(Category.ACTIVITY), // what every editor creates by default
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
        )
        return assertNotNull(ActivityProjector.project(grant, activity, emptyList(), emptyList(), emptyList()))
    }

    private fun run(id: String, day: LocalDate) = Activity(
        id = id, provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, sport = Sport.RUNNING,
        startUtcMs = at(day, 17), zoneId = zone.id, totalTimeS = 3000.0, movingTimeS = 3000.0, distanceM = 10_000.0,
    )

    @Test
    fun sharedActivityWithoutExactTimeIsListedOnItsDay() {
        val p = defaultShareOf(run("coach-run", today.minusDays(1)))
        assertNull(p.startUtcMs, "precondition: default share has no exact time")

        val mine = listOf(
            item("mine-today", false, at(today, 7), today.toString()),
            item("mine-last-week", false, at(today.minusDays(6), 7), today.minusDays(6).toString()),
            item("mine-2019", false, at(LocalDate.of(2019, 5, 1), 7), "2019-05-01"),
        )
        val shared = listOf(item("shared:coach:coach-run", true, p.startUtcMs, p.localDate))
        // The Activities list (mine + shared) and the circle feed (shared + mine) use the same rule.
        for (input in listOf(mine + shared, shared + mine)) {
            assertEquals(
                listOf("mine-today", "shared:coach:coach-run", "mine-last-week", "mine-2019"),
                sortActivitiesNewestFirst(input, zone).map { it.key },
            )
        }
        assertFalse(source("PersonalScreens.kt").contains("sortedByDescending { it.startUtcMs ?: 0L }"))
        assertTrue(source("PersonalScreens.kt").contains("sortActivitiesNewestFirst(mine + shared, viewerZone)"))
        assertTrue(source("GroupsScreen.kt").contains("sortActivitiesNewestFirst(shared + mine, defaultZone)"))
    }

    @Test
    fun ackOfMyOwnMessageIsNotShownAsDataSharedWithMe() = withJdbcRoomDb { db ->
        val pill = source("OuraHorizonComponents.kt")
        assertTrue(pill.contains("rememberSharedFreshness(sl, contact.identity, stripToday)"), "pill reads the shared data, not the receipt log")
        assertTrue(source("SharedFreshness.kt").contains("NewestSharedDays.flow(sl.db, author, today)"))
        assertFalse(pill.contains("lastReceivedFlow(contact.identity)"))

        db.contacts().upsert(ContactRow("coach", "Coach", "", "", 1L))
        val receiver = Receiver(
            selfId = "me",
            store = RoomReceiverStore(db),
            handlers = emptyMap(),
            ackSink = { _, _ -> },
            builder = MessageBuilder("me"),
        )
        val now = 1_770_000_000_000L
        val ack = MessageBuilder("coach").build(
            recipient = "me", kind = Kinds.ACK, objectType = "ack", objectId = "my-event-1", objectVersion = 0L,
            payload = Wire.json.encodeToString(Ack.serializer(), Ack("my-event-1", Ack.Status.ACCEPTED)), nowMs = now,
        )
        assertEquals<Outcome>(Outcome.AckProcessed, receiver.receive("coach", Wire.encode(ack), now), "precondition: the ACK is processed")
        assertNotNull(db.inbox().lastReceived("coach"), "precondition: the ACK is in the replay log")

        assertNull(NewestSharedDays.of(db, "coach", today), "the coach shared nothing; an ACK of my message is not shared data")

        // A daily projection (day in objectId) and a default activity share (day in the payload, no exact time).
        db.inbox().putObject(ReceivedRow("coach", "daily", "2026-03-17", 1L, "{}"))
        assertEquals("2026-03-17", NewestSharedDays.of(db, "coach", today))
        val payload = Wire.json.encodeToString(ActivityProjection.serializer(), defaultShareOf(run("coach-run", today.minusDays(1))))
        db.inbox().putObject(ReceivedRow("coach", "activity", "coach-run", 1L, payload))
        assertEquals("2026-03-19", NewestSharedDays.of(db, "coach", today))

        // Another author's data and rows that carry no ISO day do not count.
        db.inbox().putObject(ReceivedRow("other", "daily", "2026-03-20", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "daily", "summary-v1", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "activity", "broken", 1L, """{"localDate":"soon"}"""))
        assertEquals("2026-03-19", NewestSharedDays.of(db, "coach", today))

        // Removing all shared data brings the pill back to "Zatím nic nesdílí".
        db.inbox().removeAllFrom("coach")
        assertNull(NewestSharedDays.of(db, "coach", today))
    }

    private fun activityPayload(id: String, day: LocalDate): String =
        Wire.json.encodeToString(ActivityProjection.serializer(), defaultShareOf(run(id, day)))

    /**
     * Review of H1-V04: the newest day was a plain MAX over everything the contact sent. One record with a wrong
     * date (a watch set to next year) then read "Data z dneška · OK" for good and hid that the contact went quiet.
     */
    @Test
    fun aDateThatCannotBeTrueDoesNotHideThatTheContactWentQuiet() = withJdbcRoomDb { db ->
        db.inbox().putObject(ReceivedRow("coach", "daily", today.minusDays(10).toString(), 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "daily", "2099-01-01", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "activity", "future-run", 1L, activityPayload("future-run", today.plusDays(30))))
        assertEquals(today.minusDays(10).toString(), NewestSharedDays.of(db, "coach", today))
        assertEquals(
            app.pulse4.ui.SharedDataFreshness.Level.STALE,
            app.pulse4.ui.SharedDataFreshness.of(NewestSharedDays.of(db, "coach", today), today, app.pulse4.ui.Fmt(zone)).level,
        )
        // A contact east of me can be up to two calendar days ahead; that is real data.
        db.inbox().putObject(ReceivedRow("coach", "activity", "tokyo-run", 1L, activityPayload("tokyo-run", today.plusDays(1))))
        assertEquals(today.plusDays(1).toString(), NewestSharedDays.of(db, "coach", today))
        db.inbox().putObject(ReceivedRow("coach", "daily", today.plusDays(2).toString(), 1L, "{}"))
        assertEquals(today.plusDays(2).toString(), NewestSharedDays.of(db, "coach", today))
        // The wrong date stops being wrong when its day comes.
        assertEquals("2099-01-01", NewestSharedDays.of(db, "coach", LocalDate.of(2099, 1, 1)))

        // An id that looks like a day but is not a date does not stand in front of real days.
        db.inbox().putObject(ReceivedRow("quiet", "daily", "2026-02-31", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("quiet", "daily", "2026-02-27", 1L, "{}"))
        assertEquals("2026-02-27", NewestSharedDays.of(db, "quiet", today))
    }

    /** The day of an activity is remembered by object version, and the memory follows what is in the database. */
    @Test
    fun newestDayFollowsChangedRemovedAndReturnedActivities() = withJdbcRoomDb { db ->
        db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 1L, activityPayload("run-1", today.minusDays(5))))
        db.inbox().putObject(ReceivedRow("coach", "activity", "run-2", 1L, activityPayload("run-2", today.minusDays(3))))
        assertEquals(today.minusDays(3).toString(), NewestSharedDays.of(db, "coach", today))
        // The sender corrects run-1 (a new version of the same object) to a later day.
        db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 2L, activityPayload("run-1", today.minusDays(1))))
        assertEquals(today.minusDays(1).toString(), NewestSharedDays.of(db, "coach", today))
        // Sharing of run-1 ends.
        db.inbox().removeObject("coach", "activity", "run-1")
        assertEquals(today.minusDays(3).toString(), NewestSharedDays.of(db, "coach", today))
        // When it is shared again, its day is read again.
        db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 2L, activityPayload("run-1", today.minusDays(2))))
        assertEquals(today.minusDays(2).toString(), NewestSharedDays.of(db, "coach", today))
        // A payload written in another JSON layout counts with the day the activity list decodes from it.
        db.inbox().putObject(
            ReceivedRow("coach", "activity", "spaced", 1L, """{ "activityId": "spaced", "sport": "RUNNING", "localDate": "$today" }"""),
        )
        assertEquals(today.toString(), NewestSharedDays.of(db, "coach", today))
        // More activities than one query takes ids for.
        val bulkPayload = activityPayload("bulk", today.minusDays(4))
        (1..620).forEach { db.inbox().putObject(ReceivedRow("bulk", "activity", "bulk-$it", 1L, bulkPayload)) }
        db.inbox().putObject(ReceivedRow("bulk", "activity", "bulk-newest", 1L, activityPayload("bulk-newest", today.minusDays(1))))
        assertEquals(today.minusDays(1).toString(), NewestSharedDays.of(db, "bulk", today))
    }

    /** What is remembered belongs to one open database: another one (restore, erased data) starts clean. */
    @Test
    fun rememberedDaysDoNotLeakIntoAnotherDatabase() {
        withJdbcRoomDb { db ->
            db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 1L, activityPayload("run-1", today.minusDays(1))))
            assertEquals(today.minusDays(1).toString(), NewestSharedDays.of(db, "coach", today))
        }
        withJdbcRoomDb { db ->
            db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 1L, activityPayload("run-1", today.minusDays(8))))
            assertEquals(today.minusDays(8).toString(), NewestSharedDays.of(db, "coach", today))
        }
    }

    /** The flow recomputes after every write to the received objects and stays quiet when the day is the same. */
    @Test
    fun newestDayFlowFollowsTheInbox() = withJdbcRoomDb { db ->
        kotlinx.coroutines.runBlocking {
            val seen = kotlinx.coroutines.channels.Channel<String?>(kotlinx.coroutines.channels.Channel.UNLIMITED)
            val job = launch(kotlinx.coroutines.Dispatchers.Default) { NewestSharedDays.flow(db, "coach", today).collect { seen.send(it) } }
            try {
                kotlinx.coroutines.withTimeout(20_000) {
                    assertNull(seen.receive(), "nothing shared yet")
                    db.inbox().putObject(ReceivedRow("coach", "daily", today.minusDays(2).toString(), 1L, "{}"))
                    assertEquals(today.minusDays(2).toString(), seen.receive())
                    db.inbox().putObject(ReceivedRow("coach", "activity", "run-1", 1L, activityPayload("run-1", today)))
                    assertEquals(today.toString(), seen.receive())
                    // An older day arrives: the newest day is unchanged, so nothing new is emitted before the removal.
                    db.inbox().putObject(ReceivedRow("coach", "daily", today.minusDays(6).toString(), 1L, "{}"))
                    db.inbox().removeAllFrom("coach")
                    assertNull(seen.receive())
                }
            } finally {
                job.cancel()
            }
        }
    }

    /**
     * Sdílená aktivita: stoupání v detailu je souhrn odesílatele (skutečný loader), ze zředěných sdílených grafů se
     * nepočítá ani pro výběr úseku; chybějící stoupání ve srovnání je pomlčka, ne „+0 m“ (ActivityClimb).
     */
    @Test
    fun sharedActivityDetailTakesTheClimbFromTheSenderSummary() = withJdbcRoomDb { db ->
        val grant = ShareGrant(
            id = "g", ownerId = "coach", recipients = setOf("me"),
            fields = GrantEditor.defaultFieldsFor(Category.ACTIVITY) + app.pulse4.sharing.Field.ACT_CHARTS,
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
        )
        val start = at(today.minusDays(1), 17)
        val track = (0..3600).map { s ->
            val phase = s % 30
            app.pulse4.domain.TrackPoint(tMs = start + s * 1000L, elevationM = 300.0 + if (phase < 15) phase * 0.4 else (30 - phase) * 0.4)
        }
        val p = assertNotNull(ActivityProjector.project(grant, run("coach-run", today.minusDays(1)).copy(ascentM = 384.0), track, emptyList(), emptyList()))
        db.inbox().putObject(ReceivedRow("coach", "activity", "coach-run", 1L, Wire.json.encodeToString(ActivityProjection.serializer(), p)))
        val ctx = object : android.content.ContextWrapper(null) {
            override fun getApplicationContext(): android.content.Context = this
        }
        val loaded = assertNotNull(loadUnifiedActivity(app.pulse4.android.di.ServiceLocator(ctx, dbOverride = db), "shared:coach:coach-run"))
        assertTrue(loaded.isShared && loaded.track.isNotEmpty())
        assertEquals(384.0, loaded.ascentM)

        val detail = source("PersonalScreens.kt")
        assertTrue(
            detail.contains(
                "app.pulse4.ui.ActivityClimb.of(act.isShared, range != null, track.isNotEmpty(), summary.ascentM, summary.descentM, act.ascentM, dom?.descentM)",
            ),
        )
        assertFalse(detail.contains("val descent = dom?.descentM ?: summary.descentM"))
        assertFalse(detail.contains("fmt.elevation(it.ascentM ?: 0.0)"))
        assertFalse(detail.contains("\"+${'$'}{fmt.elevation(summary.ascentM)} / -${'$'}{fmt.elevation(summary.descentM)}\""))
    }

    @Test
    fun incomingTabAndCircleLeaderboardShowTheDayOfTheData() {
        val overview = source("SharingOverviewScreen.kt")
        assertTrue(overview.contains("app.pulse4.ui.SharedDataFreshness.of(newestDay, today, fmt)"))
        assertTrue(overview.contains("produceState(app.pulse4.ui.SharedDataFreshness.LOADING, authorDaily, authorActs, today, fmt)"))
        assertFalse(overview.contains("Text(stringResource(R.string.ui_aktivni_prijem)"), "no \"Aktivní příjem\" for every author")
        val groups = source("GroupsScreen.kt")
        assertTrue(groups.contains("CircleLeaderboard.build(datesAxis, members, ranked = isRanked, lowerIsBetter = activeField == Field.HR_DAILY)"))
        assertTrue(groups.contains("CircleLeaderboard.memberStatus(entry, isMe, windowDays, fmt)"))
        assertFalse(groups.contains("Čeká na sdílená P2P data"))
        assertFalse(groups.contains("val latestVal = finiteVals.lastOrNull()"))
    }
}
