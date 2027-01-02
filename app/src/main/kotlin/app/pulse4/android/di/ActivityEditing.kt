package app.pulse4.android.di

import app.pulse4.analytics.ActivityTrim
import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.DistanceFrom
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.domain.TrimWindow
import app.pulse4.domain.durationS
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlin.math.abs
import kotlin.math.roundToLong

@Serializable
enum class EditField { TITLE, TYPE, NOTES, EFFORT, FEEL, TRIM, DISTANCE }

/** Dopočítaná vzdálenost celé aktivity; bez [from] se odhad odebere. */
data class DistanceChange(val meters: Double, val from: DistanceFrom?)

/** Nové hodnoty z editoru; `null` = beze změny, prázdná poznámka a [ActivityEditing.CLEARED] = smazat. */
data class ActivityChange(
    val title: String? = null,
    val garminType: String? = null,
    val notes: String? = null,
    val effort: Int? = null,
    val feel: Int? = null,
    val distance: DistanceChange? = null,
) {
    val fields: Set<EditField> get() = buildSet {
        if (title != null) add(EditField.TITLE)
        if (garminType != null) add(EditField.TYPE)
        if (notes != null) add(EditField.NOTES)
        if (effort != null) add(EditField.EFFORT)
        if (feel != null) add(EditField.FEEL)
        if (distance != null) add(EditField.DISTANCE)
    }
}

/** Co z úprav aktivity platí místo hodnot ze zdroje. Potvrzená pole odtud mizí a dál o nich rozhoduje účet Garmin. */
@Serializable
data class ActivityEdit(
    val title: String? = null,
    val garminType: String? = null,
    val notes: String? = null,
    val effort: Int? = null,
    val feel: Int? = null,
    /** Dopočítaná vzdálenost jako průměrná rychlost, aby platila i po ořezu; [ActivityEditing.NO_DISTANCE] = odebraná. */
    val distanceMps: Double? = null,
    /** Zůstává i po potvrzení Garminem: podle toho se vzdálenost ukazuje jako odhad. */
    val distanceFrom: DistanceFrom? = null,
    val trim: TrimWindow? = null,
    /** Zkrácenou podobu má i účet Garmin; jeho souhrn má přednost a když ji tam někdo vrátí, vrátí se i tady. */
    val trimInGarmin: Boolean = false,
    /** Ještě neodeslaná pole. */
    val waiting: Set<EditField> = emptySet(),
    /** Odeslaná pole a kdy: seznam aktivit Garminu se mění s několikasekundovým zpožděním. */
    val sent: Map<EditField, Long> = emptyMap(),
    /** Pole, která Garmin odmítl; tady platí dál. */
    val rejected: Set<EditField> = emptySet(),
    /** Aktivitu uživatel smazal, viz [DeletedActivities]. */
    val deletion: ActivityDeletion? = null,
) {
    val isEmpty: Boolean get() = deletion == null && trim == null && distanceFrom == null && waiting.isEmpty() && sent.isEmpty() && rejected.isEmpty()

    /** [lengthS] je délka aktivity tak, jak ji uživatel vidí. */
    fun with(change: ActivityChange, lengthS: Double) = copy(
        title = change.title?.trim() ?: title,
        garminType = change.garminType ?: garminType,
        notes = change.notes?.trim() ?: notes,
        effort = change.effort ?: effort,
        feel = change.feel ?: feel,
        distanceMps = change.distance?.let { if (it.from == null || lengthS <= 0.0) ActivityEditing.NO_DISTANCE else it.meters / lengthS } ?: distanceMps,
        distanceFrom = if (change.distance != null) change.distance.from else distanceFrom,
        waiting = waiting + change.fields,
        sent = sent - change.fields,
        rejected = rejected - change.fields,
    )

    fun without(fields: Set<EditField>) = copy(
        title = title.takeIf { EditField.TITLE !in fields },
        garminType = garminType.takeIf { EditField.TYPE !in fields },
        notes = notes.takeIf { EditField.NOTES !in fields },
        effort = effort.takeIf { EditField.EFFORT !in fields },
        feel = feel.takeIf { EditField.FEEL !in fields },
        distanceMps = distanceMps.takeIf { EditField.DISTANCE !in fields },
        waiting = waiting - fields,
        sent = sent - fields,
        rejected = rejected - fields,
    )

    fun applyTo(a: Activity): Activity = a.copy(
        title = title ?: a.title,
        garminType = garminType ?: a.garminType,
        sport = garminType?.let { GarminActivityTypes.sportOf(it, null) ?: Sport.OTHER } ?: a.sport,
        notes = if (notes != null) notes.ifEmpty { null } else a.notes,
        perceivedEffort = if (effort != null) effort.takeIf { it != ActivityEditing.CLEARED } else a.perceivedEffort,
        feel = if (feel != null) feel.takeIf { it != ActivityEditing.CLEARED } else a.feel,
    ).let(::withDistance)

    /** Tempo i rychlost se jinde počítají ze vzdálenosti a délky, průměr proto musí odpovídat. */
    fun withDistance(a: Activity): Activity = if (distanceMps == null) a.copy(distanceFrom = distanceFrom ?: a.distanceFrom) else {
        val mps = distanceMps.takeIf { it > ActivityEditing.NO_DISTANCE }
        a.copy(distanceM = mps?.let { (it * a.durationS).roundToLong().toDouble() }, avgSpeedMps = mps, distanceFrom = distanceFrom)
    }

    fun value(field: EditField): Any? = when (field) {
        EditField.TITLE -> title
        EditField.TYPE -> garminType
        EditField.NOTES -> notes
        EditField.EFFORT -> effort
        EditField.FEEL -> feel
        EditField.TRIM -> trim
        EditField.DISTANCE -> distanceMps
    }

    /** Délka se v Garminu mění nebo teprve má změnit, takže jeho starý souhrn o ní nic neříká. */
    fun lengthPending(nowMs: Long): Boolean =
        EditField.TRIM in waiting || sent[EditField.TRIM]?.let { nowMs - it <= ActivityEditing.SENT_GRACE_MS } == true

    fun lengthSettled(trim: TrimWindow?, inGarmin: Boolean) = without(setOf(EditField.TRIM)).copy(trim = trim, trimInGarmin = inGarmin)
}

