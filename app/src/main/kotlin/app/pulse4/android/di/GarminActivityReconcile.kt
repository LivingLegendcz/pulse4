package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrimWindow
import app.pulse4.domain.durationS
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.math.abs

/**
 * Sladění aktivit Garminu mezi zdroji a v čase (D-05, D-09).
 *
 * - Tentýž trénink může přijít z cloudu (`garmin-<id>`) i jako FIT přímo z hodinek (`fit-<hash>`). Obě kopie mají
 *   stejný začátek (hodinky ho zapisují do FIT a cloud ho z téhož FIT čte), proto se párují podle |Δstart| ≤ 2 s
 *   a výsledkem je jeden záznam. Identitu drží cloud (stabilní id), stopu a detaily dodá kterákoli kopie.
 * - Cloudový záznam není neměnný: přejmenování, změna typu nebo oříznutí v Garmin Connect se při dalším čtení
 *   okna promítne do uloženého řádku a aktivita smazaná v Garmin Connect se smaže i tady.
 *
 * Mazat se smí jen podle úplně načteného okna; prázdná, částečná nebo podezřelá odpověď nikdy nic nesmaže.
 */
@Suppress("TooManyFunctions") // jedno místo pro párování, obnovu i mazání; rozdělení by pravidla roztrhalo
internal object GarminActivityReconcile {
    /** Tolerance začátku dvou kopií téhož tréninku. */
    const val TWIN_TOLERANCE_MS = 2_000L

    /** Klouzavé okno, které se při každé synchronizaci čte znovu. */
    const val WINDOW_MS = 30L * 86_400_000L

    /** Aktivity těsně u hrany okna se nemažou: začátek v pulse4 (z FIT) a v seznamu se může o vteřiny lišit. */
    const val EDGE_MARGIN_MS = 3_600_000L

    /** Kolik aktivit nejvýš se čte při běžné synchronizaci (10 stránek po 30). */
    const val MAX_WINDOW_ACTIVITIES = 300

    /** Od kolika místních aktivit v okně bereme „v seznamu není ani jedna z nich“ jako cizí účet, ne jako mazání. */
    private const val SUSPICIOUS_FROM = 3

    /** Jak daleko dozadu může začínat soubor z hodinek, ze kterého Garmin ponechal jen část. */
    private const val LONGEST_ACTIVITY_MS = 86_400_000L
    private const val MS_PER_S = 1000

    private val CLOUD_ID = Regex("garmin-\\d+")
    private val json = Wire.json

    // ---------- čtení seznamu ----------

    fun activityId(obj: JsonObject): String? = (obj["activityId"] as? JsonPrimitive)?.content?.takeIf { it != "null" }

    /** Začátek aktivity ze seznamu Garminu (UTC), nebo null, když ho položka nenese. */
    fun cloudStartMs(obj: JsonObject): Long? {
        val gmt = (obj["startTimeGMT"] as? JsonPrimitive)?.content?.takeIf { it != "null" }
        val parsed = gmt?.let {
            runCatchingCancellable {
                java.time.LocalDateTime.parse(it.replace(' ', 'T')).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
            }.getOrNull()
        }
        return parsed ?: (obj["beginTimestamp"] as? JsonPrimitive)?.content?.toDoubleOrNull()?.toLong()
    }

    /** Stránka seznamu (řazeného od nejnovějších) už sahá před začátek okna, dál číst netřeba. */
    fun pageReachesBeyondWindow(page: List<JsonElement>, nowMs: Long): Boolean =
        page.any { el -> (el as? JsonObject)?.let(::cloudStartMs)?.let { it < nowMs - WINDOW_MS } == true }

    // ---------- párování kopií ----------

    /** Jiný záznam nejvyšší úrovně se stejným začátkem (±2 s). Cloudová kopie má přednost před souborem. */
    fun twin(store: ActivityImportStore, startMs: Long, excludeId: String, onlyFileCopies: Boolean = false): ActivityRow? =
        around(store, startMs - TWIN_TOLERANCE_MS, startMs + TWIN_TOLERANCE_MS)
            .filter { it.id != excludeId && !ImportService.isMultisportLegId(it.id) && !isLeg(it) }
            .filter { !onlyFileCopies || it.id.startsWith("fit-") }
            .filterNot { ActivityCopies.isBrand(it.id) } // ustoupí až při uložení, viz WeakerCopies
            .sortedWith(compareBy<ActivityRow> { if (CLOUD_ID.matches(it.id)) 0 else 1 }.thenBy { abs(it.startUtcMs - startMs) })
            .firstOrNull()

    /** Aktivity se začátkem v rozmezí; u oříznuté se počítá i začátek před ořezem, jinak by se tentýž trénink uložil znovu. */
    private fun around(store: ActivityImportStore, fromMs: Long, toMs: Long): List<ActivityRow> =
        (store.between(fromMs, toMs) + store.trimmedStartingBetween(fromMs, toMs).mapNotNull(store::get)).distinctBy { it.id }

