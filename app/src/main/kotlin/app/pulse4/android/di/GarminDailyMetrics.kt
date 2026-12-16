package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.toRow
import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.garmin.GarminDayKeys
import app.pulse4.provider.AreaState
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.SyncArea

/**
 * Denní souhrny Garmin Personal (jedna hodnota za den a metriku). Od 0.2.1 mají stabilní [canonicalId] odvozené z
 * `(metrika, localDate)`; starší řádky (0.1.x klíčované časem začátku/konce) s ním koexistují, dokud se nesloučí.
 * Tady je sloučení (migrace i průběžně při ukládání dávky) a jednorázová obnova historie po opravě endpointů.
 *
 * Stejné pravidlo platí pro noční souhrny (spánek, dech ve spánku, noční HRV): jedna noc = jeden řádek na metriku,
 * klíčovaný dnem probuzení. Které metriky to jsou, určuje [GarminDayKeys] v konektoru.
 */
internal object GarminDailyMetrics {
    /** Příznak jednorázové obnovy RHR/kroků/stresu (deduplikace + reset kurzoru). */
    const val RESTORE_FLAG = "migration.daily_metrics_restore_v1"

    /** Metriky s jedním kanonickým řádkem za den. Kroky by se jinak v denním součtu započítaly dvakrát. */
    val DAILY_TYPES: List<MetricType> = listOf(
        MetricType.RESTING_HEART_RATE,
        MetricType.STEPS,
        MetricType.STRESS,
    )

    /** Oblasti, jejichž historie se po opravě znovu stáhne (Body Battery se nemění, proto v seznamu není). */
    val RESTORE_AREAS: List<SyncArea> = listOf(SyncArea.HEART_RATE, SyncArea.STEPS_STRESS)

    /** Příznak jednorázového sloučení nocí uložených dvakrát (spánek, noční HRV) a znovustažení jejich okna. */
    const val NIGHT_COLLAPSE_FLAG = "migration.garmin_night_key_v1"

    /** Oblasti nočních souhrnů; po sloučení se jejich okno stáhne znovu, aby poslední noci dostaly aktuální hodnoty. */
    val NIGHT_AREAS: List<SyncArea> = listOf(SyncArea.SLEEP, SyncArea.HRV)

    /** Všechno, co má u Garmin Personal jeden řádek na den nebo noc; pravidlo sdílí mapper konektoru. */
    private val allDailyTypes: Set<MetricType> = GarminDayKeys.ALL

    fun canonicalId(accountId: String, type: MetricType, localDate: String): String =
        ImportKey.of(Provider.GARMIN_PERSONAL, accountId, null, listOf(type.name, localDate))

