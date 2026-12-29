package app.pulse4.android.diagnostics

import app.pulse4.domain.tr
import app.pulse4.ui.CrashRecord
import java.io.File

/**
 * Místní záznam pádů aplikace (I-09). Vývojář se o pádu dozvěděl jen z Play vitals, a to bez souvislostí; na
 * Androidu 9 a 10 navíc systém ukončení procesu neeviduje vůbec (ApplicationExitInfo je až od Androidu 11). Teď se
 * při pádu zapíše čas, číslo sestavení, vlákno, třídy výjimek v řetězu příčin a několik míst v kódu. Text výjimek se
 * nezapisuje (mohou v něm být jména, identity nebo naměřené hodnoty). Uživatel záznamy uvidí a pošle jen jako
 * součást zprávy o stavu, kterou si sám zkopíruje; aplikace nic neodesílá.
 *
 * Soubor je v `noBackupFilesDir/diagnostics` (mimo zálohy), drží posledních [MAX_RECORDS] pádů (každý nejvýš
 * [MAX_RECORD_CHARS] znaků) a je nešifrovaný:
 * neobsahuje údaje uživatele a zapisuje se ve chvíli, kdy proces končí, takže nesmí záviset na Keystore ani databázi.
 * V release sestavení jsou názvy tříd aplikace zkrácené (R8); převedou se zpět mapovacím souborem daného sestavení.
 */
object CrashRecorder {
    const val FILE_NAME = "crashes.txt"
    private const val MAX_RECORDS = 5
    private const val MAX_CHAIN = 4
    private const val MAX_FRAMES = 4

    /** Horní mez jednoho záznamu; názvy tříd a metod jsou krátké, mez jen drží velikost souboru pod kontrolou. */
    private const val MAX_RECORD_CHARS = 1_000

    /** Větší soubor není náš záznam (poškození, cizí zápis): při pádu se nečte do paměti a začne se znovu. */
    private const val MAX_FILE_BYTES = 64L * 1024
    private const val SEPARATOR = '\t'
    private const val MAIN_THREAD = "main"

    /** Rámce platformy a knihoven, které o místě chyby v aplikaci nic neříkají. */
    private val PLATFORM = listOf("java.", "javax.", "jdk.", "sun.", "android.", "androidx.", "com.android.", "dalvik.", "libcore.", "kotlin.", "kotlinx.")

    @Volatile
    private var installed = false

    /**
     * Zaregistruje záznam pádů. Předchozí obsluha (systémová: ukončení procesu, hlášení do Play vitals) běží dál;
     * selhání záznamu pád nezakryje. Adresář se zjistí až při pádu, aby start aplikace nesahal na disk.
     */
    @Synchronized
    fun install(dir: () -> File, versionCode: Int, clock: () -> Long = System::currentTimeMillis) {
        if (installed) return
        installed = true
        Thread.setDefaultUncaughtExceptionHandler(handler(Thread.getDefaultUncaughtExceptionHandler(), dir, versionCode, clock))
    }

    /** Obsluha, která pád zapíše a předá [previous]. */
    internal fun handler(
        previous: Thread.UncaughtExceptionHandler?,
        dir: () -> File,
        versionCode: Int,
        clock: () -> Long,
    ): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, error ->
        try {
            record(File(dir(), FILE_NAME), error, thread.name == MAIN_THREAD, clock(), versionCode)
        } catch (_: Throwable) {
            // Záznam je jen pomůcka: cokoli se při něm pokazí, pád dál zpracuje systém.
        }
        previous?.uncaughtException(thread, error)
    }

    /** Přidá záznam pádu a ponechá posledních [MAX_RECORDS]. */
    internal fun record(file: File, error: Throwable, onMainThread: Boolean, atMs: Long, versionCode: Int) {
        val thread = if (onMainThread) tr("[hlavní vlákno]", "[main thread]") else tr("[vlákno na pozadí]", "[background thread]")
        val line = "$atMs$SEPARATOR$versionCode$SEPARATOR$thread ${summarize(error)}".take(MAX_RECORD_CHARS)
        val kept = (readLines(file) + line).takeLast(MAX_RECORDS)
        file.parentFile?.mkdirs()
        file.writeText(kept.joinToString("\n", postfix = "\n"))
    }

    /** Zaznamenané pády, nejstarší první; poškozené řádky se přeskočí. */
    fun records(dir: File): List<CrashRecord> = readLines(File(dir, FILE_NAME)).mapNotNull { line ->
        val parts = line.split(SEPARATOR, limit = 3)
        val atMs = parts.getOrNull(0)?.toLongOrNull()
        val versionCode = parts.getOrNull(1)?.toIntOrNull()
        val summary = parts.getOrNull(2)?.takeIf { it.isNotBlank() }
        if (atMs == null || versionCode == null || summary == null) null else CrashRecord(atMs, versionCode, summary)
    }

    /**
     * Třídy výjimek v řetězu příčin a místa v kódu aplikace, kde vznikla nejhlubší příčina (případně vnější výjimka,
     * nebo aspoň první rámec). Bez textu výjimek.
     */
    internal fun summarize(error: Throwable): String {
        val chain = generateSequence(error) { t -> t.cause?.takeIf { it !== t } }.take(MAX_CHAIN).toList()
        val frames = appFrames(chain.last()).ifEmpty { appFrames(error) }.ifEmpty { chain.last().stackTrace.take(1) }
        val classes = chain.joinToString(" <- ") { it.javaClass.name }
        val where = frames.joinToString(" < ") { "${it.className}.${it.methodName}(${it.fileName ?: "?"}:${it.lineNumber})" }
        return if (where.isEmpty()) classes else "$classes @ $where"
    }

    private fun appFrames(t: Throwable): List<StackTraceElement> =
        t.stackTrace.filter { frame -> PLATFORM.none { frame.className.startsWith(it) } }.take(MAX_FRAMES)

    private fun readLines(file: File): List<String> =
        if (file.isFile && file.length() <= MAX_FILE_BYTES) file.readLines().filter { it.isNotBlank() } else emptyList()
}
