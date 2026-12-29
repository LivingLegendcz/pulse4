package app.pulse4.android.security

import app.pulse4.domain.runCatchingLogged
import app.pulse4.domain.tr
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

/**
 * Značka tohoto startu procesu: nový proces má novou. Test ji umí vyměnit a tím aplikaci „spustit znovu“
 * ([renewForTest]) nebo „restartovat telefon“ ([rebootForTest]).
 */
internal object ProcessStart {
    @Volatile
    var token: String = UUID.randomUUID().toString()
        private set

    /** Značka startu zařízení mimo Android (testy); v aplikaci ji dodává [DeviceBoot.id]. */
    @Volatile
    var boot: String = "c:1"
        private set

    fun renewForTest() {
        token = UUID.randomUUID().toString()
    }

    /** Restart telefonu: nový start zařízení a s ním i nový proces. */
    fun rebootForTest() {
        boot = "c:" + ((boot.removePrefix("c:").toLongOrNull() ?: 0L) + 1)
        renewForTest()
    }
}

/** V kolika různých startech procesu a v kolika různých startech zařízení se selhání objevilo. */
internal data class FailureCount(val starts: Int, val boots: Int) {
    companion object {
        val NONE = FailureCount(0, 0)
    }
}

/**
 * Trvalá evidence selhání kritického úložiště (G-05): v kolika různých startech procesu a v kolika různých startech
 * zařízení se selhání daného druhu objevilo. Jedno selhání není důkaz poškození; teprve opakování v dalších startech
 * procesu (a u selhání Keystore i po restartu telefonu) dovolí nabídnout akce, které něco mažou ([RecoveryPolicy]).
 * Úspěšný start evidenci smaže. Soubor leží mimo zálohy a neobsahuje nic tajného.
 */
internal class RecoveryLedger(
    private val file: File,
    private val token: () -> String = { ProcessStart.token },
    private val boot: () -> String = { ProcessStart.boot },
) {
    private class Entry(val starts: Int, val lastToken: String, val boots: Int, val lastBoot: String) {
        val count: FailureCount get() = FailureCount(starts, boots)
    }

    /** Poslední známý stav; platí i tehdy, když soubor nejde zapsat (plné úložiště). */
    private var cached: Map<String, Entry>? = null

    /** Zaznamená selhání v tomto startu procesu a vrátí, v kolika různých startech procesu a zařízení nastalo. */
    @Synchronized
    fun recordFailure(kind: String): FailureCount {
        val all = load().toMutableMap()
        val current = token()
        val previous = all[kind]
        val next = when {
            previous == null -> Entry(1, current, 1, currentBoot())
            previous.lastToken == current -> previous
            else -> nextStart(previous, current)
        }
        if (next !== previous) {
            all[kind] = next
            save(all)
        }
        return next.count
    }

    /** Další start procesu; restart zařízení se přičte jen tehdy, když ho značky prokazují. */
    private fun nextStart(previous: Entry, token: String): Entry {
        val bootNow = currentBoot()
        val relation = DeviceBoot.relation(previous.lastBoot, bootNow)
        return Entry(
            starts = minOf(previous.starts + 1, MAX_STARTS),
            lastToken = token,
            boots = if (relation == DeviceBoot.Relation.DIFFERENT) minOf(previous.boots + 1, MAX_STARTS) else previous.boots,
            lastBoot = if (relation == DeviceBoot.Relation.SAME) previous.lastBoot else bootNow,
        )
    }

    /** Značka nesmí rozbít formát souboru; nečitelná je „neznámý start“. */
    private fun currentBoot(): String = runCatchingLogged(TAG, "read boot mark") { boot() }.getOrDefault("")
        .filter { it.isLetterOrDigit() || it == ':' || it == '-' }

    @Synchronized
    fun failures(kind: String): FailureCount = load()[kind]?.count ?: FailureCount.NONE

    @Synchronized
    fun failedStarts(kind: String): Int = failures(kind).starts

    /** Úložiště je zase čitelné: počítání začíná od nuly. */
    @Synchronized
    fun clear() {
        cached = emptyMap()
        runCatchingLogged(TAG, "clear recovery ledger") { file.delete() }
    }

    private fun load(): Map<String, Entry> = cached ?: read().also { cached = it }

    private fun read(): Map<String, Entry> = runCatchingLogged(TAG, "read recovery ledger") {
        if (!file.isFile) return@runCatchingLogged emptyMap()
        file.readLines().mapNotNull(::parse).toMap()
    }.getOrDefault(emptyMap())

    /** Řádek `druh;starty;značka procesu[;starty zařízení;značka zařízení]`; starší verze psala jen první tři pole. */
    private fun parse(line: String): Pair<String, Entry>? {
        val parts = line.split(SEPARATOR)
        val starts = parts.getOrNull(1)?.toIntOrNull()?.takeIf { it > 0 }
        if (starts == null || (parts.size != LEGACY_FIELDS && parts.size != FIELDS)) return null
        val boots = parts.getOrNull(BOOTS_FIELD)?.toIntOrNull()?.coerceIn(1, starts) ?: 1
        return parts[0] to Entry(starts, parts[2], boots, parts.getOrNull(BOOT_MARK_FIELD).orEmpty())
    }

    private fun save(all: Map<String, Entry>) {
        cached = all
        runCatchingLogged(TAG, "write recovery ledger") {
            val tmp = File(file.parentFile, file.name + ".tmp")
            FileOutputStream(tmp).use { out ->
                val lines = all.entries.map { (kind, e) -> listOf(kind, e.starts, e.lastToken, e.boots, e.lastBoot).joinToString(SEPARATOR) }
                out.write(lines.joinToString("\n").toByteArray())
                out.flush()
                out.fd.sync()
            }
            if (!tmp.renameTo(file)) {
                file.delete()
                check(tmp.renameTo(file)) { tr("Zápis evidence obnovy selhal", "Writing the recovery record failed") }
            }
        }
    }

    companion object {
        const val FILE_NAME = "recovery.ledger"
        private const val TAG = "RecoveryLedger"
        private const val SEPARATOR = ";"
        private const val LEGACY_FIELDS = 3
        private const val FIELDS = 5
        private const val BOOTS_FIELD = 3
        private const val BOOT_MARK_FIELD = 4
        private const val MAX_STARTS = 1000
    }
}