    /**
     * Sloučí řádky téže metriky, účtu a dne pod kanonické ID. Smazaný nebo uživatelem vyloučený den se nikdy nevzkřísí
     * a vyloučení se přenese na kanonické ID (stejná pravidla jako dříve u Body Battery).
     */
    fun deduplicate(db: AppDatabase, types: List<MetricType>) {
        val rows = db.observations().ofTypesIncludingDeleted(types.map { it.name }, "1970-01-01", "2999-12-31")
        if (rows.isEmpty()) return
        val excludedIds = db.exclusions().allIds().toHashSet()
        val nowMs = System.currentTimeMillis()
        val toDelete = ArrayList<String>()
        val toUpsert = ArrayList<ObservationRow>()
        val exclusionsToPut = ArrayList<ExcludedRow>()
        val exclusionsToRemove = ArrayList<String>()
        val grouped = rows.filter { !it.localDate.isNullOrBlank() && it.provider == Provider.GARMIN_PERSONAL.name }
            .groupBy { listOf(it.type, it.accountId, it.localDate!!) }
        for ((key, group) in grouped) {
            val type = MetricType.valueOf(key[0])
            val accountId = key[1]
            val localDate = key[2]
            val canonicalId = canonicalId(accountId, type, localDate)
            val excludedInGroup = group.filter { it.id in excludedIds }
            val canonicalRow = group.firstOrNull { it.id == canonicalId }
            val isDayExcludedOrCanonicalDeleted = excludedInGroup.isNotEmpty() || canonicalRow?.deleted == true

            for (exRow in excludedInGroup) {
                if (exRow.id != canonicalId) {
                    if (canonicalId !in excludedIds) {
                        exclusionsToPut += ExcludedRow(canonicalId, nowMs)
                        excludedIds += canonicalId
                    }
                    exclusionsToRemove += exRow.id
                }
            }

            if (isDayExcludedOrCanonicalDeleted) {
                // Nikdy nevzkřísit smazaný nebo uživatelem vyloučený den.
                group.filter { !it.deleted }.forEach { toDelete += it.id }
                continue
            }

            val activeRows = group.filter { !it.deleted }
            if (activeRows.isEmpty()) continue

            val newest = activeRows.maxWithOrNull(
                compareBy<ObservationRow> { it.endUtcMs ?: it.startUtcMs }.thenBy { it.startUtcMs }
            ) ?: continue
            val nonCanonicalActiveIds = activeRows.map { it.id }.filter { it != canonicalId }
            if (nonCanonicalActiveIds.isNotEmpty() || canonicalRow == null || newest.id != canonicalId) {
                toUpsert += newest.copy(id = canonicalId, deleted = false)
                group.filter { it.id != canonicalId && !it.deleted }.forEach { toDelete += it.id }
            }
        }
        if (toUpsert.isNotEmpty() || toDelete.isNotEmpty() || exclusionsToPut.isNotEmpty() || exclusionsToRemove.isNotEmpty()) {
            db.runInTransaction {
                toDelete.distinct().chunked(500).forEach { db.observations().markDeleted(it) }
                if (toUpsert.isNotEmpty()) db.observations().upsert(toUpsert)
                exclusionsToPut.forEach { db.exclusions().put(it) }
                exclusionsToRemove.forEach { db.exclusions().remove(it) }
            }
        }
    }

    /**
     * Volá se při ukládání dávky, těsně před upsertem: aktivní řádky Garmin Personal téže metriky a dne s jiným ID než
     * ukládaný řádek se označí jako smazané. Díky tomu se denní hodnota (zejména kroky) nemůže po opravě endpointů znovu
     * zdvojit, ani když stará data dosud nebyla sloučena migrací.
     */
    fun supersedeNonCanonical(db: AppDatabase, items: List<MetricObservation>) {
        val daily = items.filter { it.type in allDailyTypes && it.provider == Provider.GARMIN_PERSONAL && !it.localDate.isNullOrBlank() }
        if (daily.isEmpty()) return
        val stale = ArrayList<String>()
        for ((type, perType) in daily.groupBy { it.type }) {
            val dates = perType.mapNotNull { it.localDate }
            val existing = db.observations().forTypeInRange(type.name, dates.min(), dates.max())
            val keep = perType.associate { (it.accountId to it.localDate!!) to it.id }
            for (row in existing) {
                if (row.provider != Provider.GARMIN_PERSONAL.name) continue
                val newId = keep[row.accountId to (row.localDate ?: continue)] ?: continue
                if (row.id != newId) stale += row.id
            }
        }
        if (stale.isNotEmpty()) stale.distinct().chunked(500).forEach { db.observations().markDeleted(it) }
    }

    /**
     * Uloží dávku Garmin Personal; volá se uvnitř transakce. Řádky téhož dne a metriky se starým klíčem se nejdřív
     * nahradí ([supersedeNonCanonical]) a zapíšou se jen řádky, které se proti uloženým liší: klouzavé okno čte
     * posledních deset dní při každé synchronizaci a nezměněné dny nemají budit přepočty ani sdílení.
     *
     * @return počet skutečně zapsaných řádků
     */
    fun storeBatch(db: AppDatabase, items: List<MetricObservation>): Int {
        if (items.isEmpty()) return 0
        supersedeNonCanonical(db, items)
        val stored = items.map { it.id }.distinct().chunked(ID_BATCH).flatMap { db.observations().byIds(it) }.associateBy { it.id }
        val changed = items.map { it.toRow() }.filter { stored[it.id] != it }
        if (changed.isNotEmpty()) db.observations().upsert(changed)
        return changed.size
    }

