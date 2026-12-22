package app.pulse4.sharing

import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import java.time.LocalDate
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SecurityAuditSharingTest {

    @Test
    fun `H-15 LapOut timestamps are relativized when ACT_EXACT_TIME is not granted`() {
        val startMs = 1_760_000_000_000L
        val act = Activity(
            id = "act-1",
            provider = Provider.GARMIN_PERSONAL,
            accountId = "acc",
            externalId = "ext-1",
            sport = Sport.RUNNING,
            startUtcMs = startMs,
            zoneId = "UTC",
            totalTimeS = 600.0,
            movingTimeS = 590.0,
            distanceM = 2000.0,
            ascentM = 10.0,
            avgHeartRate = 150,
        )
        val laps = listOf(
            LapIn(startMs, startMs + 300_000L, 1000.0, 50.0, 14.0),
            LapIn(startMs + 300_000L, startMs + 600_000L, 1000.0, 50.01, 14.01),
        )
        val track = listOf(
            TrackPoint(startMs, 50.0, 14.0),
            TrackPoint(startMs + 600_000L, 50.01, 14.01),
        )
        val noExactGrant = ShareGrant(
            id = "g1",
            ownerId = "alice",
            recipients = setOf("bob"),
            fields = setOf(Field.ACT_SUMMARY, Field.ACT_ROUTE),
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)),
            createdAtMs = 1L,
        )
        val projNoExact = assertNotNull(ActivityProjector.project(noExactGrant, act, track, laps, emptyList()))
        assertNull(projNoExact.startUtcMs)
        val noExactLaps = assertNotNull(projNoExact.laps)
        assertEquals(0L, noExactLaps[0].startTMs)
        assertEquals(300_000L, noExactLaps[0].endTMs)
        assertEquals(300_000L, noExactLaps[1].startTMs)
        assertEquals(600_000L, noExactLaps[1].endTMs)

        val exactGrant = noExactGrant.copy(fields = noExactGrant.fields + Field.ACT_EXACT_TIME)
        val projExact = assertNotNull(ActivityProjector.project(exactGrant, act, track, laps, emptyList()))
        assertEquals(startMs, projExact.startUtcMs)
        val exactLaps = assertNotNull(projExact.laps)
        assertEquals(startMs, exactLaps[0].startTMs)
        assertEquals(startMs + 300_000L, exactLaps[0].endTMs)
    }

    @Test
    fun `M-13 PrivacyZone fails closed on NaN coordinates and AttachmentRef sanitizes path traversal`() {
        val home = PrivacyZone(50.0, 14.0, 300.0)
        assertTrue(home.contains(Double.NaN, 14.0))
        assertTrue(home.contains(50.0, Double.POSITIVE_INFINITY))
        assertFalse(PrivacyZone(Double.NaN, 14.0, 300.0).contains(50.0, 14.0))

        val startMs = 1_760_000_000_000L
        val act = Activity(
            id = "act-2",
            provider = Provider.GARMIN_PERSONAL,
            accountId = "acc",
            externalId = "ext-2",
            sport = Sport.RUNNING,
            startUtcMs = startMs,
            zoneId = "UTC",
            totalTimeS = 300.0,
        )
        val fullGrant = ShareGrant(
            id = "g-full",
            ownerId = "alice",
            recipients = setOf("bob"),
            fields = setOf(Field.ACT_FULL_RECORD, Field.ACT_EXACT_TIME),
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)),
            createdAtMs = 1L,
        )
        val proj = assertNotNull(
            ActivityProjector.project(
                fullGrant,
                act,
                emptyList(),
                emptyList(),
                emptyList(),
                originalFit = AttachmentRef("../../evil.fit", "a".repeat(64), 100L),
            ),
        )
        val attName = proj.attachments!!.single().name
        assertFalse("/" in attName || "\\" in attName || ".." in attName, "Unsanitized attachment name: $attName")
    }

    @Test
    fun `M-10 isGrantNarrowing checks groupId and planRights TimeScope`() {
        val existing = ShareGrant(
            id = "g1",
            ownerId = "child",
            groupId = "circle-a",
            recipients = setOf("bob"),
            fields = setOf(Field.WEIGHT),
            planRights = mapOf("p1" to PlanRight.EDIT),
            scope = TimeScope.from(LocalDate.of(2026, 6, 1)),
            createdAtMs = 1L,
        )
        // Changing groupId is NOT a narrowing
        val differentGroup = existing.copy(id = "g2", groupId = "circle-b")
        assertFalse(GuardianConsentPolicy.isGrantNarrowing(listOf(existing), differentGroup))

        // Widening scope on planRights is NOT a narrowing
        val widerPlanScope = existing.copy(
            fields = emptySet(),
            scope = TimeScope.from(LocalDate.of(2025, 1, 1)),
        )
        assertFalse(GuardianConsentPolicy.isGrantNarrowing(listOf(existing), widerPlanScope))
    }
}
