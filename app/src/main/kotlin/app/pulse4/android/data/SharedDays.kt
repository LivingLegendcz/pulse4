package app.pulse4.android.data

import androidx.room.Dao
import androidx.room.Query
import app.pulse4.ui.DayWindow
import app.pulse4.ui.SharedActivityDays
import app.pulse4.ui.SharedDataFreshness
import java.time.LocalDate
import java.util.WeakHashMap
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

data class SharedObjectVersion(val objectId: String, val version: Long)

data class SharedActivityDay(val objectId: String, val day: String?)

/** Dotazy pro den nejnovějších dat, která mi kontakt sdílí (H1-V04). Čtou jen to, co je k tomu potřeba. */
@Dao
interface SharedDayDao {
    /** Nejnovější dny denních projekcí od [a], sestupně. Den je v `objectId`, dotaz si vystačí s indexem. */
    @Query(
        "SELECT objectId FROM received_object WHERE author = :a AND objectType = 'daily' " +
            "AND objectId GLOB '[0-9][0-9][0-9][0-9]-[0-9][0-9]-[0-9][0-9]' AND objectId <= :maxDay " +
            "ORDER BY objectId DESC LIMIT :limit",
    )
    fun newestDailyDays(a: String, maxDay: String, limit: Int): List<String>

    /** Sdílené aktivity od [a] a jejich verze, bez payloadu. */
    @Query("SELECT objectId, version FROM received_object WHERE author = :a AND objectType = 'activity'")
    fun activityVersions(a: String): List<SharedObjectVersion>

    /**
     * Den aktivit [ids] vyříznutý z payloadu bez dekódování (kompaktní JSON: `"localDate":"2026-03-19"`);
     * `null`, když payload takový zápis neobsahuje.
     */
    @Query(
        """SELECT objectId, CASE WHEN instr(payload, '"localDate":"') > 0 """ +
            """THEN substr(payload, instr(payload, '"localDate":"') + 13, 10) END AS day """ +
            "FROM received_object WHERE author = :a AND objectType = 'activity' AND objectId IN (:ids)",
    )
    fun activityDays(a: String, ids: List<String>): List<SharedActivityDay>

    /** Vydá hodnotu po každém zápisu do přijatých objektů; slouží jen jako podnět k přepočtu. */
    @Query("SELECT COUNT(*) FROM received_object WHERE author = :a")
    fun receivedCountFlow(a: String): Flow<Int>
}

/**
 * Den nejnovějších dat, která mi kontakt sdílí: denní projekce nebo aktivita (H1-V04). Potvrzení mých zpráv,
 * změny členství ani odebrání dat se nepočítají, a den, který nemůže být pravda (viz
 * [SharedDataFreshness.MAX_DAYS_AHEAD]), také ne.
 *
 * Payloady aktivit se čtou jen u nových a změněných objektů ([SharedActivityDays]); zapamatované dny patří
 * k jedné otevřené databázi a zaniknou s ní.
 */
object NewestSharedDays {
    /** Kolik nejnovějších dnů denních projekcí se zkouší, než se narazí na platné datum. */
    private const val DAILY_CANDIDATES = 8
    private const val ID_CHUNK = 500

    private val perDatabase = WeakHashMap<AppDatabase, ConcurrentHashMap<String, SharedActivityDays>>()

    private fun activityDays(db: AppDatabase, author: String): SharedActivityDays {
        val perAuthor = synchronized(perDatabase) { perDatabase.getOrPut(db) { ConcurrentHashMap() } }
        return perAuthor.getOrPut(author) { SharedActivityDays() }
    }

    fun of(db: AppDatabase, author: String, today: LocalDate): String? {
        val dao = db.sharedDays()
        val maxDay = SharedDataFreshness.latestPlausibleDay(today)
        val daily = dao.newestDailyDays(author, maxDay, DAILY_CANDIDATES).filter { DayWindow.parse(it) != null }
        val current = dao.activityVersions(author).map { SharedActivityDays.Stored(it.objectId, it.version) }
        val fromActivities = activityDays(db, author).days(current) { ids -> readActivityDays(db, author, ids) }
        return SharedDataFreshness.newestDay(daily, fromActivities, today)
    }

    /** Přepočítá se po každé změně přijatých objektů; stejný den se podruhé nevydá. */
    fun flow(db: AppDatabase, author: String, today: LocalDate): Flow<String?> =
        db.sharedDays().receivedCountFlow(author)
            .conflate()
            .map { of(db, author, today) }
            .distinctUntilChanged()
            .flowOn(Dispatchers.IO)

    private fun readActivityDays(db: AppDatabase, author: String, ids: List<String>): Map<String, String?> {
        val quick = ids.chunked(ID_CHUNK).flatMap { db.sharedDays().activityDays(author, it) }.associate { it.objectId to it.day }
        // Payload v jiném zápisu JSON (mezery, jiné pořadí polí) se přečte celý, ať se den shodne se seznamem aktivit.
        return ids.associateWith { id ->
            quick[id]?.takeIf { DayWindow.parse(it) != null }
                ?: db.inbox().received(author, "activity", id)?.payload?.let(SharedDataFreshness::activityDay)
        }
    }
}
