package app.pulse4.android.ui

import app.pulse4.android.data.NetworkRestriction
import app.pulse4.android.data.RelayServer
import app.pulse4.android.reticulum.ReticulumBridge.EndpointUse
import kotlin.test.Test
import kotlin.test.assertEquals

class ConnectionListsUiTest {
    private val a = RelayServer("a.example")
    private val b = RelayServer("b.example")

    private fun apply(item: RelayServer, action: EndpointAction) =
        applyEndpointAction(listOf(a, b), item, action, { i, n -> i.copy(network = n) }, { i, e -> i.copy(enabled = e) })

    @Test
    fun `status of a row says what the app does with it`() {
        val use = EndpointUse(activeKey = b.key, failedKeys = setOf(a.key))
        assertEquals(EndpointStatus.FAILED, endpointStatus(a, use))
        assertEquals(EndpointStatus.IN_USE, endpointStatus(b, use))
        assertEquals(EndpointStatus.OFF, endpointStatus(b.copy(enabled = false), use))
        assertEquals(EndpointStatus.READY, endpointStatus(a, use.copy(failedKeys = emptySet())))
        assertEquals(EndpointStatus.IDLE, endpointStatus(a, EndpointUse(null, emptySet())), "nothing is connected, so nothing is a backup")
        assertEquals(EndpointStatus.CONNECTING, endpointStatus(a, EndpointUse(null, setOf(a.key), connectingKey = a.key)), "a new attempt replaces the old failure")
        assertEquals(EndpointStatus.WAITING, endpointStatus(a, EndpointUse(null, setOf(a.key), waitingKeys = setOf(a.key))))
    }

    @Test
    fun `row buttons change only their own row`() {
        assertEquals(listOf(b, a), apply(b, EndpointAction.Move(-1)))
        assertEquals(listOf(a, b.copy(enabled = false)), apply(b, EndpointAction.Enable(false)))
        assertEquals(listOf(a.copy(network = NetworkRestriction.WIFI_ONLY), b), apply(a, EndpointAction.Restrict(NetworkRestriction.WIFI_ONLY)))
        assertEquals(listOf(b), apply(a, EndpointAction.Remove))
        assertEquals(listOf(a, b), apply(a, EndpointAction.Test))
    }
}