/**
 * Úpravy aktivit uživatelem (název, typ, poznámka, hodnocení, ořez).
 *
 * Řádek aktivity i její trasa obsahují vždy výslednou podobu, takže ji beze změny berou přehledy, grafy i sdílení.
 * Vedle nich leží záznam úpravy: co má přežít další stažení a u ořezu celá původní aktivita. Každý zápis aktivity ze
 * zdroje (seznam Garminu, soubor z hodinek, Withings) proto jde přes [put], které úpravu znovu použije.
 */
@Suppress("TooManyFunctions") // jedno místo pro všechny cesty, kterými se uložená aktivita mění
internal object ActivityEditing {
    /** Garmin ukládá vnímanou náročnost 1–10 desetkrát větší. */
    const val EFFORT_SCALE = 10

    /** Hodnocení, které uživatel smazal. */
    const val CLEARED = -1

    /** Odebraná vzdálenost. */
    const val NO_DISTANCE = 0.0

    /** Garmin vzdálenost zaokrouhluje. */
    private const val DISTANCE_TOLERANCE = 0.01

    /** Jak dlouho po odeslání platí naše hodnota, i když seznam Garminu ještě nese starou. */
    const val SENT_GRACE_MS = 10 * 60_000L

    private const val START_TOLERANCE_MS = GarminActivityReconcile.TWIN_TOLERANCE_MS
    private const val DURATION_TOLERANCE_S = 2.0
    private const val TRIM_TOLERANCE_MS = 5_000L
    private const val MS_PER_S = 1000
    private val json = Wire.json
    private val points = ListSerializer(TrackPoint.serializer())

    fun decode(row: ActivityEditRow): ActivityEdit =
        runCatchingCancellable { json.decodeFromString(ActivityEdit.serializer(), row.json) }.getOrDefault(ActivityEdit())

    fun original(row: ActivityEditRow): Activity? = row.originalJson?.let(::activity)

    fun activity(text: String): Activity? =
        runCatchingCancellable { json.decodeFromString(Activity.serializer(), text) }.getOrNull()

    fun track(text: String?): List<TrackPoint> =
        text?.let { runCatchingCancellable { json.decodeFromString(points, it) }.getOrNull() }.orEmpty()

    private fun encode(a: Activity): String = json.encodeToString(Activity.serializer(), a)

    // ---------- zápis aktivity ze zdroje ----------

