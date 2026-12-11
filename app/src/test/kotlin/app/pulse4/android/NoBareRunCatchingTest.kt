package app.pulse4.android

import java.io.File
import kotlin.test.Test
import kotlin.test.assertTrue

/**
 * Bod 42 analýzy: `runCatching` polyká i CancellationException. V aplikaci se používá
 * `runCatchingCancellable` / `runCatchingLogged` z `app.pulse4.domain`.
 * Převod: `python3 scripts/migrate_run_catching.py app/src/main`.
 */
class NoBareRunCatchingTest {
    private val bare = Regex("""(?<![.\w])runCatching(?=\s*[{<(])""")

    @Test
    fun appSourcesDoNotUseBareRunCatching() {
        val root = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).firstOrNull { it.isDirectory }
            ?: return
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f ->
                f.readLines().mapIndexedNotNull { i, line ->
                    if (bare.containsMatchIn(line)) "${f.path}:${i + 1}" else null
                }
            }
            .toList()
        assertTrue(offenders.isEmpty(), "Use runCatchingCancellable instead of runCatching:\n" + offenders.joinToString("\n"))
    }
}
