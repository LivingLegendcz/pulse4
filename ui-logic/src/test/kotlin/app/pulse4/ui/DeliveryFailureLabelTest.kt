package app.pulse4.ui

import app.pulse4.sync.DeliveryState
import app.pulse4.sync.TransportReasons
import app.pulse4.sync.TransportResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** R4-8: permanent PN rejection is shown to the user with a readable reason. */
class DeliveryFailureLabelTest {
    @Test
    fun `permanent failure has its own label and readable reason`() {
        assertTrue(Labels.delivery(DeliveryState.FAILED_PERMANENT).contains("odmítnuto"))
        val line = Status.outboxLine("projection.upsert", "activity/garmin-1", "abcdef1234", DeliveryState.FAILED_PERMANENT, 1, "TOO_LARGE: 40 KB > 32 KB")
        assertEquals("pokusů 1 · zpráva je větší, než propagation uzel přijímá (40 KB > 32 KB)", line.detail)
        assertTrue(Labels.deliveryError("REJECTED_BY_NODE").contains("odmítl"))
        assertEquals("LINK_TEARDOWN", Labels.deliveryError("LINK_TEARDOWN"))
    }

    @Test
    fun `direct delivery reasons tell the user what is missing instead of a code`() {
        val tooLarge = Labels.deliveryError(TransportReasons.DIRECT_TOO_LARGE)
        assertTrue(tooLarge.contains("příliš velké na přímé doručení"))
        assertTrue(tooLarge.contains("schránky"), "names the mailbox node as the way out")
        assertTrue(Labels.deliveryError(TransportReasons.DIRECT_UNCONFIRMED).contains("bez potvrzení"))
        assertTrue(Labels.deliveryError(TransportReasons.RECIPIENT_OFFLINE).contains("není online"))
        assertTrue(Labels.deliveryError(TransportReasons.TRANSFER_CANCELLED).contains("zkusí se znovu"))
        for (reason in listOf(
            TransportReasons.DIRECT_UNCONFIRMED, TransportReasons.DIRECT_TOO_LARGE, TransportReasons.RECIPIENT_OFFLINE,
            TransportReasons.MAILBOX_UNAVAILABLE, TransportReasons.DIRECT_LINK_CLOSED, TransportReasons.DIRECT_PROOF_TIMEOUT,
        )) {
            assertTrue(Labels.deliveryError(reason) != reason, "$reason has no text")
            assertTrue(!TransportResult.isPermanentFailure(reason), "$reason must stay retryable")
        }
    }

    @Test
    fun `error of an earlier attempt is not shown once the message has left or was confirmed`() {
        val waiting = Status.outboxLine("ack", "ack/1", "abcdef1234", DeliveryState.QUEUED, 2, TransportReasons.DIRECT_UNCONFIRMED)
        assertTrue(waiting.detail!!.contains("bez potvrzení"))
        for (state in listOf(DeliveryState.HANDED_TO_TRANSPORT, DeliveryState.STORED_IN_PROPAGATION, DeliveryState.ACKED)) {
            val line = Status.outboxLine("ack", "ack/1", "abcdef1234", state, 2, TransportReasons.DIRECT_UNCONFIRMED)
            assertEquals("pokusů 2", line.detail)
        }
    }
}
