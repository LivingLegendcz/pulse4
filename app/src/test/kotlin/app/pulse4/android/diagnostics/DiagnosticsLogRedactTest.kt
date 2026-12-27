package app.pulse4.android.diagnostics

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DiagnosticsLogRedactTest {
    @Test
    fun masksEmailsTokensAndSecrets() {
        val out = DiagnosticsLog.redact(
            "login jan.novak@example.com Authorization: Bearer abc.def-123 refresh_token=XYZ789&x=1 password: \"hunter2\"",
        )
        assertFalse(out.contains("jan.novak"))
        assertFalse(out.contains("abc.def-123"))
        assertFalse(out.contains("XYZ789"))
        assertFalse(out.contains("hunter2"))
        assertFalse(out.contains("example.com"))
    }

    @Test
    fun masksLongOpaqueStrings() {
        val out = DiagnosticsLog.redact("key " + "a1B2".repeat(12) + " end")
        assertEquals("key <redacted> end", out)
    }

    @Test
    fun keepsOrdinaryDiagnostics() {
        val msg = "GarminBle: sync ok files=3 bytes=10240 hr=58"
        assertEquals(msg, DiagnosticsLog.redact(msg))
    }

    @Test
    fun shortensPeerAddresses() {
        val out = DiagnosticsLog.redact("INCOMING MESSAGE from 0123456789abcdef0123456789abcdef, len=10")
        assertEquals("INCOMING MESSAGE from 012345…, len=10", out)
    }
}
