package app.pulse4.android.diagnostics

import java.io.File
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** I-09: pád se zapíše do telefonu bez textu výjimek a systémová obsluha pádu běží dál. */
class CrashRecorderTest {
    private fun withDir(block: (File) -> Unit) {
        val dir = File.createTempFile("crashes-", "").apply { delete(); mkdirs() }
        try {
            block(dir)
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun row(vararg fields: String) = fields.joinToString("\t")

    @Test
    fun `a crash is recorded without the exception text and only the last five are kept`() = withDir { dir ->
        val file = File(dir, CrashRecorder.FILE_NAME)
        for (i in 1..7) {
            val error = IllegalStateException("jan.novak@example.com weighs 72.5 kg", IOException("token AbCdEf0123456789"))
            CrashRecorder.record(file, error, onMainThread = i % 2 == 0, atMs = i.toLong(), versionCode = 21)
        }
        val records = CrashRecorder.records(dir)
        assertEquals((3L..7L).toList(), records.map { it.atMs })
        val text = file.readText()
        listOf("example.com", "72.5", "AbCdEf").forEach { assertFalse(it in text, "no exception text: $it") }
        val summary = records.last().summary
        assertTrue(summary.startsWith("[vlákno na pozadí] java.lang.IllegalStateException <- java.io.IOException @ "), summary)
        assertTrue("app.pulse4.android.diagnostics.CrashRecorderTest" in summary, "the place in the app's code: $summary")
        assertTrue(records.all { it.versionCode == 21 })
    }

    @Test
    fun `the record stays small whatever the exception and whatever is in the file`() = withDir { dir ->
        val file = File(dir, CrashRecorder.FILE_NAME)
        // A file that is not ours (damaged, written by something else) is not read into memory while crashing.
        file.writeText("x".repeat(200_000))
        assertTrue(CrashRecorder.records(dir).isEmpty())

        val error = RuntimeException("a")
        error.stackTrace = Array(600) { StackTraceElement("app.pulse4." + "Long".repeat(120) + it, "method" + "M".repeat(200), "File.kt", it) }
        repeat(7) { CrashRecorder.record(file, error, onMainThread = true, atMs = it.toLong(), versionCode = 21) }

        assertEquals(5, CrashRecorder.records(dir).size)
        assertTrue(file.readLines().all { it.length <= 1_000 }, "longest line: ${file.readLines().maxOf { it.length }}")
        assertTrue(file.length() < 8_000, "the whole file: ${file.length()} B")
    }

    @Test
    fun `broken lines are skipped`() = withDir { dir ->
        val lines = listOf("garbage", row("12", "x", "summary"), row("5", "21", ""), row("9", "21", "java.lang.Error"))
        File(dir, CrashRecorder.FILE_NAME).writeText(lines.joinToString("\n", postfix = "\n"))
        assertEquals(listOf(9L), CrashRecorder.records(dir).map { it.atMs })
    }

    @Test
    fun `the handler records the crash and still hands it to the previous handler`() = withDir { dir ->
        var handedOver: Throwable? = null
        val handler = CrashRecorder.handler({ _, e -> handedOver = e }, { dir }, versionCode = 22, clock = { 42L })
        val crash = RuntimeException("private detail")
        handler.uncaughtException(Thread("main"), crash)
        assertSame(crash, handedOver)
        val record = CrashRecorder.records(dir).single()
        assertEquals(42L to 22, record.atMs to record.versionCode)
        assertTrue(record.summary.startsWith("[hlavní vlákno] java.lang.RuntimeException"), record.summary)
        assertFalse("private detail" in record.summary)

        // Selhání zápisu pád nezakryje: předchozí obsluha ho dostane i tak.
        handedOver = null
        CrashRecorder.handler({ _, e -> handedOver = e }, { error("storage gone") }, 22) { 43L }.uncaughtException(Thread("w"), crash)
        assertSame(crash, handedOver)
    }
}
