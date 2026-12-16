package app.pulse4.android.security

import app.pulse4.domain.runCatchingLogged
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/** Značka tohoto startu procesu: nový proces má novou. Test ji umí vyměnit a tím aplikaci „spustit znovu“. */
internal object ProcessStart {
    @Volatile
    var token: String = UUID.randomUUID().toString()
        private set

    fun renewForTest() {
        token = UUID.randomUUID().toString()
    }
}

/**
 * Trvalá evidence selhání kritického úložiště (G-05): v kolika různých startech procesu se selhání daného druhu
 * objevilo. Jedno selhání není důkaz poškození; teprve opakování v dalších startech dovolí nabídnout akce, které
 * něco mažou ([RecoveryPolicy]). Úspěšný start evidenci smaže. Soubor leží mimo zálohy a neobsahuje nic tajného.
 */
internal class RecoveryLedger(private val file: File, private val token: () -> String = { ProcessStart.token }) {
    private class Entry(val starts: Int, val lastToken: String)

    /** Poslední známý stav; platí i tehdy, když soubor nejde zapsat (plné úložiště). */
    private var cached: Map<String, Entry>? = null

    /** Zaznamená selhání v tomto startu procesu a vrátí počet různých startů, ve kterých nastalo. */
    @Synchronized
    fun recordFailure(kind: String): Int {
        val all = load().toMutableMap()
        val current = token()
        val previous = all[kind]
        val next = when {
            previous == null -> Entry(1, current)
            previous.lastToken == current -> previous
            else -> Entry(minOf(previous.starts + 1, MAX_STARTS), current)
        }
        if (next !== previous) {
            all[kind] = next
            save(all)
        }
        return next.starts
    }

    @Synchronized
    fun failedStarts(kind: String): Int = load()[kind]?.starts ?: 0

    /** Úložiště je zase čitelné: počítání začíná od nuly. */
    @Synchronized
    fun clear() {
        cached = emptyMap()
        runCatchingLogged(TAG, "clear recovery ledger") { file.delete() }
    }

    private fun load(): Map<String, Entry> = cached ?: read().also { cached = it }

    private fun read(): Map<String, Entry> = runCatchingLogged(TAG, "read recovery ledger") {
        if (!file.isFile) return@runCatchingLogged emptyMap()
        file.readLines().mapNotNull { line ->
            val parts = line.split(SEPARATOR)
            val starts = parts.getOrNull(1)?.toIntOrNull()
            if (parts.size == FIELDS && starts != null && starts > 0) parts[0] to Entry(starts, parts[2]) else null
        }.toMap()
    }.getOrDefault(emptyMap())

    private fun save(all: Map<String, Entry>) {
        cached = all
        runCatchingLogged(TAG, "write recovery ledger") {
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                out.write(all.entries.joinToString("\n") { (kind, e) -> listOf(kind, e.starts, e.lastToken).joinToString(SEPARATOR) }.toByteArray())
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                check(tmp.renameTo(file)) { "Zápis evidence obnovy selhal" }
            }
        }
    }

    companion object {
        const val FILE_NAME = "recovery.ledger"
        private const val TAG = "RecoveryLedger"
        private const val SEPARATOR = ";"
        private const val FIELDS = 3
        private const val MAX_STARTS = 1000
    }
}

/** Kdy smí obrazovka obnovy nabídnout akci, která něco maže. */
internal object RecoveryPolicy {
    /** Výslovné poškození (soubor nejde ověřit, klíč chybí): musí se zopakovat v dalším startu procesu. */
    const val DAMAGED_STARTS = 2

    /** Chyba hlášená jako přechodná nebo nezařaditelná (i nečitelná databáze): musí vydržet tři starty procesu. */
    const val TRANSIENT_STARTS = 3

    fun startsNeeded(recoverable: Boolean): Int = if (recoverable) TRANSIENT_STARTS else DAMAGED_STARTS

    fun destructiveAllowed(issue: CorruptedSecretIssue): Boolean = issue.failedStarts >= startsNeeded(issue.recoverable)
}
