package app.pulse4.android.di

import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.data.ActivityRow
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.sync.Wire
import app.pulse4.withings.HealthConnectActivities
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** Má se aktivita smazat i v účtu Garmin a jak to dopadlo. */
@Serializable
enum class GarminDeletion { NO, WAITING, DONE, REFUSED }

/** Uživatel aktivitu smazal. [purged] = zbyl jen záznam, podle kterého se pozná a nevrátí z dalšího stažení. */
@Serializable
data class ActivityDeletion(val atMs: Long, val garmin: GarminDeletion = GarminDeletion.NO, val purged: Boolean = false)

/** Smazaná aktivita, kterou jde ještě vrátit. */
data class DeletedActivity(val activity: Activity, val deletion: ActivityDeletion)

/**
 * Aktivity smazané uživatelem.
 *
 * Řádek i trasa z databáze opravdu zmizí, takže s nimi přestanou počítat přehledy a příjemci sdílení dostanou odvolání.
 * Zůstane po nich záznam v `activity_edit` s příznakem [ActivityDeletion]: 30 dní s celou aktivitou, aby šla vrátit,
 * potom jen s časem a délkou. Podle něj úložiště odmítne tentýž trénink, ať ho znovu přinese kterýkoli zdroj.
 */
@Suppress("TooManyFunctions") // jedno místo pro všechno, co se s aktivitou po smazání děje
internal object DeletedActivities {
    const val KEEP_MS = 30L * 86_400_000L
    private val GARMIN_ID = Regex("garmin-\\d+")

    fun of(row: ActivityEditRow?): ActivityDeletion? = row?.let(ActivityEditing::decode)?.deletion

    /** `false`, když aktivita mezitím zmizela nebo jde o úsek vícesportovního celku. */
    fun delete(store: ActivityImportStore, id: String, inGarmin: Boolean, nowMs: Long): Boolean {
        var done = false
        store.inTransaction {
            if (ImportService.isMultisportLegId(id) || store.get(id) == null) return@inTransaction
            for (rowId in GarminActivityReconcile.legIds(store, id) + id) {
                val live = store.get(rowId) ?: continue
                val old = store.edit(rowId)
                val track = old?.originalTrack ?: store.track(rowId)?.json
                val garmin = if (inGarmin && rowId == id) GarminDeletion.WAITING else GarminDeletion.NO
                store.delete(rowId)
                save(
                    store,
                    ActivityEditRow(rowId, "", false, old?.originalStartUtcMs ?: live.startUtcMs, old?.originalJson ?: live.json, track),
                    (old?.let(ActivityEditing::decode) ?: ActivityEdit()).copy(deletion = ActivityDeletion(nowMs, garmin)),
                )
            }
            done = true
        }
        return done
    }

    /** Vrátí aktivitu i s úpravami. [open] je úložiště bez ochrany před smazanými, jinak by ji zastavila jiná smazaná kopie. */
    fun restore(open: ActivityImportStore, id: String): Boolean {
        var done = false
        open.inTransaction {
            for (rowId in ownIds(open, id)) {
                val row = open.edit(rowId) ?: continue
                val edit = ActivityEditing.decode(row)
                if (edit.deletion?.purged != false) continue
                val full = row.originalJson?.let(ActivityEditing::activity) ?: continue
                val kept = edit.copy(deletion = null)
                open.deleteEdit(rowId)
                if (!kept.isEmpty) save(open, if (kept.trim != null) row else ActivityEditRow(rowId, "", false), kept)
                ActivityEditing.put(open, full, row.originalTrack)
                done = true
            }
        }
        return done
    }

    /** Zahodí uložený obsah smazané aktivity; zbude čas a délka, podle kterých se pozná její další kopie. */
    fun purge(store: ActivityImportStore, id: String) = store.inTransaction {
        // Úseky vícesportovního celku pozná úložiště podle celku.
        (ownIds(store, id) - id).forEach(store::deleteEdit)
        val row = store.edit(id) ?: return@inTransaction
        val deletion = of(row) ?: return@inTransaction
        val a = row.originalJson?.let(ActivityEditing::activity)
        val trace = a?.let { Activity(it.id, it.provider, it.accountId, it.externalId, it.sport, it.startUtcMs, it.zoneId, it.totalTimeS) }
        save(
            store,
            row.copy(originalJson = trace?.let { Wire.json.encodeToString(Activity.serializer(), it) }, originalTrack = null),
            ActivityEdit(deletion = deletion.copy(purged = true)),
        )
    }

    /** Smazané před více než 30 dny. Vrací, co právě ztratilo obsah. */
    fun purgeOld(store: ActivityImportStore, nowMs: Long): List<DeletedActivity> =
        restorable(store).filter { nowMs - it.deletion.atMs > KEEP_MS }.onEach { purge(store, it.activity.id) }

