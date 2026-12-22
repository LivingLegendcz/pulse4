package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ConnectionModeUiTest {
    private fun summary(gatewayOnline: Boolean, gatewayConfigured: Boolean, pendingLocal: Int = 2) = CircleSyncSummary(
        resetLedger = 0, enqueued = 0, retried = 0, sent = 0, received = 0, rejected = 0,
        pendingLocal = pendingLocal, storedOnNode = 0, gatewayOnline = gatewayOnline, localPeersCount = 0,
        hasActiveGrants = true, propagationConfigured = false, gatewayConfigured = gatewayConfigured,
    )

    @Test
    fun choosingOwnNodeWithoutANodeSaysThatNothingIsTransferredYet() {
        val text = connectionModeFeedback("Vlastní vybraný uzel", NetworkMode.OWN_NODE, gatewayHost = " ")
        assertTrue("není vybraný žádný uzel" in text, text)
        assertTrue("nic neodesílá" in text, text)
        assertEquals(
            "Nastaven režim spojení: Vlastní vybraný uzel",
            connectionModeFeedback("Vlastní vybraný uzel", NetworkMode.OWN_NODE, gatewayHost = "node.example"),
        )
        assertEquals("Nastaven režim spojení: Automaticky", connectionModeFeedback("Automaticky", NetworkMode.AUTO, gatewayHost = ""))
    }

    @Test
    fun choosingASavedNodeLeavesTheModesThatWouldNotUseIt() {
        assertEquals(NetworkMode.AUTO, modeAfterChoosingNode(NetworkMode.LOCAL_ONLY))
        assertEquals(NetworkMode.AUTO, modeAfterChoosingNode(NetworkMode.MANUAL))
        assertEquals(NetworkMode.OWN_NODE, modeAfterChoosingNode(NetworkMode.OWN_NODE))
        assertEquals(NetworkMode.AUTO, modeAfterChoosingNode(NetworkMode.AUTO))
    }

    @Test
    fun removingTheLastNodeDoesNotSilentlyTurnOwnNodeIntoWifiSharing() {
        assertEquals(NetworkMode.OWN_NODE, modeAfterRemovingLastNode(NetworkMode.OWN_NODE))
        assertEquals(NetworkMode.LOCAL_ONLY, modeAfterRemovingLastNode(NetworkMode.AUTO))
    }

    @Test
    fun manualSyncInOwnNodeModeNamesTheRealReasonInsteadOfWifi() {
        val offline = formatCircleSyncFeedback(summary(gatewayOnline = false, gatewayConfigured = true), NetworkMode.OWN_NODE, forceResendAll = false)
        assertTrue("vybraný uzel není připojený" in offline, offline)
        assertFalse("Wi-Fi" in offline, offline)

        val noNode = formatCircleSyncFeedback(summary(gatewayOnline = false, gatewayConfigured = false), NetworkMode.OWN_NODE, forceResendAll = false)
        assertTrue("není vybraný žádný uzel" in noNode, noNode)
        assertFalse("OFFLINE" in noNode, noNode)
    }
}
