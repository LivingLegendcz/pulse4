package app.pulse4.android.ui

import app.pulse4.android.data.ContactRow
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
        assertTrue(pill.contains("sl.db.inbox().newestSharedDayFlow(contact.identity)"), "pill reads the inbox, not the receipt log")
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

        assertNull(db.inbox().newestSharedDay("coach"), "the coach shared nothing; an ACK of my message is not shared data")

        // A daily projection (day in objectId) and a default activity share (day in the payload, no exact time).
        db.inbox().putObject(ReceivedRow("coach", "daily", "2026-03-17", 1L, "{}"))
        assertEquals("2026-03-17", db.inbox().newestSharedDay("coach"))
        val payload = Wire.json.encodeToString(ActivityProjection.serializer(), defaultShareOf(run("coach-run", today.minusDays(1))))
        db.inbox().putObject(ReceivedRow("coach", "activity", "coach-run", 1L, payload))
        assertEquals("2026-03-19", db.inbox().newestSharedDay("coach"))

        // Another author's data and rows that carry no ISO day do not count.
        db.inbox().putObject(ReceivedRow("other", "daily", "2026-03-20", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "daily", "summary-v1", 1L, "{}"))
        db.inbox().putObject(ReceivedRow("coach", "activity", "broken", 1L, "{\"localDate\":\"soon\"}"))
        assertEquals("2026-03-19", db.inbox().newestSharedDay("coach"))

        // Removing all shared data brings the pill back to "Zatím nic nesdílí".
        db.inbox().removeAllFrom("coach")
        assertNull(db.inbox().newestSharedDay("coach"))
    }

    @Test
    fun incomingTabAndCircleLeaderboardShowTheDayOfTheData() {
        val overview = source("SharingOverviewScreen.kt")
        assertTrue(overview.contains("app.pulse4.ui.SharedDataFreshness.of(newestDay, today, fmt)"))
        assertFalse(overview.contains("Text(stringResource(R.string.ui_aktivni_prijem)"), "no \"Aktivní příjem\" for every author")
        val groups = source("GroupsScreen.kt")
        assertTrue(groups.contains("CircleLeaderboard.build(datesAxis, members, ranked = isRanked, lowerIsBetter = activeField == Field.HR_DAILY)"))
        assertTrue(groups.contains("CircleLeaderboard.memberStatus(entry, isMe, windowDays, fmt)"))
        assertFalse(groups.contains("Čeká na sdílená P2P data"))
        assertFalse(groups.contains("val latestVal = finiteVals.lastOrNull()"))
    }
}
