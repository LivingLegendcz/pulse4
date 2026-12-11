package app.pulse4.android.reticulum

import android.content.Intent
import app.pulse4.android.work.BootReceiver
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Spotřeba na pozadí: gateway backoff, nečinnost propagačního linku a obnova služby po restartu telefonu. */
class BackgroundBatteryPolicyTest {

    @Test
    fun `backoff grows with failures and caps at five minutes`() {
        assertEquals(5_000L, ReticulumBridge.gatewayBackoffMs(0))
        assertEquals(5_000L, ReticulumBridge.gatewayBackoffMs(1))
        assertEquals(15_000L, ReticulumBridge.gatewayBackoffMs(2))
        assertEquals(45_000L, ReticulumBridge.gatewayBackoffMs(3))
        assertEquals(120_000L, ReticulumBridge.gatewayBackoffMs(4))
        assertEquals(300_000L, ReticulumBridge.gatewayBackoffMs(5))
        assertEquals(300_000L, ReticulumBridge.gatewayBackoffMs(50))
    }

    @Test
    fun `connection that drops right away keeps growing the backoff`() {
        var failures = 0
        repeat(5) { failures = ReticulumBridge.failuresAfterSession(failures, sessionMs = 2_000L) }
        assertEquals(5, failures)
        assertEquals(300_000L, ReticulumBridge.gatewayBackoffMs(failures))
    }

    @Test
    fun `stable session resets the backoff`() {
        assertEquals(0, ReticulumBridge.failuresAfterSession(4, ReticulumBridge.GATEWAY_STABLE_SESSION_MS))
    }

    @Test
    fun `idle timers are long enough not to wake the phone constantly`() {
        assertTrue(ReticulumBridge.GATEWAY_IDLE_PROBE_MS >= 5L * 60_000L)
        assertTrue(ReticulumBridge.PROPAGATION_LINK_IDLE_MS <= 5L * 60_000L)
    }

    @Test
    fun `boot receiver handles reboot and app update`() {
        assertTrue(Intent.ACTION_BOOT_COMPLETED in BootReceiver.HANDLED_ACTIONS)
        assertTrue(Intent.ACTION_MY_PACKAGE_REPLACED in BootReceiver.HANDLED_ACTIONS)
    }
}
