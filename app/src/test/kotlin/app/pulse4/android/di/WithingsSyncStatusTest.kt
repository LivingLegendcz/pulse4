package app.pulse4.android.di

import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.di.WithingsTestEnv.Companion.group
import app.pulse4.domain.MetricType
import app.pulse4.provider.AreaResult
import app.pulse4.provider.AreaStatus
import app.pulse4.provider.Freshness
import app.pulse4.provider.SyncArea
import app.pulse4.withings.WithingsSubArea
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Co se uživatel o synchronizaci Withings dozví: stav uložený produkční [WithingsService] po skutečném importu
 * proti skriptovanému API (částečný výpadek, výpadek sítě, odložení).
 */
class WithingsSyncStatusTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv() = WithingsTestEnv().also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    private fun WithingsTestEnv.oneWeighing(nowMs: Long) {
        saveSession()
        http.groupsJson = group(grpId = 111, attrib = 0, dateSec = nowMs / 1000L - 3600L, weightG = 80_000, fatMilliPct = 20_000)
    }

    private fun WithingsTestEnv.weightState() = RoomAreaStateStore(db, "withings.").get(SyncArea.WEIGHT)

    @Test
    fun `a failing sleep endpoint is stored as a partial sync and the area keeps its own last good time`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.oneWeighing(now)
        val subAreas = RoomWithingsSubAreaStore(env.db)

        assertTrue(env.withings.runWebImport(now) is AreaResult.Success)
        assertNull(env.weightState().lastError)
        assertEquals(now, subAreas.lastGoodMs(WithingsSubArea.SLEEP))

        // Spánkový endpoint přestane fungovat; váha se dál importuje.
        env.http.failingActions = setOf("getsummary")
        val later = now + 3_600_000L
        assertTrue(env.withings.runWebImport(later) is AreaResult.Success)

        val state = env.weightState()
        assertEquals("Partial:SLEEP=Server", state.lastError)
        assertEquals(AreaStatus.OK, Freshness.statusOf(SyncArea.WEIGHT, state, later), "the weight itself is fresh")
        assertEquals(now, subAreas.lastGoodMs(WithingsSubArea.SLEEP), "sleep was last read before the outage")
        assertEquals(later, subAreas.lastGoodMs(WithingsSubArea.DAILY_ACTIVITY))
        assertEquals(listOf(WithingsSubArea.SLEEP), WithingsSubArea.failedIn(state.lastError))
        assertNotNull(env.db.observations().latest(MetricType.WEIGHT.name))
    }
}
