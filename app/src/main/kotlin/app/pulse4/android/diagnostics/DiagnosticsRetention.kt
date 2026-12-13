package app.pulse4.android.diagnostics

import java.io.File

/**
 * Krátká životnost diagnostických balíčků. ZIP obsahuje rozšifrovaná zdravotní data, proto v cache nesmí zůstat:
 * po uložení se maže hned, po sdílení nejpozději po [TTL_MS] (cílová aplikace si soubor načte při odeslání)
 * a při každém startu aplikace se smažou všechny prošlé.
 */
object DiagnosticsRetention {
    const val TTL_MS = 15L * 60 * 1000
    const val PREFIX = "pulse4-diagnostika-"

    /** Smaže balíčky starší než [ttlMs] (nebo všechny při `ttlMs = 0`); vrací počet smazaných. */
    fun purge(dir: File, nowMs: Long, ttlMs: Long = TTL_MS): Int =
        dir.listFiles().orEmpty()
            .filter { it.isFile && it.name.startsWith(PREFIX) && nowMs - it.lastModified() >= ttlMs }
            .count { it.delete() }
}