/** Kdy smí obrazovka obnovy nabídnout akci, která něco maže. */
internal object RecoveryPolicy {
    /** Výslovné poškození (soubor nejde ověřit, klíč chybí): musí se zopakovat v dalším startu procesu. */
    const val DAMAGED_STARTS = 2

    /** Chyba hlášená jako přechodná nebo nezařaditelná (i nečitelná databáze): musí vydržet tři starty procesu. */
    const val TRANSIENT_STARTS = 3

    /**
     * Selhání, za kterým může být Android Keystore (klíč databáze, identita, hlavní klíč), musí přetrvat restart
     * telefonu: zaseknutá služba keystore nebo výpadek bezpečného hardwaru vypadá v každém startu procesu stejně jako
     * trvalé poškození a spraví ji až restart. Bez toho stačilo aplikaci dvakrát až třikrát zavřít a otevřít.
     */
    const val KEYSTORE_BOOTS = 2

    fun startsNeeded(recoverable: Boolean): Int = if (recoverable) TRANSIENT_STARTS else DAMAGED_STARTS

    /** Nečitelná databáze (poškozený soubor, plné úložiště) s Keystore nesouvisí, restart telefonu na ní nic nemění. */
    fun bootsNeeded(kind: CriticalSecretKind): Int = if (kind == CriticalSecretKind.DB_UNREADABLE) 1 else KEYSTORE_BOOTS

    fun destructiveAllowed(kind: CriticalSecretKind, recoverable: Boolean, count: FailureCount): Boolean =
        count.starts >= startsNeeded(recoverable) && count.boots >= bootsNeeded(kind)

    fun destructiveAllowed(issue: CorruptedSecretIssue): Boolean =
        destructiveAllowed(issue.kind, issue.recoverable, FailureCount(issue.failedStarts, issue.failedBoots))

    /** Selhání se už opakovalo v dost startech aplikace a chybí jen restart telefonu; obrazovka o něj požádá. */
    fun waitingForReboot(issue: CorruptedSecretIssue): Boolean =
        issue.failedStarts >= startsNeeded(issue.recoverable) && issue.failedBoots < bootsNeeded(issue.kind)
}