    /**
     * Uloží celou (neoříznutou) aktivitu [full] a použije na ni úpravy uživatele. [trackJson] = nová celá trasa,
     * `null` = trasa se nemění. Volá se uvnitř transakce.
     */
    fun put(store: ActivityImportStore, full: Activity, trackJson: String? = null) {
        val row = store.edit(full.id)
        val edit = row?.let(::decode)
        if (edit?.deletion != null) return
        val named = edit?.applyTo(full) ?: full
        val wholeTrack = trackJson ?: row?.originalTrack
        val cut = edit?.trim?.let { ActivityTrim.apply(named, track(wholeTrack), it) }
        if (row == null || cut == null) {
            store.upsert(named.toRow(encode(named)))
            trackJson?.let { store.upsertTrack(TrackRow(full.id, it)) }
            return
        }
        store.saveEdit(row.copy(originalStartUtcMs = named.startUtcMs, originalJson = encode(named), originalTrack = wholeTrack))
        val kept = edit.withDistance(cut.activity)
        store.upsert(kept.toRow(encode(kept)))
        store.upsertTrack(TrackRow(full.id, json.encodeToString(points, cut.points)))
    }

    /** Uloží trasu, která k aktivitě přišla dodatečně (soubor z hodinek, podrobnosti z Garminu). */
    fun putTrack(store: ActivityImportStore, id: String, trackJson: String) {
        val original = store.edit(id)?.let(::original)
        if (original == null) store.upsertTrack(TrackRow(id, trackJson)) else put(store, original, trackJson)
    }

    // ---------- uživatel ----------

    /** Uloží změnu z editoru. `false`, když aktivita mezitím zmizela. */
    fun save(store: ActivityImportStore, id: String, change: ActivityChange): Boolean {
        if (change.fields.isEmpty()) return true
        var saved = false
        store.inTransaction {
            val row = store.edit(id)
            val shown = store.get(id)?.let { activity(it.json) } ?: return@inTransaction
            val full = row?.let(::original) ?: shown
            write(store, id, row, (row?.let(::decode) ?: ActivityEdit()).with(change, shown.durationS))
            put(store, full)
            saved = true
        }
        return saved
    }

    /** Ořízne aktivitu na [window]. `false`, když by nezbyl použitelný záznam. Původní podoba zůstává uložená. */
    fun trim(store: ActivityImportStore, id: String, window: TrimWindow, fromGarmin: Boolean = false): Boolean {
        var done = false
        store.inTransaction {
            val row = store.edit(id)
            val full = row?.let(::original) ?: store.get(id)?.let { activity(it.json) } ?: return@inTransaction
            val whole = row?.originalTrack ?: store.track(id)?.json ?: return@inTransaction
            val kept = ActivityTrim.apply(full, track(whole), window)?.points ?: return@inTransaction
            // Garmin čeká časy skutečných bodů záznamu, ne libovolný okamžik mezi nimi.
            val exact = TrimWindow(kept.first().tMs, kept.last().tMs)
            val old = row?.let(::decode) ?: ActivityEdit()
            val edit = old.lengthSettled(exact, fromGarmin || old.trimInGarmin)
                .let { if (fromGarmin) it else it.copy(waiting = it.waiting + EditField.TRIM) }
            write(store, id, row, edit)
            put(store, full, whole)
            done = true
        }
        return done
    }

    /** Vrátí aktivitě původní délku; když ořez dostal i Garmin, pošle se mu návrat. [fromGarmin] = vrátil ji on. */
    fun untrim(store: ActivityImportStore, id: String, fromGarmin: Boolean = false) = store.inTransaction {
        val row = store.edit(id) ?: return@inTransaction
        val full = original(row) ?: return@inTransaction
        val old = decode(row)
        val tell = !fromGarmin && (old.trimInGarmin || EditField.TRIM in old.sent)
        val edit = old.lengthSettled(null, tell).let { if (tell) it.copy(waiting = it.waiting + EditField.TRIM) else it }
        write(store, id, row.copy(originalStartUtcMs = null, originalJson = null, originalTrack = null), edit)
        put(store, full, row.originalTrack)
    }

    private fun write(store: ActivityImportStore, id: String, old: ActivityEditRow?, edit: ActivityEdit) {
        if (edit.isEmpty) {
            store.deleteEdit(id)
        } else {
            val text = json.encodeToString(ActivityEdit.serializer(), edit)
            store.saveEdit((old ?: ActivityEditRow(id, text, false)).copy(json = text, waiting = edit.waiting.isNotEmpty()))
        }
    }

    // ---------- čtení seznamu z účtu Garmin ----------

