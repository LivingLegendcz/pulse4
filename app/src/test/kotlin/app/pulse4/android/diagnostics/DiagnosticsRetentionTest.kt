package app.pulse4.android.diagnostics

import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DiagnosticsRetentionTest {
    @Test fun `expired bundles are deleted, fresh ones and foreign files kept`() {
        val dir = Files.createTempDirectory("diag").toFile()
        val now = 10_000_000_000L
        val old = dir.resolve("${DiagnosticsRetention.PREFIX}a.zip").apply { writeText("x"); setLastModified(now - DiagnosticsRetention.TTL_MS - 1) }
        val fresh = dir.resolve("${DiagnosticsRetention.PREFIX}b.zip").apply { writeText("x"); setLastModified(now - 1000) }
        val other = dir.resolve("jine.txt").apply { writeText("x"); setLastModified(0) }
        assertEquals(1, DiagnosticsRetention.purge(dir, now))
        assertFalse(old.exists())
        assertTrue(fresh.exists())
        assertTrue(other.exists())
        assertEquals(1, DiagnosticsRetention.purge(dir, now, ttlMs = 0))
        assertFalse(fresh.exists())
        dir.deleteRecursively()
    }
}
