package app.pulse4.android.ui

import app.pulse4.android.data.NetworkMode
import app.pulse4.android.di.CircleSyncSummary
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** What the manual "sync with the circle" result says when messages stay on the phone although the node is online. */
class SyncFeedbackHintsTest {

    private fun summary(
        sent: Int = 0,
        pendingLocal: Int = 0,
        gatewayOnline: Boolean = true,
        localPeers: Int = 0,
        mailbox: Boolean = false,
        tooLarge: Int = 0,
    ) = CircleSyncSummary(
        resetLedger = 0, enqueued = 0, retried = 0, sent = sent, received = 0, rejected = 0,
        pendingLocal = pendingLocal, storedOnNode = 0, gatewayOnline = gatewayOnline, localPeersCount = localPeers,
        hasActiveGrants = true, propagationConfigured = mailbox, tooLargeForDirect = tooLarge,
    )

    @Test
    fun withoutAMailboxAnOfflineRecipientIsNamedAsTheReasonWhyNothingLeft() {
        val text = formatCircleSyncFeedback(summary(pendingLocal = 3), NetworkMode.AUTO, forceResendAll = false)
        assertTrue(text.contains("čeká v telefonu 3"), text)
        assertTrue(text.contains("příjemce teď není online"), text)
        assertTrue(text.contains("schránky"), text)
    }

    @Test
    fun eventsTooLargeForAnUnconfirmedDirectPacketAreCountedAndTheWayOutIsNamed() {
        val text = formatCircleSyncFeedback(summary(sent = 2, pendingLocal = 2, tooLarge = 1), NetworkMode.AUTO, forceResendAll = false)
        assertTrue(text.contains("1× příliš velké na přímé doručení"), text)
        assertTrue(text.contains("nastavte schránku"), text)
    }

    @Test
    fun noHintWhenTheMailboxIsConfiguredOrNothingWaitsOrTheModeIsWifiOnly() {
        assertEquals("", directDeliveryHint(summary(pendingLocal = 3, mailbox = true), NetworkMode.AUTO))
        assertEquals("", directDeliveryHint(summary(pendingLocal = 0), NetworkMode.AUTO))
        assertEquals("", directDeliveryHint(summary(pendingLocal = 3), NetworkMode.LOCAL_ONLY))
        assertEquals("", directDeliveryHint(summary(pendingLocal = 3, gatewayOnline = false), NetworkMode.AUTO))
        // Something was sent: the rest only waits for the recipient's confirmation.
        assertEquals("", directDeliveryHint(summary(sent = 1, pendingLocal = 1), NetworkMode.AUTO))
    }

    @Test
    fun withoutAChosenRelayTheResultSaysSoInsteadOfCallingItOffline() {
        val offline = summary(pendingLocal = 1, gatewayOnline = false)
        val none = formatCircleSyncFeedback(offline.copy(gatewayConfigured = false), NetworkMode.AUTO, forceResendAll = false)
        assertTrue(none.contains("není vybraný propojovací server"), none)
        val chosen = formatCircleSyncFeedback(offline.copy(gatewayConfigured = true), NetworkMode.AUTO, forceResendAll = false)
        assertTrue(chosen.contains("propojovací server neodpovídá"), chosen)
    }
}