    /**
     * Sloučí noci, které starší verze uložila dvakrát: klíč spánku se dřív odvozoval z `id` Garminu, a ten se změnil,
     * kdykoli Garmin posunul začátek noci. Z aktivních řádků téže metriky, účtu a dne zůstane ten naposledy zapsaný
     * (tedy ten, který Garmin vracel jako poslední), ostatní se označí jako smazané. Pořadí zápisu dává `rowid`:
     * ukládání přes `REPLACE` přidělí při každém zápisu nové. Osamocené řádky se starým klíčem se nepřepisují;
     * nahradí je až příští stažení téže noci.
     *
     * @return počet řádků označených jako smazané
     */
    fun collapseNights(db: AppDatabase): Int {
        val types = GarminDayKeys.NIGHT_METRICS.map { it.name }
        val rows = db.observations().ofTypesIncludingDeleted(types, "1970-01-01", "2999-12-31")
            .filter { !it.deleted && it.provider == Provider.GARMIN_PERSONAL.name && !it.localDate.isNullOrBlank() }
        val duplicated = rows.groupBy { Triple(it.type, it.accountId, it.localDate) }.values.filter { it.size > 1 }
        if (duplicated.isEmpty()) return 0
        val writeOrder = HashMap<String, Int>()
        db.observations().idsInWriteOrder(types).forEachIndexed { index, id -> writeOrder[id] = index }
        val stale = ArrayList<String>()
        for (group in duplicated) {
            val keep = group.maxWith(compareBy<ObservationRow> { writeOrder[it.id] ?: -1 }.thenBy { it.id })
            group.filter { it.id != keep.id }.forEach { stale += it.id }
        }
        db.runInTransaction { stale.chunked(ID_BATCH).forEach { db.observations().markDeleted(it) } }
        return stale.size
    }

    /**
     * Jednorázově po přechodu na klíč `(metrika, calendarDate)`: sloučí dvojitě uložené noci a vynuluje kurzory
     * spánku a HRV, aby se okno `initialDays` stáhlo znovu pod novým klíčem. Příznak se nastaví až po úspěchu obou
     * kroků; po chybě se zkusí při příští synchronizaci znovu. Záloha pořízená před migrací příznak nenese, takže
     * po jejím obnovení proběhne sloučení samo ještě jednou.
     */
    fun collapseNightsOnce(
        db: AppDatabase,
        states: AreaStateStore,
        getFlag: (String) -> String?,
        setFlag: (String, String) -> Unit,
    ): Boolean {
        if (getFlag(NIGHT_COLLAPSE_FLAG) == "true") return false
        return runCatchingCancellable {
            collapseNights(db)
            for (area in NIGHT_AREAS) {
                val prev: AreaState = states.get(area)
                states.put(area, prev.copy(cursorMs = null, lastError = null, retryNotBeforeMs = null))
            }
            setFlag(NIGHT_COLLAPSE_FLAG, "true")
            true
        }.getOrDefault(false)
    }

    private const val ID_BATCH = 500

    /**
     * Jednorázová obnova po opravě endpointů: sloučí duplicity RHR/kroků/stresu a vynuluje kurzory oblastí, aby se
     * historie (okno `initialDays`) stáhla znovu. Příznak se nastaví až po úspěchu obou kroků; po chybě se zkusí znovu.
     */
    fun restoreOnce(
        db: AppDatabase,
        states: AreaStateStore,
        getFlag: (String) -> String?,
        setFlag: (String, String) -> Unit,
    ): Boolean {
        if (getFlag(RESTORE_FLAG) == "true") return false
        return runCatchingCancellable {
            deduplicate(db, DAILY_TYPES)
            for (area in RESTORE_AREAS) {
                val prev: AreaState = states.get(area)
                states.put(area, prev.copy(cursorMs = null, lastError = null, retryNotBeforeMs = null))
            }
            setFlag(RESTORE_FLAG, "true")
            true
        }.getOrDefault(false)
    }
}
