package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query

/**
 * Úprava jedné aktivity uživatelem. Řádek v tabulce `activity` už úpravu obsahuje; tady je, co z ní má přežít další
 * stažení ([json] = `ActivityEdit`), a u oříznuté aktivity celá původní podoba, ze které jde ořez kdykoli vrátit.
 * Smazaná aktivita (`DeletedActivities`) má řádek jen tady.
 */
@Entity(tableName = "activity_edit")
data class ActivityEditRow(
    @PrimaryKey val activityId: String,
    val json: String,
    /** Něco z úpravy ještě nedostal účet Garmin. */
    val waiting: Boolean,
    /** Jen u oříznuté a smazané aktivity: začátek před ořezem. Podle něj se pozná tentýž trénink z jiného zdroje. */
    val originalStartUtcMs: Long? = null,
    val originalJson: String? = null,
    /** Celá trasa komprimovaná stejně jako v tabulce `track` ([TrackCodec]). */
    val originalTrack: String? = null,
)

@Dao
interface ActivityEditDao {
    @Insert(onConflict = OnConflictStrategy.REPLACE) fun save(row: ActivityEditRow)
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertMissing(row: ActivityEditRow): Long
    @Query("SELECT * FROM activity_edit WHERE activityId = :id") fun get(id: String): ActivityEditRow?
    @Query("SELECT activityId FROM activity_edit WHERE waiting = 1 ORDER BY activityId") fun waitingIds(): List<String>
    @Query("SELECT activityId FROM activity_edit WHERE originalStartUtcMs BETWEEN :fromMs AND :toMs") fun trimmedStartingBetween(fromMs: Long, toMs: Long): List<String>
    @Query("SELECT activityId FROM activity_edit WHERE activityId > :after ORDER BY activityId LIMIT :limit") fun idsAfter(after: String, limit: Int): List<String>
    /** Aktivity smazané uživatelem, bez tras. V textu poznámky má uvozovka zpětné lomítko, takže vzor najde jen klíč. */
    @Query("SELECT activityId, json, waiting, originalStartUtcMs, originalJson, NULL AS originalTrack FROM activity_edit WHERE json LIKE '%\"deletion\":{%'")
    fun deleted(): List<ActivityEditRow>
    @Query("DELETE FROM activity_edit WHERE activityId = :id") fun delete(id: String)
    @Query("DELETE FROM activity_edit") fun deleteAll()
}
