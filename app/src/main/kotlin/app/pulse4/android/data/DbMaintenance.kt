package app.pulse4.android.data

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.PLog

/**
 * Pravidelný úklid tabulek, které jinak rostou donekonečna (audit D-22, D-23, D-26, D-27). Mažou se jen data,
 * která už nic neřídí: staré záznamy přijetí (kromě posledního od každého kontaktu), staré tombstony,
 * surové odpovědi poskytovatelů pro diagnostiku a dávno soft-smazaná pozorování.
 */
object DbMaintenance {
    private const val DAY_MS = 24L * 3600 * 1000
    internal const val RECEIPT_RETENTION_MS = 180 * DAY_MS
    internal const val TOMBSTONE_RETENTION_MS = 180 * DAY_MS
    internal const val SOURCE_RECORD_RETENTION_MS = 30 * DAY_MS
    internal const val DELETED_OBSERVATION_RETENTION_MS = 3 * 365 * DAY_MS
    internal const val MIN_INTERVAL_MS = DAY_MS

    data class Report(val receipts: Int, val tombstones: Int, val sourceRecords: Int, val observations: Int)

    @Volatile
    private var lastRunMs = 0L

    /** Spustí úklid nejvýš jednou za [MIN_INTERVAL_MS] v rámci procesu; chyby úklidu nikdy nepropadnou volajícímu. */
    fun runIfDue(db: AppDatabase, nowMs: Long): Report? {
        if (nowMs - lastRunMs < MIN_INTERVAL_MS) return null
        lastRunMs = nowMs
        return runCatchingCancellable { run(db, nowMs) }
            .onFailure { e -> PLog.w("DbMaintenance", e) { "maintenance failed" } }
            .getOrNull()
    }

    fun run(db: AppDatabase, nowMs: Long): Report {
        val receipts = db.inbox().pruneReceipts(nowMs - RECEIPT_RETENTION_MS)
        val tombstones = db.inbox().pruneTombstones(nowMs - TOMBSTONE_RETENTION_MS)
        val sources = db.sources().purgeBefore(nowMs - SOURCE_RECORD_RETENTION_MS)
        val observations = db.observations().purgeDeletedBefore(nowMs - DELETED_OBSERVATION_RETENTION_MS)
        return Report(receipts, tombstones, sources, observations)
    }
}
