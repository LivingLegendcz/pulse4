package app.pulse4.android.brand

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.HealthConnectPrecedence
import app.pulse4.android.data.toRow
import app.pulse4.android.di.ActivityEditing
import app.pulse4.android.di.ImportService
import app.pulse4.android.di.RoomActivityStore
import app.pulse4.android.di.WeakerCopies
import app.pulse4.brand.BrandSource
import app.pulse4.brand.BrandWatchData
import app.pulse4.brand.BrandWatchMapper
import app.pulse4.brand.SourceBrand
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.TrackPoint
import app.pulse4.fit.FitImporter
import app.pulse4.fit.FitResult
import app.pulse4.sync.Wire
import app.pulse4.withings.HcKind
import app.pulse4.withings.HealthConnectActivities
import kotlinx.serialization.builtins.ListSerializer

/** Ukládání dat jedné značky. Jen přidává a přepisuje; maže se pouze dřívější podoba spánku, který přišel znovu. */
internal class BrandStore(private val db: AppDatabase, private val brand: SourceBrand) {
    private val activities = RoomActivityStore(db)

    /** Trénink, který tu je, nebo ho uživatel smazal. */
    fun has(externalId: String): Boolean = BrandWatchMapper.activityId(brand, externalId).let { activities.get(it) != null || activities.edit(it) != null }

    /** @return čísla tréninků, které se neuložily, protože je už přinesl lepší zdroj nebo je uživatel smazal */
    suspend fun store(data: BrandWatchData, source: BrandSource, zone: String): Set<String> {
        HealthConnectPrecedence.install(db)
        val rows = BrandWatchMapper.rows(data, brand.provider, source, zone)
        val skipped = HashSet<String>()
        db.runInTransaction {
            storeRows(rows, source)
            for (item in data.activities) {
                val a = BrandWatchMapper.activity(brand, source, item.activity) ?: continue
                if (betterExists(a)) {
                    skipped += a.externalId.orEmpty()
                    continue
                }
                if (!putFile(item.fit, a, zone)) ActivityEditing.put(activities, a, item.track.takeIf { it.isNotEmpty() }?.let { Wire.json.encodeToString(TRACK, it) })
                if (activities.get(a.id) == null) skipped += a.externalId.orEmpty() // kopie smazaného tréninku
            }
        }
        return skipped
    }

    private fun putFile(fit: ByteArray?, a: Activity, zone: String): Boolean {
        val parsed = fit?.let(FitImporter::parse) as? FitResult.Ok ?: return false
        ImportService.importParsedFitSessions(
            parsed, hash = a.externalId.orEmpty(), nowMs = System.currentTimeMillis(), targetId = a.id, store = activities, accountId = a.accountId, zoneId = zone, sourceProvider = a.provider,
        )
        return true
    }

    private fun storeRows(rows: List<MetricObservation>, source: BrandSource) {
        if (rows.isEmpty()) return
        val dao = db.observations()
        val excluded = db.exclusions().allIds().toSet()
        val types = rows.mapTo(HashSet()) { it.type.name } + SLEEP
        val stored = dao.ofProvider(brand.provider.name, types.toList(), rows.minOf { it.localDate!! }, rows.maxOf { it.localDate!! })
            .filter { it.accountId == source.id }.associateBy { it.id }
        val ids = rows.mapTo(HashSet()) { it.id }
        val nights = rows.filter { it.type.name in SLEEP }.mapTo(HashSet()) { it.localDate }
        stored.values.filter { it.type in SLEEP && it.localDate in nights && it.id !in ids && it.id !in excluded }.map { it.id }.chunked(ID_BATCH).forEach(dao::remove)
        // Jen změny: beze změny se nic nepřepočítává ani nesdílí.
        rows.filter { it.id !in excluded }.map { it.toRow() }.filter { it != stored[it.id]?.copy(deleted = false) }.let { if (it.isNotEmpty()) dao.upsert(it) }
    }

    private fun betterExists(a: Activity): Boolean {
        val rank = ActivityCopies.rank(a.id)
        return activities.between(a.startUtcMs - WeakerCopies.LONGEST_MS, HealthConnectActivities.end(a)).any { row ->
            ActivityCopies.rank(row.id) > rank && ActivityEditing.activity(row.json)?.let { HealthConnectActivities.same(it, a) } == true
        }
    }

    private companion object {
        const val ID_BATCH = 500
        val SLEEP = HcKind.SLEEP.types.mapTo(HashSet()) { it.name }
        val TRACK = ListSerializer(TrackPoint.serializer())
    }
}
