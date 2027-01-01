package app.pulse4.withings.watch

import app.pulse4.domain.runCatchingCancellable
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull

/** Klíč, kterým se telefon hodinkám prokáže, a klíč, podle kterého je pozná v okolí (bývá stejný). */
@Serializable
data class WithingsWatchKey(val secret: String, val advertised: String = secret) {
    fun matches(serviceData: ByteArray): Boolean = setOf(advertised, secret).any { WithingsWatchAdvert.matches(serviceData, it) }

    override fun toString() = "WithingsWatchKey(***)"

    companion object {
        private val SHAPE = Regex("""[\x21-\x7E]{16,64}""")

        /** Klíč opsaný uživatelem; `null`, když tak klíč nevypadá. */
        fun typed(text: String): WithingsWatchKey? = text.trim().trim('\'', '"').takeIf(SHAPE::matches)?.let { WithingsWatchKey(it) }
    }
}

/** [trace] jde do diagnostiky: jen počty, stavy a čísla modelů, nikdy klíče ani adresy. */
class WithingsKeyLookup(val keys: List<WithingsWatchKey>, val trace: String)

/** Čte klíče zařízení ze seznamu, který účet Withings vede ke každému přidanému přístroji. */
internal object WithingsWatchKeys {
    private val SECRET = listOf("kl", "klsecret", "kl_secret")
    private val ADVERTISED = listOf("advertise_key", "adv_key")
    private val MODEL = listOf("model", "modelid", "model_id")
    private const val MAX_DEPTH = 4

    fun accountIds(body: JsonObject): List<Long> = listOf("account", "accounts").flatMap { elements(body[it]) }
        .mapNotNull { (it["id"] as? JsonPrimitive)?.longOrNull }.distinct()

    fun parse(bodies: List<JsonObject>, status: String): WithingsKeyLookup {
        val devices = bodies.flatMap { elements(it["associations"]) }
        val keys = devices.mapNotNull { d -> find(d, SECRET)?.let { WithingsWatchKey(it, find(d, ADVERTISED) ?: it) } }.distinct()
        val models = devices.joinToString("/") { d -> find(d, MODEL)?.takeIf { m -> m.length <= 4 && m.all(Char::isDigit) } ?: "?" }
        return WithingsKeyLookup(keys, "KEYS $status,devices=${devices.size},keys=${keys.size},models=$models")
    }

    private fun elements(e: JsonElement?): List<JsonObject> = when (e) {
        is JsonArray -> e.filterIsInstance<JsonObject>()
        is JsonObject -> listOf(e)
        else -> emptyList()
    }

    /** Podle verze rozhraní bývá údaj přímo u zařízení, nebo až v jeho vlastnostech. */
    private fun find(o: JsonObject, names: List<String>, depth: Int = MAX_DEPTH): String? =
        names.firstNotNullOfOrNull { n -> runCatchingCancellable { (o[n] as? JsonPrimitive)?.contentOrNull }.getOrNull()?.takeIf(String::isNotBlank) }
            ?: if (depth == 0) null else o.values.filterIsInstance<JsonObject>().firstNotNullOfOrNull { find(it, names, depth - 1) }
}