    /**
     * Promítne čerstvý souhrn z Garminu do uložené aktivity. Úpravy, které Garmin ještě nemá, přitom vyhrají nad
     * jeho starou hodnotou; ořez udělaný v Garminu se použije i na místní trasu ([cloudTrim] ho zjistí v detailu).
     */
    @Suppress("CyclomaticComplexMethod", "ReturnCount") // rozhodování, čí hodnota platí, má zůstat na jednom místě
    fun absorbCloud(
        store: ActivityImportStore,
        id: String,
        fresh: Activity,
        sportKnown: Boolean,
        nowMs: Long,
        cloudTrim: () -> TrimWindow? = { null },
    ) {
        val row = store.get(id) ?: return
        val before = store.edit(id)
        if (before == null && GarminActivityReconcile.sameSummary(row, fresh, sportKnown)) return
        val current = activity(row.json) ?: return
        val whole = before?.let(::original) ?: current
        // Síťový dotaz musí proběhnout mimo transakci.
        val inside = isInside(whole, fresh)
        val settled = before?.let { settle(decode(it), whole, fresh, nowMs) }
        val pending = settled?.lengthPending(nowMs) == true
        val window = if (!pending && inside && !sameLength(current, fresh) && store.hasTrack(id)) {
            // Bez odpovědi se nepozná, zda jde o ořez; zkusí se při dalším stažení.
            runCatchingCancellable(cloudTrim).getOrElse { return }
        } else null
        if (window != null) trim(store, id, window, fromGarmin = true)
        store.inTransaction {
            val editRow = store.edit(id)
            val edit = editRow?.let { settle(decode(it), whole, fresh, nowMs) }
                // Potvrzenou vzdálenost pak někdo v Garminu přepsal: už to není náš odhad.
                ?.let { if (replaced(it, current, fresh)) it.copy(distanceFrom = null) else it }
            if (edit != null) write(store, id, editRow, edit)
            // Souhrn ještě popisuje jinou délku, než jakou uživatel zvolil; platí až další.
            if (inside && edit?.lengthPending(nowMs) == true) return@inTransaction
            val now = store.get(id) ?: return@inTransaction
            val stored = activity(now.json) ?: return@inTransaction
            val full = editRow?.let(::original)
            if (full != null && !isInside(full, fresh)) {
                if (edit?.trimInGarmin == true && !edit.lengthPending(nowMs)) untrim(store, id, fromGarmin = true)
                val merged = overlay(full, fresh, sportKnown)
                if (merged != full) put(store, merged)
            } else {
                // Neoříznutá aktivita, nebo ořez, který už má i Garmin: jeho čísla platí tak, jak jsou.
                val merged = overlay(stored, fresh, sportKnown).let { edit?.applyTo(it.copy(distanceFrom = null)) ?: it }
                if (merged != stored) store.upsert(merged.toRow(encode(merged)))
            }
        }
    }

    private fun overlay(stored: Activity, fresh: Activity, sportKnown: Boolean): Activity = GarminActivityReconcile.overlay(
        stored,
        fresh.copy(id = stored.id, provider = stored.provider, accountId = stored.accountId, externalId = stored.externalId),
        sportKnown,
    )

    /** Souhrn z Garminu je kratší než uložená aktivita a leží celý v ní. */
    private fun isInside(full: Activity, fresh: Activity): Boolean {
        val laterStart = fresh.startUtcMs - full.startUtcMs
        return fresh.totalTimeS > 0.0 && laterStart >= -START_TOLERANCE_MS && laterStart < full.totalTimeS * MS_PER_S &&
            (laterStart > START_TOLERANCE_MS || fresh.totalTimeS < full.totalTimeS - DURATION_TOLERANCE_S)
    }

    private fun sameLength(a: Activity, b: Activity): Boolean =
        kotlin.math.abs(a.startUtcMs - b.startUtcMs) <= START_TOLERANCE_MS && kotlin.math.abs(a.totalTimeS - b.totalTimeS) <= DURATION_TOLERANCE_S

    /** Pole, která už Garmin ukazuje (nebo měl dost času), přestávají být výjimkou. */
    private fun settle(edit: ActivityEdit, whole: Activity, fresh: Activity, nowMs: Long): ActivityEdit {
        val (shown, late) = (edit.sent - EditField.TRIM).filter { (field, at) -> nowMs - at > SENT_GRACE_MS || shows(fresh, edit, field) }.keys
            .partition { it != EditField.DISTANCE || shows(fresh, edit, it) }
        // Vzdálenost, kterou Garmin přijal, ale neukazuje, se nesmí ztratit: tady platí dál.
        val named = edit.without(shown.toSet()).let { it.copy(sent = it.sent - late.toSet(), rejected = it.rejected + late) }
        return when {
            EditField.TRIM in named.waiting || EditField.TRIM !in named.sent.keys + named.rejected -> named
            showsLength(fresh, whole, named.trim) -> named.lengthSettled(named.trim, named.trim != null)
            named.lengthPending(nowMs) || EditField.TRIM in named.rejected -> named
            // Garmin změnu přijal, ale ani po deseti minutách ji neukazuje.
            else -> named.lengthSettled(named.trim, false).copy(rejected = named.rejected + EditField.TRIM)
        }
    }

