package app.pulse4.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ActivityPraiseTest {
    private val now = 1_800_000_000_000L
    private val praise = ActivityPraise("garmin-1", now, given = true)

    @Test
    fun `praise survives the wire and carries nothing but the activity, order and state`() {
        assertEquals(praise, ActivityPraise.parse(praise.encode()))
        assertEquals("""{"activityId":"garmin-1","rev":$now,"given":true}""", praise.encode())
    }

    @Test
    fun `nonsense is refused`() {
        listOf("", "{}", "not json", praise.copy(activityId = " ").encode(), praise.copy(activityId = "x".repeat(500)).encode())
            .forEach { assertNull(ActivityPraise.parse(it), it) }
        assertTrue(praise.isPlausible(now))
        assertFalse(praise.copy(rev = 0).isPlausible(now))
        assertFalse(praise.copy(rev = Long.MAX_VALUE).isPlausible(now), "could never be changed again")
    }
}
