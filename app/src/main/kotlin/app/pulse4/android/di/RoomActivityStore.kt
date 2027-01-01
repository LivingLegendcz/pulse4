package app.pulse4.android.di

import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.TrackCodec
import app.pulse4.android.data.TrackRow

/**
 * Uložené aktivity, jejich trasy a úpravy v databázi aplikace. Celá trasa oříznuté aktivity leží v databázi komprimovaná.
 * Trénink, který uživatel smazal, se z žádného zdroje neuloží znovu; [guarded] = `false` jen pro jeho vrácení uživatelem.
 */
@Suppress("TooManyFunctions") // jedna funkce na dotaz
internal class RoomActivityStore(private val db: AppDatabase, private val guarded: Boolean = true) : ActivityImportStore {
    private val activities get() = db.activities()
    private val edits get() = db.activityEdits()

    override fun allIds(): List<String> = activities.allIds()
    override fun get(id: String): ActivityRow? = activities.get(id)
    override fun track(id: String): TrackRow? = activities.track(id)
    override fun hasTrack(id: String): Boolean = activities.hasTrack(id)
    override fun upsert(row: ActivityRow) {
        if (guarded && DeletedActivities.covers(this, row)) return
        activities.upsert(row)
        HealthConnectCopies.absorb(this, row) { from, to -> activities.fromHealthConnect(from, to) }
    }

    /** Trasa patří k uložené aktivitě; k té, která se kvůli smazání neuložila, se neuloží ani ona. */
    override fun upsertTrack(row: TrackRow) {
        if (activities.exists(row.activityId)) activities.upsertTrack(row)
    }
    override fun inTransaction(block: () -> Unit) = db.runInTransaction(block)
    override fun between(fromMs: Long, toMs: Long): List<ActivityRow> = activities.between(fromMs, toMs)
    override fun delete(id: String) {
        activities.delete(id)
        activities.deleteTrack(id)
        edits.delete(id)
    }

    override fun edit(id: String): ActivityEditRow? = edits.get(id)?.let { it.copy(originalTrack = it.originalTrack?.let(TrackCodec::decode)) }
    override fun saveEdit(row: ActivityEditRow) = edits.save(row.copy(originalTrack = row.originalTrack?.let(TrackCodec::encode)))
    override fun deleted(): List<ActivityEditRow> = edits.deleted()
    override fun deleteEdit(id: String) = edits.delete(id)
    override fun waitingEditIds(): List<String> = edits.waitingIds()
    override fun trimmedStartingBetween(fromMs: Long, toMs: Long): List<String> = edits.trimmedStartingBetween(fromMs, toMs)
    override fun renamed(from: String, to: String) = PraiseService.follow(db, from, to)
}