    /** Soubory z hodinek, uvnitř kterých aktivita začíná: kandidáti na tentýž trénink oříznutý v Garmin Connect. */
    fun fileCopiesContaining(store: ActivityImportStore, startMs: Long): List<ActivityRow> =
        store.between(startMs - LONGEST_ACTIVITY_MS, startMs - TWIN_TOLERANCE_MS)
            .filter { it.id.startsWith("fit-") && !ImportService.isMultisportLegId(it.id) && !isLeg(it) }
            .filter { row -> decode(row)?.let { startMs < it.startUtcMs + it.totalTimeS * MS_PER_S } == true }

    private fun isLeg(row: ActivityRow): Boolean = decode(row)?.tags?.contains("multisport-leg") == true

    /**
     * Cloud přinesl trénink, který už je uložený jako soubor z hodinek: záznam přejde pod cloudové id
     * (souhrn z cloudu, detaily a stopa z hodinek) a kopie `fit-…` včetně úseků zmizí.
     */
    fun adoptFileCopy(store: ActivityImportStore, fileCopy: ActivityRow, cloud: Activity) {
        val edit = store.edit(fileCopy.id)
        val base = (edit?.let(ActivityEditing::original) ?: decode(fileCopy))?.underAccount(cloud)
        val merged = if (base != null) overlay(base, cloud) else cloud
        store.inTransaction {
            // Úpravy udělané dřív, než trénink dostal číslo z účtu, jdou s ním (a teď je bude možné odeslat).
            edit?.let { store.saveEdit(it.copy(activityId = cloud.id)) }
            ActivityEditing.put(store, merged, edit?.originalTrack ?: store.track(fileCopy.id)?.json)
            for (legId in legIds(store, fileCopy.id)) {
                val suffix = legId.removePrefix(fileCopy.id)
                val leg = store.get(legId)?.let(::decode) ?: continue
                val moved = leg.copy(
                    id = cloud.id + suffix,
                    provider = cloud.provider,
                    externalId = cloud.externalId?.let { it + suffix },
                    tags = leg.tags.map { if (it.startsWith("parent:")) "parent:${cloud.id}" else it }.toSet(),
                )
                store.upsert(moved.toRow(json.encodeToString(Activity.serializer(), moved)))
                store.track(legId)?.let { store.upsertTrack(TrackRow(moved.id, it.json)) }
            }
            store.renamed(fileCopy.id, cloud.id)
            remove(store, fileCopy.id)
        }
    }

    /**
     * Garmin z tréninku ponechal jen část [window]: soubor z hodinek přejde pod cloudové id jako celek a ořízne se
     * stejně, takže místo dvou aktivit je jedna a trasa odpovídá souhrnu z účtu.
     */
    fun adoptTrimmedCopy(store: ActivityImportStore, fileCopy: ActivityRow, cloud: Activity, window: TrimWindow) = store.inTransaction {
        val whole = (store.edit(fileCopy.id)?.let(ActivityEditing::original) ?: decode(fileCopy)) ?: return@inTransaction
        val named = whole.copy(title = cloud.title ?: whole.title, sport = if (cloud.sport != Sport.OTHER) cloud.sport else whole.sport)
        adoptFileCopy(store, fileCopy, named.underAccount(cloud))
        ActivityEditing.trim(store, cloud.id, window, fromGarmin = true)
        ActivityEditing.absorbCloud(store, cloud.id, cloud, cloud.sport != Sport.OTHER, System.currentTimeMillis())
    }

    /** Dřívější importy z hodinek byly uložené jako ruční; podle uložených kopií souborů dostanou správný zdroj. */
    fun relabelWatchImports(store: ActivityImportStore, fileHashes: Collection<String>): Int {
        var changed = 0
        store.inTransaction {
            for (hash in fileHashes) {
                val id = "fit-$hash"
                for (rowId in listOf(id) + legIds(store, id)) {
                    val act = store.get(rowId)?.let(::decode)?.takeIf { it.provider == Provider.MANUAL } ?: continue
                    val fixed = act.copy(provider = Provider.GARMIN_DIRECT)
                    store.upsert(fixed.toRow(json.encodeToString(Activity.serializer(), fixed)))
                    changed++
                }
            }
        }
        return changed
    }

    // ---------- obnova upravených aktivit ----------

