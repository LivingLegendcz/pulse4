package app.pulse4.ui

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.ActivityProjector
import app.pulse4.sharing.Category
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.TimeScope
import app.pulse4.sync.Wire
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Pořadí sdílených aktivit, čerstvost sdílených dat a žebříček kruhu (H1-V01, H1-V04, H1-V08). */
class SharingAndCircleViewsTest {
    private val prague = ZoneId.of("Europe/Prague")
    private val fmt = Fmt(prague, clock = Clock.fixed(Instant.parse("2026-03-20T12:00:00Z"), ZoneId.of("UTC")))
    private val today = LocalDate.of(2026, 3, 20)

    private data class Row(val key: String, val startUtcMs: Long?, val localDate: String?)

    private fun at(d: LocalDate, h: Int) = d.atTime(h, 0).atZone(prague).toInstant().toEpochMilli()

    // ------------------------------------------------------------------ H1-V01

    @Test
    fun `a shared activity without exact time is listed on its day`() {
        // Real projection with the default activity fields: the day is shared, the start time is not.
        val coachRun = Activity(
            id = "coach-run", provider = Provider.GARMIN_PERSONAL, accountId = "acc", externalId = null, sport = Sport.RUNNING,
            startUtcMs = at(today.minusDays(1), 17), zoneId = prague.id, totalTimeS = 3000.0, movingTimeS = 3000.0, distanceM = 10_000.0,
        )
        val grant = ShareGrant(
            id = "g", ownerId = "coach", recipients = setOf("me"),
            fields = GrantEditor.defaultFieldsFor(Category.ACTIVITY),
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)), createdAtMs = 1L,
        )
        val p = assertNotNull(ActivityProjector.project(grant, coachRun, emptyList(), emptyList(), emptyList()))
        assertNull(p.startUtcMs, "precondition: the default share has no exact time")

        val rows = listOf(
            Row("mine-2019", at(LocalDate.of(2019, 5, 1), 7), "2019-05-01"),
            Row("shared:coach:coach-run", p.startUtcMs, p.localDate),
            Row("mine-last-week", at(today.minusDays(6), 7), today.minusDays(6).toString()),
            Row("mine-today", at(today, 7), today.toString()),
        )
        val sorted = ActivityOrdering.newestFirst(rows, prague, { it.startUtcMs }, { it.localDate }, { it.key })
        assertEquals(listOf("mine-today", "shared:coach:coach-run", "mine-last-week", "mine-2019"), sorted.map { it.key })
    }

    @Test
    fun `an activity without time sits at noon of its day and ties are stable`() {
        val rows = listOf(
            Row("b-shared", null, "2026-03-19"),
            Row("no-date", null, null),
            Row("evening", at(LocalDate.of(2026, 3, 19), 18), "2026-03-19"),
            Row("a-shared", null, "2026-03-19"),
            Row("morning", at(LocalDate.of(2026, 3, 19), 7), "2026-03-19"),
        )
        val sorted = ActivityOrdering.newestFirst(rows, prague, { it.startUtcMs }, { it.localDate }, { it.key })
        assertEquals(listOf("evening", "a-shared", "b-shared", "morning", "no-date"), sorted.map { it.key })
        assertEquals(Long.MIN_VALUE, ActivityOrdering.sortKey(null, "garbage", prague))
    }

    // ------------------------------------------------------------------ H1-V04, H1-V08: freshness of shared data

    @Test
    fun `freshness comes from the day of the newest shared data`() {
        assertEquals(SharedDataFreshness.Label("Zatím nic nesdílí", "—", SharedDataFreshness.Level.NONE), SharedDataFreshness.of(null, today, fmt))
        assertEquals(SharedDataFreshness.Label("Data z dneška", "OK", SharedDataFreshness.Level.FRESH), SharedDataFreshness.of("2026-03-20", today, fmt))
        assertEquals(SharedDataFreshness.Label("Data ze včerejška", "OK", SharedDataFreshness.Level.FRESH), SharedDataFreshness.of("2026-03-19", today, fmt))
        assertEquals(SharedDataFreshness.Label("Poslední data 17. 3.", "3 d", SharedDataFreshness.Level.RECENT), SharedDataFreshness.of("2026-03-17", today, fmt))
        assertEquals(SharedDataFreshness.Label("Poslední data 13. 3.", "7 d", SharedDataFreshness.Level.STALE), SharedDataFreshness.of("2026-03-13", today, fmt))
        assertEquals("Poslední data 20. 12. 2025", SharedDataFreshness.of("2025-12-20", today, fmt).text)
        // A day ahead of mine (the contact lives east of me) is today's data, not a negative age.
        assertEquals(SharedDataFreshness.Level.FRESH, SharedDataFreshness.of("2026-03-21", today, fmt).level)
    }

    @Test
    fun `the day of a shared activity is read from the payload the sender encodes`() {
        val p = ActivityProjection(activityId = "a1", sport = "RUNNING", localDate = "2026-03-19", distanceM = 5000.0)
        val payload = Wire.json.encodeToString(ActivityProjection.serializer(), p)
        assertEquals("2026-03-19", SharedDataFreshness.activityDay(payload))
        assertNull(SharedDataFreshness.activityDay("{}"))
        assertNull(SharedDataFreshness.activityDay("""{"localDate":"bad"}"""))
        assertEquals("2026-03-19", SharedDataFreshness.newestDay(listOf("2026-03-02", "x"), listOf(null, "2026-03-19", "2026-01-01")))
        assertNull(SharedDataFreshness.newestDay(emptyList(), listOf(null)))
    }

    // ------------------------------------------------------------------ H1-V08: circle leaderboard

    private val week = (6 downTo 0).map { today.minusDays(it.toLong()).toString() }

    private fun values(vararg byIndex: Pair<Int, Double>): List<Double?> =
        List(week.size) { i -> byIndex.firstOrNull { it.first == i }?.second }

    @Test
    fun `members are ranked on the latest day all of them have, not on each one's own latest value`() {
        // A synced six days ago (80 ms); B has values every day and 62 ms today.
        val a = CircleLeaderboard.Member("A", values(0 to 80.0))
        val b = CircleLeaderboard.Member("B", values(0 to 85.0, 3 to 70.0, 6 to 62.0))
        val board = CircleLeaderboard.build(week, listOf(a, b), ranked = true, lowerIsBetter = false)

        assertEquals(CircleLeaderboard.Basis.COMMON_DAY, board.basis)
        assertEquals("2026-03-14", board.commonDay)
        assertEquals(listOf("B" to 1, "A" to 2), board.entries.map { it.memberId to it.rank })
        val bEntry = board.entries.first { it.memberId == "B" }
        assertEquals(85.0, bEntry.shown)
        assertEquals("2026-03-20", bEntry.latestDay)
        assertEquals("14. 3.", CircleLeaderboard.valueNote(bEntry, fmt))
        assertEquals("Sdíleno 3/7 dní · poslední 20. 3.", CircleLeaderboard.memberStatus(bEntry, isMe = false, windowDays = 7, fmt = fmt))
        assertEquals("Pořadí podle hodnot ze dne 14. 3., kdy mají data všichni.", CircleLeaderboard.basisNote(board, fmt))
    }

    @Test
    fun `without a common day members are ranked on the window average`() {
        val a = CircleLeaderboard.Member("A", values(0 to 80.0))
        val b = CircleLeaderboard.Member("B", values(5 to 70.0, 6 to 62.0))
        val board = CircleLeaderboard.build(week, listOf(b, a), ranked = true, lowerIsBetter = false)

        assertEquals(CircleLeaderboard.Basis.WINDOW_AVERAGE, board.basis)
        assertEquals(listOf("A", "B"), board.entries.map { it.memberId })
        val bEntry = board.entries.first { it.memberId == "B" }
        assertEquals(66.0, bEntry.shown)
        assertNull(bEntry.shownDay)
        assertEquals("Ø za období", CircleLeaderboard.valueNote(bEntry, fmt))
        assertEquals("Členové nemají společný den s daty, pořadí je podle průměru za období.", CircleLeaderboard.basisNote(board, fmt))
    }

    @Test
    fun `lower resting heart rate ranks first`() {
        val a = CircleLeaderboard.Member("A", values(6 to 58.0))
        val b = CircleLeaderboard.Member("B", values(6 to 49.0))
        val board = CircleLeaderboard.build(week, listOf(a, b), ranked = true, lowerIsBetter = true)
        assertEquals(listOf("B" to 1, "A" to 2), board.entries.map { it.memberId to it.rank })
    }

    @Test
    fun `empty states say why a member has no value`() {
        val me = CircleLeaderboard.Member("me", values())
        val notSharing = CircleLeaderboard.Member("ns", values(), CircleLeaderboard.Gap.NOT_SHARING_FIELD)
        val nothing = CircleLeaderboard.Member("nothing", values(), CircleLeaderboard.Gap.NOTHING_SHARED)
        val offline = CircleLeaderboard.Member("off", values(), CircleLeaderboard.Gap.NO_DATA_IN_WINDOW, lastSharedDay = "2026-03-02")
        val active = CircleLeaderboard.Member("act", values(6 to 60.0))
        val board = CircleLeaderboard.build(week, listOf(me, notSharing, nothing, offline, active), ranked = true, lowerIsBetter = false)

        assertEquals("act", board.entries.first().memberId)
        assertEquals(listOf(1, null, null, null, null), board.entries.map { it.rank })
        fun status(id: String, isMe: Boolean = false) =
            CircleLeaderboard.memberStatus(board.entries.first { it.memberId == id }, isMe, 7, fmt)
        assertEquals("Bez vlastního měření za 7 dní", status("me", isMe = true))
        assertEquals("Tuto metriku nesdílí", status("ns"))
        assertEquals("Zatím nesdílí denní data", status("nothing"))
        assertEquals("Žádná data za 7 dní · naposledy 2. 3.", status("off"))
        assertEquals("Moje měření · poslední 20. 3.", CircleLeaderboard.memberStatus(board.entries.first(), isMe = true, windowDays = 7, fmt = fmt))
        assertNull(CircleLeaderboard.valueNote(board.entries.last(), fmt))
    }

    @Test
    fun `unranked metrics keep the order and show each latest value with its day`() {
        val a = CircleLeaderboard.Member("A", values(1 to 70.0, 4 to 71.5))
        val b = CircleLeaderboard.Member("B", values(6 to 82.0))
        val board = CircleLeaderboard.build(week, listOf(a, b), ranked = false, lowerIsBetter = false)

        assertEquals(CircleLeaderboard.Basis.NONE, board.basis)
        assertNull(CircleLeaderboard.basisNote(board, fmt))
        assertEquals(listOf("A", "B"), board.entries.map { it.memberId })
        assertEquals(listOf<Int?>(null, null), board.entries.map { it.rank })
        assertEquals(71.5, board.entries[0].shown)
        assertEquals("18. 3.", CircleLeaderboard.valueNote(board.entries[0], fmt))
        assertEquals(70.0, board.entries[0].min)
        assertEquals(71.5, board.entries[0].max)
        assertEquals(2, board.entries[0].count)
    }
}
