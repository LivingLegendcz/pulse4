package app.pulse4.android.di

import app.pulse4.android.reticulum.GarminActivityEditApi
import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.PLog
import app.pulse4.provider.ProviderError
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * Odešle čekající úpravy a smazání do účtu Garmin. Mění vždy tutéž aktivitu podle jejího čísla, nic nenahrává ani nezakládá,
 * takže kopie nemůže vzniknout ani při opakování. Aktivita, která je zatím jen z hodinek, počká, až dostane číslo z účtu.
 */
internal class ActivityEditUpload(private val store: ActivityImportStore, private val api: GarminActivityEditApi) {
    private var types: List<JsonObject>? = null

    /** Výpadek sítě, limit nebo odhlášení se vyhodí volajícímu; co zbylo, počká na příští pokus. */
    fun run(nowMs: Long) {
        val numbered = store.waitingEditIds().mapNotNull { id -> CLOUD_ID.matchEntire(id)?.let { id to it.groupValues[1] } }
        for ((id, number) in numbered) {
            val edit = store.edit(id)?.let(ActivityEditing::decode) ?: continue
            // Chyba serveru u jedné aktivity (třeba patří jinému účtu) nesmí zdržet ostatní.
            try {
                if (edit.deletion != null) delete(id, number) else send(id, number, edit, nowMs)
            } catch (e: ProviderError.Server) {
                PLog.w(TAG) { "Activity edit postponed: HTTP ${e.code}" }
            }
        }
    }

    private fun send(id: String, number: String, edit: ActivityEdit, nowMs: Long) {
        val fields = edit.waiting - EditField.TRIM
        val payloads = fields.associateWith { payload(id, edit, it) }
        val sendable = payloads.mapNotNull { (field, body) -> body?.let { field to it } }.toMap()
        val accepted = when {
            sendable.isEmpty() -> emptySet()
            put(number, merge(sendable.values)) -> sendable.keys
            // Kvůli jednomu nepřijatému poli se nesmí ztratit ostatní.
            sendable.size > 1 -> sendable.filter { put(number, it.value) }.keys
            else -> emptySet()
        }
        if (fields.isNotEmpty()) ActivityEditing.finishSending(store, id, edit, accepted, fields - accepted, nowMs)
        if (EditField.TRIM in edit.waiting) {
            val trim = setOf(EditField.TRIM)
            val done = attempt("trim") {
                // Jinak oříznutá aktivita už v Garminu nemá body mimo starý výběr, proto napřed celá délka.
                if (edit.trim != null && edit.trimInGarmin) api.trimActivity(number, null)
                api.trimActivity(number, edit.trim)
            }
            ActivityEditing.finishSending(store, id, edit, if (done) trim else emptySet(), if (done) emptySet() else trim, nowMs)
        }
    }

    private fun delete(id: String, number: String) {
        val accepted = try {
            api.deleteActivity(number)
            true
        } catch (e: ProviderError.Server) {
            when (e.code) {
                in GONE -> true
                in REFUSED, FORBIDDEN -> false
                else -> throw e
            }
        }
        DeletedActivities.finishInGarmin(store, id, accepted)
    }

    private fun put(number: String, fields: JsonObject): Boolean = attempt(fields.keys.toString()) { api.updateActivity(number, fields) }

    /** `false` = Garmin změnu odmítl a opakovat ji nemá smysl. */
    private fun attempt(what: String, call: () -> Unit): Boolean = try {
        call()
        true
    } catch (e: ProviderError.Server) {
        if (e.code !in REFUSED) throw e
        PLog.w(TAG) { "Garmin refused an activity edit ($what): HTTP ${e.code}" }
        false
    }

    /** Tělo pro jedno pole, nebo `null`, když takový typ účet nezná. */
    private fun payload(id: String, edit: ActivityEdit, field: EditField): JsonObject? = when (field) {
        EditField.TITLE -> body("activityName", JsonPrimitive(edit.title))
        EditField.NOTES -> body("description", JsonPrimitive(edit.notes.orEmpty()))
        EditField.TYPE -> edit.garminType?.let(::type)?.let { body("activityTypeDTO", it) }
        EditField.EFFORT -> body(SUMMARY, body("directWorkoutRpe", rating(edit.effort?.let { if (it > 0) it * ActivityEditing.EFFORT_SCALE else it })))
        EditField.FEEL -> body(SUMMARY, body("directWorkoutFeel", rating(edit.feel)))
        EditField.DISTANCE -> store.get(id)?.let { body(SUMMARY, body("distance", JsonPrimitive(it.distanceM ?: ActivityEditing.NO_DISTANCE))) }
        EditField.TRIM -> null // má vlastní volání
    }

    private fun rating(value: Int?): JsonElement = if (value == null || value == ActivityEditing.CLEARED) JsonNull else JsonPrimitive(value)

    /** Číslo typu se nebere z hlavy: posílá se přesně to, co účet Garmin pro daný typ sám vrací. */
    private fun type(key: String): JsonObject? {
        val known = types ?: api.activityTypes().also { types = it }
        fun keyOf(type: JsonObject) = (type["typeKey"] as? JsonPrimitive)?.contentOrNull
        // Účet může mít tentýž druh pod klíčem s koncovkou (`skating_ws`).
        val found = known.firstOrNull { keyOf(it) == key } ?: known.firstOrNull { ActivityKinds.of(keyOf(it))?.key == key } ?: return null
        return JsonObject(found.filterKeys { it in TYPE_KEYS })
    }

    private fun body(key: String, value: JsonElement) = JsonObject(mapOf(key to value))

    /** Náročnost a pocit jsou v témže vnořeném objektu, proto se musí spojit, ne přepsat. */
    private fun merge(parts: Collection<JsonObject>): JsonObject {
        val summary = parts.mapNotNull { it[SUMMARY] as? JsonObject }.fold(emptyMap<String, JsonElement>()) { all, part -> all + part }
        val rest = parts.fold(emptyMap<String, JsonElement>()) { all, part -> all + part }
        return JsonObject(if (summary.isEmpty()) rest else rest + (SUMMARY to JsonObject(summary)))
    }

    companion object {
        private const val TAG = "ActivityEditUpload"
        private const val SUMMARY = "summaryDTO"
        private val TYPE_KEYS = setOf("typeId", "typeKey", "parentTypeId")
        private val CLOUD_ID = Regex("garmin-(\\d+)")

        /** Odpovědi, které se opakováním nezmění: neplatná hodnota nebo smazaná aktivita. */
        private val GONE = setOf(404, 410)
        private const val FORBIDDEN = 403
        private val REFUSED = setOf(400, 404, 405, 409, 410, 415, 422)
    }
}
