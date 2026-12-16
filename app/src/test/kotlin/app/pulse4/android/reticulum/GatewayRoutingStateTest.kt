package app.pulse4.android.reticulum

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GatewayRoutingStateTest {

    @Test
    fun gatewayTransportIdResetsOnConnectionAndEndpointChange() {
        val state = GatewayRoutingState()
        val tid1 = ByteArray(16) { (it + 1).toByte() }
        val tid2 = ByteArray(16) { (it + 20).toByte() }

        assertTrue(state.onGatewayEndpointSelected("gw1.example.org", 4242))
        assertTrue(state.updateGatewayTransportId(tid1))
        assertFalse(state.updateGatewayTransportId(tid1.copyOf()))
        assertEquals(tid1.toList(), state.gatewayTransportId?.toList())

        // Same endpoint should preserve transport ID
        assertFalse(state.onGatewayEndpointSelected("gw1.example.org", 4242))
        assertEquals(tid1.toList(), state.gatewayTransportId?.toList())

        // Changing port or host resets gatewayTransportId
        assertTrue(state.onGatewayEndpointSelected("gw1.example.org", 4243))
        assertNull(state.gatewayTransportId)

        assertTrue(state.updateGatewayTransportId(tid2))
        assertEquals(tid2.toList(), state.gatewayTransportId?.toList())

        // Connection drop/network change resets gatewayTransportId
        state.onConnectionChanged(clearEndpoint = false)
        assertNull(state.gatewayTransportId)
        assertTrue(state.isSameGatewayEndpoint("gw1.example.org", 4243))

        state.onConnectionChanged(clearEndpoint = true)
        assertFalse(state.isSameGatewayEndpoint("gw1.example.org", 4243))
    }

    @Test
    fun pathRequestBuiltForRecipientDestinationsWithCooldownAndDiscovery() {
        val state = GatewayRoutingState(pathRequestCooldownMs = 60_000L)
        val recipientHex = "0123456789abcdef0123456789abcdef"

        // Offline gateway -> no packet
        assertNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = false, nowMs = 1_000L))

        // Invalid destination hash -> no packet
        assertNull(state.buildPathRequestIfNeeded("not-hex", isGatewayOnline = true, nowMs = 1_000L))

        // Online gateway & undiscovered recipient -> builds path request
        val pkt1 = state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, nowMs = 1_000L)
        assertNotNull(pkt1)
        state.markPathRequested(recipientHex, nowMs = 1_000L)

        // Within cooldown -> suppressed unless force=true
        assertNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, nowMs = 30_000L))
        assertNotNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, force = true, nowMs = 30_000L))

        // After cooldown -> allowed again
        assertNotNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, nowMs = 62_000L))

        // Once destination is discovered (and the gateway's transport id is known) -> suppressed unless force=true
        state.updateGatewayTransportId(ByteArray(16) { 0x11 })
        state.recordDiscoveredDestination(recipientHex, ByteArray(64) { 0x42 })
        assertTrue(state.hasDiscoveredDestination(recipientHex))
        assertNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, nowMs = 120_000L))
        assertNotNull(state.buildPathRequestIfNeeded(recipientHex, isGatewayOnline = true, force = true, nowMs = 120_000L))
    }

    @Test
    fun networkChangeKeepsTheTransportIdAndAMissingIdReopensPathRequestsForKnownDestinations() {
        val state = GatewayRoutingState(pathRequestCooldownMs = 60_000L)
        val dest = "0123456789abcdef0123456789abcdef"
        val tid = ByteArray(16) { (it + 1).toByte() }
        state.updateGatewayTransportId(tid)
        state.recordDiscoveredDestination(dest, ByteArray(64))
        state.markPathRequested(dest, nowMs = 1_000L)

        // A default-network change does not end the TCP session: the id stays, cooldowns are lifted.
        state.onNetworkChanged()
        assertEquals(tid.toList(), state.gatewayTransportId?.toList())
        assertNull(state.buildPathRequestIfNeeded(dest, isGatewayOnline = true, nowMs = 2_000L))

        // A new session starts without the id: the known destination is asked for again (the answer carries the id).
        state.onConnectionChanged()
        assertNotNull(state.buildPathRequestIfNeeded(dest, isGatewayOnline = true, nowMs = 3_000L))
    }

    @Test
    fun linkCostFollowsTheAnnounce() {
        val state = GatewayRoutingState()
        val dest = "00112233445566778899aabbccddeeff"
        // Unknown destination: RNS default LR_COST, as in RNS.Link.
        assertEquals(RnsStamps.LR_COST, state.linkCostFor(dest))
        // Announce without ext payload (pre-1.6.1 node): no keystamp needed.
        state.recordDiscoveredDestination(dest, ByteArray(64))
        assertEquals(0.0, state.linkCostFor(dest))
        // RNS 1.6+ announce carries the cost.
        state.recordDiscoveredDestination(dest.uppercase(), ByteArray(64), announcedLinkCost = 3.25)
        assertEquals(3.25, state.linkCostFor(dest))
    }

    @Test
    fun pathRequestsCarryAStampAndARandomRequestorId() {
        val state = GatewayRoutingState()
        val dest = "00112233445566778899aabbccddeeff"
        state.updateGatewayTransportId(ByteArray(16) { 9 })
        val pkt = assertNotNull(state.buildPathRequestIfNeeded(dest, isGatewayOnline = true, nowMs = 1_000L))
        val data = pkt.copyOfRange(19, pkt.size)
        assertEquals(64, data.size)
        assertTrue(data.copyOfRange(16, 32).contentEquals(state.pathRequestorId))
        assertFalse(data.copyOfRange(16, 32).contentEquals(ByteArray(16) { 9 }), "gateway transport ID is not the requestor")
        val tag = data.copyOfRange(32, 48)
        assertTrue(RnsStamps.isValid(data.copyOfRange(0, 16) + tag, data.copyOfRange(50, 64), RnsStamps.PR_VALUE))
    }
}