    /** Smazané aktivity, které jde vrátit, od naposledy smazané. */
    fun restorable(store: ActivityImportStore): List<DeletedActivity> = store.deleted().filterNot { ImportService.isMultisportLegId(it.activityId) }
        .mapNotNull { row ->
            val deletion = of(row)?.takeUnless { it.purged } ?: return@mapNotNull null
            row.originalJson?.let(ActivityEditing::activity)?.let { DeletedActivity(it, deletion) }
        }.sortedByDescending { it.deletion.atMs }

    /**
     * Je [a] aktivita, kterou uživatel smazal, nebo její kopie z jiného zdroje? Kopie, která se má připojit k aktivitě,
     * jež v telefonu zůstala, smazaná není (uživatel smazal jen jednu ze dvou podob).
     */
    @Suppress("ReturnCount") // každé pravidlo zvlášť, aby šlo číst
    fun covers(store: ActivityImportStore, a: Activity): Boolean {
        val deleted = store.deleted()
        if (deleted.isEmpty() || store.get(a.id) != null) return false
        val whole = ImportService.parentIdFromLegId(a.id)
        if (deleted.any { it.activityId == a.id || it.activityId == whole }) return true
        if (whole != null) return false
        val match = deleted.firstOrNull { isSame(it, a) } ?: return false
        if (GarminActivityReconcile.twin(store, a.startUtcMs, excludeId = a.id) != null) return false
        // Trénink smazaný ještě jako soubor z hodinek dostal v účtu číslo: teprve pod ním jde smazat i tam.
        if (match.activityId.startsWith("fit-") && GARMIN_ID.matches(a.id)) moveTo(store, match.activityId, a)
        return true
    }

    fun covers(store: ActivityImportStore, row: ActivityRow): Boolean =
        store.deleted().isNotEmpty() && ActivityEditing.activity(row.json)?.let { covers(store, it) } == true

    /** Soubor, který uživatel sám vybral, smazání ruší: trénink v něm chce zpátky. */
    fun forget(store: ActivityImportStore, a: Activity) = store.inTransaction {
        store.deleted().filter { it.activityId == a.id || isSame(it, a) }.flatMap { ownIds(store, it.activityId) }.forEach(store::deleteEdit)
    }

    private fun isSame(row: ActivityEditRow, a: Activity): Boolean {
        val start = row.originalStartUtcMs ?: return false
        if (abs(start - a.startUtcMs) <= GarminActivityReconcile.TWIN_TOLERANCE_MS) return true
        // Kopie přes Health Connect nebo z hodinek jiné značky má jiný začátek i konec; pozná se podle překryvu.
        val loose = listOf(row.activityId, a.id).any(ActivityCopies::isOtherSource)
        return loose && row.originalJson?.let(ActivityEditing::activity)?.let { HealthConnectActivities.same(it, a) } == true
    }

    private fun moveTo(store: ActivityImportStore, fromId: String, cloud: Activity) = store.inTransaction {
        for (rowId in ownIds(store, fromId)) {
            val row = store.edit(rowId) ?: continue
            val suffix = rowId.removePrefix(fromId)
            val moved = row.originalJson?.let(ActivityEditing::activity)?.let { old ->
                old.copy(
                    id = cloud.id + suffix, provider = cloud.provider, externalId = cloud.externalId?.let { it + suffix }, accountId = cloud.accountId,
                    tags = old.tags.map { if (it.startsWith("parent:")) "parent:${cloud.id}" else it }.toSet(),
                )
            }
            store.deleteEdit(rowId)
            store.saveEdit(row.copy(activityId = cloud.id + suffix, originalJson = moved?.let { Wire.json.encodeToString(Activity.serializer(), it) }))
        }
    }

    // ---------- účet Garmin ----------

    /** Výsledek smazání v účtu. Po úspěchu už není co vracet: příští stažení by vrácenou aktivitu zase odebralo. */
    fun finishInGarmin(store: ActivityImportStore, id: String, accepted: Boolean) = store.inTransaction {
        val row = store.edit(id) ?: return@inTransaction
        val edit = ActivityEditing.decode(row)
        val deletion = edit.deletion ?: return@inTransaction
        save(store, row, edit.copy(deletion = deletion.copy(garmin = if (accepted) GarminDeletion.DONE else GarminDeletion.REFUSED)))
        if (accepted) purge(store, id)
    }

    private fun ownIds(store: ActivityImportStore, id: String): List<String> =
        store.deleted().map { it.activityId }.filter { it == id || ImportService.parentIdFromLegId(it) == id }

    private fun save(store: ActivityImportStore, row: ActivityEditRow, edit: ActivityEdit) {
        val waiting = edit.deletion?.let { it.garmin == GarminDeletion.WAITING } ?: edit.waiting.isNotEmpty()
        store.saveEdit(row.copy(json = Wire.json.encodeToString(ActivityEdit.serializer(), edit), waiting = waiting))
    }
}