    private fun showsLength(fresh: Activity, whole: Activity, trim: TrimWindow?): Boolean =
        if (trim == null) !isInside(whole, fresh) else isInside(whole, fresh) &&
            kotlin.math.abs(fresh.startUtcMs - trim.fromMs) <= TRIM_TOLERANCE_MS &&
            fresh.totalTimeS <= (trim.toMs - trim.fromMs + TRIM_TOLERANCE_MS) / MS_PER_S

    private fun replaced(edit: ActivityEdit, current: Activity, fresh: Activity): Boolean =
        edit.distanceMps == null && fresh.distanceM != null && sameLength(current, fresh) && !sameDistance(current.distanceM, fresh.distanceM)

    private fun sameDistance(a: Double?, b: Double?): Boolean = abs((a ?: 0.0) - (b ?: 0.0)) <= DISTANCE_TOLERANCE * maxOf(a ?: 0.0, b ?: 0.0)

    private fun shows(fresh: Activity, edit: ActivityEdit, field: EditField): Boolean {
        val ours = edit.applyTo(fresh)
        return when (field) {
            EditField.TITLE -> fresh.title == ours.title
            EditField.TYPE -> (fresh.garminType ?: GarminActivityTypes.UNSPECIFIED) == ours.garminType
            EditField.NOTES -> fresh.notes == ours.notes
            EditField.EFFORT -> fresh.perceivedEffort == ours.perceivedEffort
            EditField.FEEL -> fresh.feel == ours.feel
            EditField.DISTANCE -> sameDistance(fresh.distanceM, ours.distanceM)
            EditField.TRIM -> false // délku posuzuje showsLength
        }
    }

    /** Okno ořezu z detailu aktivity, nebo `null`, když ji nikdo neořízl. */
    fun cloudTrim(summary: JsonObject?): TrimWindow? {
        val trimmed = ((summary?.get("metadataDTO") as? JsonObject)?.get("trimmed") as? JsonPrimitive)?.booleanOrNull
        val dto = summary?.get("summaryDTO") as? JsonObject
        val start = (dto?.get("startTimeGMT") as? JsonPrimitive)?.contentOrNull?.let(::gmtMs)
        val lengthS = listOf("elapsedDuration", "duration").firstNotNullOfOrNull { (dto?.get(it) as? JsonPrimitive)?.doubleOrNull }
        return if (trimmed == true && start != null && lengthS != null) TrimWindow(start, start + (lengthS * MS_PER_S).toLong()) else null
    }

    private fun gmtMs(text: String): Long? = runCatchingCancellable {
        java.time.LocalDateTime.parse(text.replace(' ', 'T')).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
    }.getOrNull()

    // ---------- odeslání ----------

    /** Po odpovědi Garminu: pole, která uživatel mezitím nezměnil, přejdou z čekajících do odeslaných nebo odmítnutých. */
    fun finishSending(store: ActivityImportStore, id: String, attempted: ActivityEdit, accepted: Set<EditField>, refused: Set<EditField>, nowMs: Long) =
        store.inTransaction {
            if (store.get(id) == null) return@inTransaction
            val row = store.edit(id)
            val edit = row?.let(::decode) ?: ActivityEdit()
            fun unchanged(fields: Set<EditField>) = fields.filter { it in edit.waiting && edit.value(it) == attempted.value(it) }.toSet()
            val done = unchanged(accepted)
            val failed = unchanged(refused)
            // Uživatel délku během odesílání změnil: Garmin má tu starší, takže se musí poslat i nová.
            val overtaken = EditField.TRIM in accepted && edit.trim != attempted.trim
            write(
                store, id, row,
                edit.copy(
                    waiting = edit.waiting - done - failed + if (overtaken) setOf(EditField.TRIM) else emptySet(),
                    sent = edit.sent + done.associateWith { nowMs },
                    rejected = edit.rejected + failed,
                    trimInGarmin = if (overtaken) attempted.trim != null else edit.trimInGarmin,
                ),
            )
        }
}
