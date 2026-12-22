package app.pulse4.android.ui

import app.pulse4.android.di.BodyBatteryHistory
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.SyncArea
import app.pulse4.ui.BodyBatteryBand
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BodyBatteryDayInfoTest {
    private fun row(value: Double, origin: String?, provider: Provider = Provider.GARMIN_PERSONAL) = MetricObservation(
        id = "bb", provider = provider, accountId = "acc", externalId = null, type = MetricType.BODY_BATTERY,
        startUtcMs = 0L, value = value, zoneId = "Europe/Prague", localDate = "2026-12-13", origin = origin,
    )

    @Test
    fun `day row from Garmin Connect carries its minimum and the level at the last sync`() {
        val info = BodyBatteryDayInfo.of(row(80.0, "garmin:value=maxValue:min=15.0:latest=47.0"))
        assertEquals(BodyBatteryDayInfo(BodyBatteryBand.HIGH, isDayPeak = true, min = 15.0, latest = 47.0), info)
    }

    @Test
    fun `rows stored before the change and watch samples show the vendor band only`() {
        assertEquals(BodyBatteryDayInfo(BodyBatteryBand.VERY_LOW, isDayPeak = false, min = null, latest = null), BodyBatteryDayInfo.of(row(15.0, null)))
        assertEquals(
            BodyBatteryDayInfo(BodyBatteryBand.MEDIUM, isDayPeak = false, min = null, latest = null),
            BodyBatteryDayInfo.of(row(62.0, null, Provider.GARMIN_DIRECT)),
        )
        assertEquals(
            listOf(BodyBatteryBand.VERY_LOW, BodyBatteryBand.LOW, BodyBatteryBand.LOW, BodyBatteryBand.MEDIUM, BodyBatteryBand.MEDIUM, BodyBatteryBand.HIGH),
            listOf(25.0, 26.0, 50.0, 51.0, 75.0, 76.0).map { BodyBatteryBand.of(it) },
        )
    }

    private class States(initial: AreaState) : AreaStateStore {
        val m = hashMapOf(SyncArea.BODY_BATTERY to initial, SyncArea.HRV to AreaState(cursorMs = 777L))
        override fun get(area: SyncArea) = m[area] ?: AreaState()
        override fun put(area: SyncArea, state: AreaState) { m[area] = state }
    }

    @Test
    fun `history is re-downloaded once by moving the body battery cursor back`() {
        val day = 24L * 3600 * 1000
        val now = 400 * day
        val flags = HashMap<String, String>()
        val states = States(AreaState(cursorMs = now - 3600_000L, lastSuccessMs = 5L, lastError = "Server", retryNotBeforeMs = now + 1))
        assertTrue(BodyBatteryHistory.refreshOnce(states, flags::get, flags::put, now))
        val st = states.get(SyncArea.BODY_BATTERY)
        assertEquals(now - BodyBatteryHistory.REFRESH_DAYS * day, st.cursorMs)
        assertNull(st.lastError); assertNull(st.retryNotBeforeMs)
        assertEquals(5L, st.lastSuccessMs)
        assertEquals(777L, states.get(SyncArea.HRV).cursorMs, "ostatní oblasti se nemění")
        assertEquals("true", flags[BodyBatteryHistory.REFRESH_FLAG])
        // Podruhé už nic: kurzor posunutý další synchronizací zůstává.
        states.put(SyncArea.BODY_BATTERY, AreaState(cursorMs = now))
        assertFalse(BodyBatteryHistory.refreshOnce(states, flags::get, flags::put, now + day))
        assertEquals(now, states.get(SyncArea.BODY_BATTERY).cursorMs)
    }

    @Test
    fun `fresh install keeps the empty cursor and a failing store is retried next time`() {
        val flags = HashMap<String, String>()
        val fresh = States(AreaState())
        assertTrue(BodyBatteryHistory.refreshOnce(fresh, flags::get, flags::put, 1_000L))
        assertNull(fresh.get(SyncArea.BODY_BATTERY).cursorMs)

        val failing = object : AreaStateStore {
            override fun get(area: SyncArea) = AreaState(cursorMs = 1L)
            override fun put(area: SyncArea, state: AreaState): Unit = error("db")
        }
        val retryFlags = HashMap<String, String>()
        assertFalse(BodyBatteryHistory.refreshOnce(failing, retryFlags::get, retryFlags::put, 1_000L))
        assertNull(retryFlags[BodyBatteryHistory.REFRESH_FLAG])
    }
}