    /** Rychlá kontrola na sloupcích řádku, aby se při každé synchronizaci nedekódoval JSON všech aktivit okna. */
    fun sameSummary(row: ActivityRow, fresh: Activity, sportKnown: Boolean): Boolean {
        val pairs = listOf(
            fresh.title to row.title,
            fresh.distanceM to row.distanceM,
            fresh.movingTimeS to row.movingTimeS,
            fresh.durationS to row.durationS,
            fresh.ascentM to row.ascentM,
            fresh.avgHeartRate to row.avgHeartRate,
            fresh.maxHeartRate to row.maxHeartRate,
            fresh.caloriesKcal to row.caloriesKcal,
            fresh.aerobicTrainingEffect to row.aerobicTe,
            fresh.anaerobicTrainingEffect to row.anaerobicTe,
            fresh.trainingLoad to row.trainingLoad,
        )
        // Hodnoty bez vlastního sloupce: stačí hledat jejich zápis v uloženém JSON.
        val texts = listOfNotNull(
            fresh.garminType?.let { "\"garminType\":${JsonPrimitive(it)}" },
            fresh.notes?.takeIf { it.isNotBlank() }?.let { "\"notes\":${JsonPrimitive(it)}" },
            fresh.perceivedEffort?.let { "\"perceivedEffort\":$it" },
            fresh.feel?.let { "\"feel\":$it" },
        )
        val sportSame = !sportKnown || fresh.sport.name == row.sport
        return sportSame && pairs.all { (new, old) -> new == null || new == old } && texts.all { it in row.json }
    }

    /**
     * Hodnoty z [fresh] přepíšou [existing] jen tam, kde je [fresh] opravdu nese (ne null, ne prázdný seznam).
     * Typ, který tabulka typů Garminu nezná ([sportKnown] = false), určený sport nepřepíše; začátek se mění jen při
     * rozdílu nad toleranci.
     */
    fun overlay(existing: Activity, fresh: Activity, sportKnown: Boolean = fresh.sport != Sport.OTHER): Activity {
        val old = json.encodeToJsonElement(Activity.serializer(), existing).jsonObject
        val new = json.encodeToJsonElement(Activity.serializer(), fresh).jsonObject
        val out = LinkedHashMap<String, JsonElement>(old)
        for ((key, value) in new) {
            if (key in KEPT_KEYS || isBlankValue(value)) continue
            out[key] = value
        }
        val merged = json.decodeFromJsonElement(Activity.serializer(), JsonObject(out))
        return merged.copy(
            sport = if (sportKnown) fresh.sport else existing.sport,
            startUtcMs = if (abs(fresh.startUtcMs - existing.startUtcMs) <= TWIN_TOLERANCE_MS) existing.startUtcMs else fresh.startUtcMs,
            totalTimeS = if (fresh.totalTimeS > 0.0) fresh.totalTimeS else existing.totalTimeS,
        )
    }

    private val KEPT_KEYS = setOf("id", "provider", "accountId", "externalId", "zoneId", "tags", "sport", "startUtcMs", "totalTimeS")

    private fun isBlankValue(v: JsonElement): Boolean = when (v) {
        is JsonNull -> true
        is JsonArray -> v.isEmpty()
        is JsonPrimitive -> v.isString && v.content.isBlank()
        else -> false
    }

    // ---------- mazání ----------

    /**
     * Smaže cloudové aktivity z okna, které v úplně načteném seznamu chybí (byly smazané v Garmin Connect).
     * [completeFromMs] je začátek úseku, který seznam pokrývá celý. Vrací smazaná id.
     */
    fun removeMissing(store: ActivityImportStore, fetchedIds: Set<String>, completeFromMs: Long, nowMs: Long): List<String> {
        val local = if (fetchedIds.isEmpty()) emptyList() else {
            store.between(completeFromMs + EDGE_MARGIN_MS, nowMs).filter { CLOUD_ID.matches(it.id) }
        }
        val missing = local.filter { it.id !in fetchedIds }
        // Seznam, který nezná žádnou z místních aktivit, patří nejspíš jinému účtu; o tom rozhoduje uživatel (H2-V03).
        val foreignList = local.size >= SUSPICIOUS_FROM && missing.size == local.size
        if (missing.isEmpty() || foreignList) return emptyList()
        store.inTransaction { missing.forEach { remove(store, it.id) } }
        return missing.map { it.id }
    }

    /** Smaže aktivitu, její úseky multisportu a jejich stopy. */
    fun remove(store: ActivityImportStore, id: String) {
        for (rowId in legIds(store, id) + id) store.delete(rowId)
    }

    fun legIds(store: ActivityImportStore, parentId: String): List<String> =
        store.allIds().filter { it.startsWith("$parentId-s") && ImportService.isMultisportLegId(it) }

    /** Pod číslem z účtu znamená celkový čas délku ([durationS]), soubor z hodinek v něm má i pauzy. */
    private fun Activity.underAccount(cloud: Activity): Activity =
        copy(id = cloud.id, provider = cloud.provider, externalId = cloud.externalId, accountId = cloud.accountId, totalTimeS = durationS)

    private fun decode(row: ActivityRow): Activity? =
        runCatchingCancellable { json.decodeFromString(Activity.serializer(), row.json) }.getOrNull()
}
