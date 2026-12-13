package app.pulse4.garmin.ble

import app.pulse4.garmin.ble.tools.DiagnosticBundle
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class DiagnosticBundleTest {
    private fun unzip(bytes: ByteArray): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                out[e.name] = String(z.readBytes(), Charsets.UTF_8)
            }
        }
        return out
    }

    @Test fun `gfdilog gets decoded companion, limit and unreadable entries are reported`() {
        val reg = MultiLink.encode(MlMgmt.RegisterResponse(1, 1, 0, 2, 0)).toHex()
        val req = MultiLink.encode(MlMgmt.RegisterRequest(1, 1)).toHex()
        val log = listOf("# pulse4 gfdilog v1", "1000 TX $req", "1001 RX $reg").joinToString(separator = "\n", postfix = "\n")
        val bos = ByteArrayOutputStream()
        val summary = DiagnosticBundle.write(
            bos, "Diagnostika pulse4",
            listOf(
                DiagnosticBundle.Entry("ble/garmin-1.gfdilog") { log.toByteArray() },
                DiagnosticBundle.Entry("fit/a.fit") { ByteArray(600) },
                DiagnosticBundle.Entry("fit/a.fit") { ByteArray(10) },
                DiagnosticBundle.Entry("fit/big.fit") { ByteArray(5000) },
                DiagnosticBundle.Entry("broken.txt") { error("io") },
                DiagnosticBundle.Entry("../escape.txt") { "x".toByteArray() },
            ),
            maxTotalBytes = 2000,
        )
        val files = unzip(bos.toByteArray())
        assertTrue("ble/garmin-1.decoded.txt" in files)
        assertTrue(files.getValue("ble/garmin-1.decoded.txt").contains("RegisterResponse"))
        assertTrue("fit/a.fit" in files && "fit/a-1.fit" in files)
        assertTrue("fit/big.fit" !in files)
        assertTrue(files.keys.none { it.contains("..") })
        val readme = files.getValue(DiagnosticBundle.README)
        assertTrue(readme.startsWith("Diagnostika pulse4"))
        assertTrue(readme.contains("big.fit") && readme.contains("broken.txt"))
        assertEquals(2, summary.skipped.size)
    }
}
