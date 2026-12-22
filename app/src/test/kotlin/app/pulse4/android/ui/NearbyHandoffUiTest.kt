package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.ble.NearbyRadioError
import app.pulse4.android.di.NearbyPeerResult
import app.pulse4.android.di.NearbyState
import app.pulse4.android.reticulum.NearbyExchangeStats
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NearbyHandoffUiTest {
    @Test
    fun blockersAreAskedInTheOrderTheUserCanSolveThem() {
        assertEquals(NearbyBlocker.NO_CONTACTS, nearbyBlocker(0, granted = false, denied = false, bluetoothOn = false))
        assertEquals(NearbyBlocker.PERMISSION, nearbyBlocker(1, granted = false, denied = false, bluetoothOn = false))
        assertEquals(NearbyBlocker.PERMISSION_DENIED, nearbyBlocker(1, granted = false, denied = true, bluetoothOn = true))
        assertEquals(NearbyBlocker.BLUETOOTH_OFF, nearbyBlocker(1, granted = true, denied = false, bluetoothOn = false))
        assertNull(nearbyBlocker(1, granted = true, denied = false, bluetoothOn = true))
    }

    @Test
    fun finishedTextSaysWhyNothingHappened() {
        assertEquals(R.string.nearby_nobody, finishedText(NearbyState()))
        assertEquals(R.string.nearby_bluetooth_off, finishedText(NearbyState(error = NearbyRadioError.BLUETOOTH_OFF)))
        assertEquals(R.string.nearby_finished, finishedText(NearbyState(results = listOf(NearbyPeerResult("a", NearbyExchangeStats())))))
        assertEquals(R.string.nearby_finished, finishedText(NearbyState(strangerSeen = true)))
    }

    /** Hledání v okolí nesmí aplikaci přivést oprávnění k poloze (zásady Google Play i naše zásady soukromí). */
    @Test
    fun scanningIsDeclaredAsNeverForLocation() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        val scan = Regex("<uses-permission[^>]*BLUETOOTH_SCAN[^>]*>").find(manifest)?.value.orEmpty()
        assertTrue("neverForLocation" in scan, scan)
        for (location in listOf("ACCESS_FINE_LOCATION", "ACCESS_COARSE_LOCATION")) {
            assertTrue(Regex("$location\" tools:node=\"remove\"").containsMatchIn(manifest), location)
        }
    }
}
