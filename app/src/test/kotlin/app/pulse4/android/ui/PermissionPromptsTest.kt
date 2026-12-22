package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PermissionPromptsTest {
    private fun next(
        sdk: Int,
        notifGranted: Boolean = false,
        notifAsked: Boolean = false,
        lanGranted: Boolean = false,
        lanAsked: Boolean = false,
        mode: NetworkMode = NetworkMode.AUTO,
        notifNeeded: Boolean = true,
    ) = nextPermissionPrompt(sdk, notifGranted, notifAsked, lanGranted, lanAsked, mode, notifNeeded)

    @Test
    fun olderAndroidAsksNothing() {
        assertNull(next(sdk = 32))
    }

    @Test
    fun android13AsksNotificationsOnceOnly() {
        assertEquals(PermissionPrompt.NOTIFICATIONS, next(sdk = 33))
        assertNull(next(sdk = 33, notifAsked = true))
        assertNull(next(sdk = 33, notifGranted = true))
    }

    @Test
    fun notificationsAreNotRequestedWhileNothingShowsThem() {
        // Live delivery is off by default, so a fresh install is not asked for notifications at all.
        assertNull(next(sdk = 33, notifNeeded = false))
        assertEquals(PermissionPrompt.LOCAL_NETWORK, next(sdk = 37, notifNeeded = false))
    }

    @Test
    fun android17AsksLocalNetworkAfterNotifications() {
        assertEquals(PermissionPrompt.NOTIFICATIONS, next(sdk = 37))
        assertEquals(PermissionPrompt.LOCAL_NETWORK, next(sdk = 37, notifAsked = true))
        assertNull(next(sdk = 37, notifAsked = true, lanAsked = true))
        assertNull(next(sdk = 37, notifGranted = true, lanGranted = true))
    }

    @Test
    fun manualGatewayModeDoesNotNeedLocalNetwork() {
        assertNull(next(sdk = 37, notifGranted = true, mode = NetworkMode.MANUAL))
        assertEquals(PermissionPrompt.LOCAL_NETWORK, next(sdk = 37, notifGranted = true, mode = NetworkMode.LOCAL_ONLY))
    }

    @Test
    fun ownNodeModeDoesNotAskForTheLocalNetworkItDoesNotUse() {
        assertNull(next(sdk = 37, notifGranted = true, mode = NetworkMode.OWN_NODE))
        assertEquals(PermissionPrompt.LOCAL_NETWORK, next(sdk = 37, notifGranted = true, mode = NetworkMode.AUTO))
    }
}
