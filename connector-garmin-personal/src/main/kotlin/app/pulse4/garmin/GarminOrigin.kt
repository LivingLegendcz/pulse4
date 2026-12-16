package app.pulse4.garmin

import kotlinx.serialization.json.JsonElement

/**
 * Doplňující čísla denního souhrnu uložená v `origin` pozorování: `garmin:value=<pole hodnoty>:<název>=<číslo>…`,
 * např. `garmin:value=maxValue:min=15:latest=47`. Položka `value` říká, které pole poskytovatele je hodnotou řádku;
 * řádky uložené starší verzí ji nemají (u Body Battery šlo o `latestValue`, tedy stav při poslední synchronizaci).
 */
object GarminOrigin {
    private const val PREFIX = "garmin:"
    private const val VALUE_KEY = "value"

    /** `null`, pokud specifikace žádná doplňující čísla nemá; chybějící číslo se vynechá, nikdy se nenahrazuje nulou. */
    fun of(spec: EndpointSpec, item: JsonElement): String? {
        if (spec.originPaths.isEmpty()) return null
        val parts = ArrayList<String>(spec.originPaths.size + 1)
        parts += "$VALUE_KEY=${spec.valuePath.substringAfterLast('.')}"
        for ((name, path) in spec.originPaths) {
            JsonPath.double(item, path)?.let { parts += "$name=${it * spec.scale}" }
        }
        return parts.joinToString(":", prefix = PREFIX)
    }

    /** Které pole poskytovatele je hodnotou řádku (např. `maxValue`); `null` u řádků bez značky. */
    fun valueField(origin: String?): String? = fields(origin)[VALUE_KEY]

    /** Doplňující číslo podle názvu ze specifikace (např. `min`, `latest`). */
    fun number(origin: String?, name: String): Double? = fields(origin)[name]?.toDoubleOrNull()?.takeIf { it.isFinite() }

    private fun fields(origin: String?): Map<String, String> {
        if (origin == null || !origin.startsWith(PREFIX)) return emptyMap()
        return origin.removePrefix(PREFIX).split(':').mapNotNull { part ->
            val eq = part.indexOf('=')
            if (eq <= 0) null else part.substring(0, eq) to part.substring(eq + 1)
        }.toMap()
    }
}
