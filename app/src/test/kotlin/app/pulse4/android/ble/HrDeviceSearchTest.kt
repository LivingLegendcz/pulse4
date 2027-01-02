package app.pulse4.android.ble

import app.pulse4.android.ble.HrCandidateSource.ADVERTISES_HR
import app.pulse4.android.ble.HrCandidateSource.BONDED
import app.pulse4.android.ble.HrCandidateSource.CONNECTED
import app.pulse4.android.ble.HrCandidateSource.OTHER_NEARBY
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class HrDeviceSearchTest {
    @Test
    fun mergeKeepsTheStrongestSourceFillsNameAndDropsNamelessStrangers() {
        val merged = HrDeviceSearch.merge(
            listOf(
                HrCandidate("aa:01", null, CONNECTED),
                HrCandidate("AA:01", "Forerunner 265", ADVERTISES_HR, -70),
                HrCandidate("BB:02", "Polar H10", ADVERTISES_HR, -50),
                HrCandidate("CC:03", "HRM-Pro", BONDED),
                HrCandidate("DD:04", null, OTHER_NEARBY, -40),
                HrCandidate("EE:05", "Lednice", OTHER_NEARBY, -60),
            ),
        )
        assertEquals(listOf("Polar H10", "Forerunner 265", "HRM-Pro", "Lednice"), merged.map { it.name })
        assertEquals(ADVERTISES_HR, merged[1].source)
        assertEquals(-70, merged[1].rssi)
    }

    @Test
    fun tipsWaitForTheSearchAndExplainTheUsualCauses() {
        val running = HrSearchState(bluetoothOn = true, finished = false, anyDevice = false, found = 0, sdkInt = 34)
        assertTrue(HrDeviceSearch.tips(running).isEmpty())
        assertTrue(HrDeviceSearch.tips(running.copy(finished = true, found = 1)).isEmpty())
        assertEquals(listOf("Zapněte Bluetooth."), HrDeviceSearch.tips(running.copy(bluetoothOn = false)))

        val empty = HrDeviceSearch.tips(running.copy(finished = true))
        assertTrue(empty.any { "kontakt s kůží" in it })
        assertTrue(empty.any { "Vysílat tep" in it })
        assertTrue(empty.any { "Hledat všechna Bluetooth zařízení" in it })
        assertTrue(empty.none { "poloha" in it }, "Android 12+ hledá bez polohy")
        val old = HrDeviceSearch.tips(running.copy(finished = true, anyDevice = true, sdkInt = 30))
        assertTrue(old.any { "poloha" in it })
        assertTrue(old.none { "Hledat všechna Bluetooth zařízení" in it })
    }

    @Test
    fun theScreenSaysBroadcastIsOnlyNeededForTheMeasurement() {
        assertTrue("jen na dobu tohoto měření" in app.pulse4.android.ui.WATCH_BROADCAST_NOTE)
        assertTrue("chodí dál jako obvykle" in app.pulse4.android.ui.WATCH_BROADCAST_NOTE)
        assertTrue("vypnout" in app.pulse4.android.ui.BROADCAST_OFF_NOTE)
    }
}
