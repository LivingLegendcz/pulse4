package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query

/**
 * Dotazy zálohy a obnovy. Čtení stránkuje podle primárního klíče, takže se nikdy nenačítá celá tabulka do paměti
 * a souběžný zápis žádný řádek nevynechá ani nezdvojí. Vkládání při obnově místní řádek nikdy nepřepíše
 * (`IGNORE`); vrácené `-1` znamená, že řádek už existoval.
 */
data class ObservationOrigin(val id: String, val origin: String?)

@Suppress("TooManyFunctions") // jedna funkce na dotaz
@Dao
interface BackupDao {
    @Query("SELECT * FROM observation WHERE id > :after ORDER BY id LIMIT :limit")
    fun observationsAfter(after: String, limit: Int): List<ObservationRow>

    @Query("SELECT * FROM excluded_measurement WHERE observationId > :after ORDER BY observationId LIMIT :limit")
    fun exclusionsAfter(after: String, limit: Int): List<ExcludedRow>

    @Query("SELECT * FROM activity WHERE id > :after ORDER BY id LIMIT :limit")
    fun activitiesAfter(after: String, limit: Int): List<ActivityRow>

    @Query("SELECT activityId FROM track WHERE activityId > :after ORDER BY activityId LIMIT :limit")
    fun trackIdsAfter(after: String, limit: Int): List<String>

    @Query(
        "SELECT * FROM plan_revision WHERE planId > :planId OR (planId = :planId AND revision > :revision) " +
            "ORDER BY planId, revision LIMIT :limit",
    )
    fun planRevisionsAfter(planId: String, revision: Long, limit: Int): List<PlanRevisionRow>

    @Query("SELECT * FROM plan_revision WHERE planId = :planId AND revision = :revision")
    fun planRevision(planId: String, revision: Long): PlanRevisionRow?

    @Query("SELECT * FROM workout_template WHERE id > :after ORDER BY id LIMIT :limit")
    fun templatesAfter(after: String, limit: Int): List<TemplateRow>

    @Query("SELECT * FROM export_record WHERE exportId > :after ORDER BY exportId LIMIT :limit")
    fun exportsAfter(after: String, limit: Int): List<ExportRow>

    @Query("SELECT * FROM setting WHERE `key` IN (:keys) ORDER BY `key`")
    fun settings(keys: List<String>): List<SettingRow>

    @Query("SELECT COUNT(*) FROM observation") fun observationCount(): Int
    @Query("SELECT COUNT(*) FROM activity") fun activityCount(): Int
    @Query("SELECT COUNT(*) FROM activity WHERE id = :id") fun activityExists(id: String): Int

    @Query("SELECT id, origin FROM observation WHERE id IN (:ids)")
    fun observationOrigins(ids: List<String>): List<ObservationOrigin>

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertObservations(rows: List<ObservationRow>): List<Long>

    /** Doplní původ měření jen tam, kde ho místní řádek nemá; existující původ se nikdy nepřepisuje. */
    @Query("UPDATE observation SET origin = :origin WHERE id = :id AND origin IS NULL")
    fun fillMissingOrigin(id: String, origin: String): Int

    /** Vyloučené měření („není moje“) je vždy smazané, ať řádek přišel odkudkoli. */
    @Query("UPDATE observation SET deleted = 1 WHERE deleted = 0 AND id IN (SELECT observationId FROM excluded_measurement)")
    fun deleteExcludedObservations(): Int

    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertExclusions(rows: List<ExcludedRow>): List<Long>
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertActivity(row: ActivityRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertTrack(row: TrackRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertPlanRevision(row: PlanRevisionRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertTemplate(row: TemplateRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertExport(row: ExportRow): Long
    @Insert(onConflict = OnConflictStrategy.IGNORE) fun insertSetting(row: SettingRow): Long

    @Query("UPDATE export_record SET planId = :planId, json = :json WHERE exportId = :exportId")
    fun moveExport(exportId: String, planId: String, json: String)

    @Query("DELETE FROM setting WHERE `key` IN (:keys)")
    fun deleteSettings(keys: List<String>): Int
}
