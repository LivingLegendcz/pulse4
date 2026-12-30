package app.pulse4.android.reticulum

import app.pulse4.sync.RelayAddress
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** The check before a relay is saved: an open port alone is not a relay. */
class RelayProbeTest {
    private val probe = RelayProbe(connectTimeoutMs = 2_000, listenMs = 400)

    private fun against(serve: (Socket) -> Unit): RelayCheck = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { server ->
        val peer = thread { runCatching { server.accept().use(serve) } }
        probe.check(assertNotNull(RelayAddress.of("127.0.0.1", server.localPort))).also { peer.join(3_000) }
    }

    @Test fun `a node that sends reticulum frames is recognised`() =
        assertEquals(RelayCheck.RETICULUM, against { it.getOutputStream().write(byteArrayOf(0x7E, 1, 2, 0x7E)); it.getInputStream().read() })

    @Test fun `a quiet node that keeps the connection is accepted without claiming more`() =
        assertEquals(RelayCheck.CONNECTED, against { peer -> while (peer.getInputStream().read() != -1) Unit })

    @Test fun `another service is not taken for a relay`() {
        assertEquals(RelayCheck.NOT_RETICULUM, against { it.getOutputStream().write("SSH-2.0-OpenSSH\r\n".toByteArray()); it.getInputStream().read() })
        assertEquals(RelayCheck.NOT_RETICULUM, against { it.getInputStream().read() })
    }

    @Test fun `nobody listening means unreachable`() {
        val free = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }
        assertEquals(RelayCheck.UNREACHABLE, probe.check(assertNotNull(RelayAddress.of("127.0.0.1", free))))
    }

    @Test fun `a server offered by someone else may not lead into the home network`() {
        assertEquals(RelayCheck.AT_HOME, probe.check(assertNotNull(RelayAddress.of("127.0.0.1", 4242)), fromSomeoneElse = true))
        assertFalse(RelayCheck.AT_HOME.usable)
    }

    @Test fun `only a kept connection may be saved`() {
        assertTrue(RelayCheck.RETICULUM.usable && RelayCheck.CONNECTED.usable)
        assertFalse(RelayCheck.NOT_RETICULUM.usable || RelayCheck.UNREACHABLE.usable)
    }
}
