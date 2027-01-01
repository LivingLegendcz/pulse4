package app.pulse4.garmin

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.Provider
import app.pulse4.domain.TimeRules
import app.pulse4.domain.ImportKey
import java.time.Instant
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull

/**
 * Jednoduchá tečkovaná cesta (`a.b.0.c`) nad JSON; chybějící uzel = `null`, nikdy výjimka ani nula. Položku pole jde
 * vybrat i podle obsahu: `list.type=A|B.value` je první položka, jejíž `type` je `A` nebo `B`.
 */
object JsonPath {
    fun get(root: JsonElement, path: String): JsonElement? {
        if (path.isEmpty() || path == "$") return root
        var cur: JsonElement = root
        for (part in path.split('.')) {
            cur = when (cur) {
                is JsonObject -> cur[part] ?: return null
                is JsonArray -> (if ('=' in part) matching(cur, part) else part.toIntOrNull()?.let(cur::getOrNull)) ?: return null
                else -> return null
            }
        }
        return if (cur is JsonNull) null else cur
    }

    private fun matching(items: JsonArray, condition: String): JsonElement? {
        val wanted = condition.substringAfter('=').split('|')
        return items.firstOrNull { ((it as? JsonObject)?.get(condition.substringBefore('=')) as? JsonPrimitive)?.content in wanted }
    }

    fun string(root: JsonElement, path: String?): String? =
        path?.let { (get(root, it) as? JsonPrimitive)?.takeIf { p -> p.isString || p.content != "null" }?.content }

    fun double(root: JsonElement, path: String?): Double? =
        path?.let { (get(root, it) as? JsonPrimitive)?.doubleOrNull }?.takeIf { it.isFinite() }
}

object ResponseMapper {
    private val json = Json { ignoreUnknownKeys = true }

    class MapResult(val items: List<MetricObservation>, val skipped: Int)

    /**
     * Převede odpověď na pozorování. Položka bez času nebo hodnoty se přeskočí (nepočítá se jako nula)
     * a započítá se do `skipped`, aby chyba mapování nebyla tichá.
     */
    fun map(spec: EndpointSpec, body: String, accountId: String, defaultZone: String): MapResult {
        if (body.isBlank()) return MapResult(emptyList(), 0)
        val root = runCatchingCancellable { json.parseToJsonElement(body) }.getOrNull()
            ?: return MapResult(emptyList(), 1)
        val itemsNode = if (spec.itemsPath == "$") null else JsonPath.get(root, spec.itemsPath)
        val items: List<JsonElement> = when {
            spec.itemsPath == "$" && root is JsonArray -> root.toList()
            spec.itemsPath == "$" -> listOf(root)
            itemsNode is JsonArray -> itemsNode.toList()
            itemsNode == null -> emptyList()
            else -> listOf(itemsNode)
        }
        var skipped = 0
        val out = ArrayList<MetricObservation>(items.size)
        for (item in items) {
            val start = parseTime(spec, JsonPath.get(item, spec.timePath))
            val value = JsonPath.double(item, spec.valuePath)
            if (start == null || value == null || isUnmeasuredSentinel(spec.metric, value)) { skipped++; continue }
            val end = spec.endTimePath?.let { parseTime(spec, JsonPath.get(item, it)) }?.takeIf { it >= start }
            val zone = JsonPath.string(item, spec.zonePath) ?: defaultZone
            val ext = JsonPath.string(item, spec.externalIdPath)
            val local = localDateOf(item, spec.localDatePath) ?: TimeRules.localDate(end ?: start, zone).toString()
            // Denní a noční souhrny mají jeden řádek na (metrika, den): ID od poskytovatele ani časy okna do klíče
            // nepatří, protože se u téže noci mění (viz GarminDayKeys). Ostatní měření drží klíč podle ID nebo času.
            val key = if (GarminDayKeys.isDayKeyed(spec)) {
                GarminDayKeys.id(accountId, spec.metric, local)
            } else {
                val scopedExt = ext?.let { "${spec.metric.name}:$it" }
                ImportKey.of(Provider.GARMIN_PERSONAL, accountId, scopedExt, listOf(spec.metric.name, start.toString(), end?.toString() ?: ""))
            }
            out += MetricObservation(
                id = key, provider = Provider.GARMIN_PERSONAL, accountId = accountId, externalId = ext,
                type = spec.metric, startUtcMs = start, endUtcMs = end, value = value * spec.scale,
                zoneId = zone, localDate = local, origin = GarminOrigin.of(spec, item),
            )
        }
        return MapResult(out, skipped)
    }

    private fun isUnmeasuredSentinel(metric: app.pulse4.domain.MetricType, value: Double): Boolean = when (metric) {
        app.pulse4.domain.MetricType.RESTING_HEART_RATE -> value <= 0.0
        app.pulse4.domain.MetricType.STEPS,
        app.pulse4.domain.MetricType.STRESS -> value < 0.0
        else -> false
    }

    /**
     * Den přiřazený poskytovatelem. Oficiální OpenAPI popisuje `calendarDate` u `dailyHeartRate` jako objekt
     * `{date, localDate}`; skutečný tvar odpovědi nebyl v tomto repozitáři ověřen, proto se akceptují oba.
     */
    private fun localDateOf(item: JsonElement, path: String?): String? {
        if (path == null) return null
        return when (val node = JsonPath.get(item, path)) {
            is JsonPrimitive -> node.takeIf { it.isString || it.content != "null" }?.content
            is JsonObject -> ((node["localDate"] as? JsonPrimitive)?.takeIf { it.isString }?.content
                ?: (node["date"] as? JsonPrimitive)?.takeIf { it.isString }?.content?.take(10))
            else -> null
        }
    }

    private fun parseTime(spec: EndpointSpec, e: JsonElement?): Long? {
        // Objekt `{date, localDate}` (OpenAPI `ConnectTimestamp`) se čte přes `date`.
        val p = (e as? JsonPrimitive) ?: ((e as? JsonObject)?.get("date") as? JsonPrimitive) ?: return null
        return when (spec.timeFormat) {
            EndpointSpec.TimeFormat.EPOCH_S -> p.longOrNull?.times(1000)
            EndpointSpec.TimeFormat.EPOCH_MS -> p.longOrNull
            // Tentýž čas vrací osobní API textem a přihlášený účet (váha) číslem v milisekundách.
            EndpointSpec.TimeFormat.ISO_INSTANT -> if (!p.isString) p.longOrNull else runCatchingCancellable {
                val s = p.content.trim().replace(' ', 'T')
                val withTime = if (s.matches(Regex("""\d{4}-\d{2}-\d{2}"""))) s + "T00:00:00Z" else s
                val normalized = if (!withTime.endsWith("Z") && !withTime.contains('+') && !withTime.substringAfterLast('T', "").contains('-')) withTime + "Z" else withTime
                Instant.parse(normalized).toEpochMilli()
            }.getOrNull()
        }
    }
}
