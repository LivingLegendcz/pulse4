package app.pulse4.android.di

import android.content.Context
import app.pulse4.android.R
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.WatchWindows
import app.pulse4.fit.FitHealth
import app.pulse4.garmin.ble.GarminDirectMapper
import app.pulse4.garmin.ble.GarminDirectMerge

/**
 * Uložení měření přečtených přímo z hodinek (Bluetooth i USB-C). Obě cesty čtou tytéž soubory, proto mají společné
 * slučování s uloženým stavem: pravidla jsou v [GarminDirectMerge], tady je jen načtení dotčených řádků a zápis.
 */
internal object GarminDirectStore {
    /** SQLite má limit počtu parametrů v IN, proto po dávkách. */
    private const val ID_BATCH = 500

    fun store(db: AppDatabase, items: List<MetricObservation>) {
        if (items.isEmpty()) return
        db.runInTransaction {
            val existing = GarminDirectMerge.idsToLoad(items).chunked(ID_BATCH)
                .flatMap { db.observations().byIds(it) }
                .associateBy({ it.id }, { it.toDomain() })
            val changed = GarminDirectMerge.mergeAll(existing, items)
            if (changed.isNotEmpty()) db.observations().upsert(changed.map { it.toRow() })
        }
    }

    /**
     * Oprava denních čítačů (kroky, kalorie, vzdálenost, patra) z uložených kopií souborů: kroky zapsané přesně o půlnoci
     * se dřív připsaly i novému dni. Dotčené řádky se spočítají znovu a starší soubory doplní i součty, které dřívější
     * verze nečetla, a nadmořskou výšku. Ostatních měření se nedotkne.
     */
    fun rebuildDayCounters(db: AppDatabase, files: List<FitHealth>, accountId: String, zoneId: String, origin: String, watchZoneId: String) =
        db.runInTransaction {
            val wrong = files.flatMapTo(HashSet()) { GarminDirectMapper.stepRowsAfterMidnight(it, accountId, watchZoneId) }
            wrong.chunked(ID_BATCH).forEach { db.observations().markDeleted(it) }
            store(db, files.flatMap { GarminDirectMapper.map(it, accountId, zoneId, origin, watchZoneId) }.filter { it.type in REBUILT })
        }

    private val REBUILT = WatchWindows.RUNNING_TOTALS + MetricType.STEPS + MetricType.ALTITUDE

    /**
     * Poznámka k výsledku synchronizace, když hodinky neposlaly fáze spánku. Bez ní by uživatel viděl jen počet
     * měření a nedozvěděl se, proč spánek chybí nebo je jen odhadem.
     */
    fun sleepNote(context: Context, withoutStages: Int, unreadable: Int): String? = when {
        withoutStages > 0 -> context.getString(R.string.garmin_direct_sleep_without_stages)
        unreadable > 0 -> context.getString(R.string.garmin_direct_sleep_unreadable)
        else -> null
    }
}
