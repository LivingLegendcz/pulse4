package app.pulse4.withings

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.ProviderError
import kotlin.math.pow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class Measure(
    val type: Int,
    val value: Double,
    val position: Int? = null,
    val algo: Int? = null,
)

/** Skupina měření jednoho vážení. `grpId` + typ (+ pozice) dává stabilní externí ID. */
data class MeasureGroup(
    val grpId: Long,
    val date: Long,
    val modified: Long,
    val attrib: Int,
    val category: Int,
    val deviceId: String?,
    val timezone: String?,
    val measures: List<Measure>,
    val deleted: Boolean = false,
)

object WithingsTypes {
    const val WEIGHT = 1
    const val HEIGHT = 4
    const val FAT_FREE_MASS = 5
    const val FAT_RATIO = 6
    const val FAT_MASS_WEIGHT = 8
    const val HEART_RATE = 11
    const val SPO2 = 54
    const val MUSCLE_MASS = 76
    const val HYDRATION = 77
    const val BONE_MASS = 88
    const val PWV = 91
    const val VASCULAR_AGE = 155
    const val VISCERAL_FAT = 170
    const val BMR = 226
    const val METABOLIC_AGE = 227

    val fullBodyComposition = listOf(
        WEIGHT,
        FAT_FREE_MASS,
        FAT_RATIO,
        FAT_MASS_WEIGHT,
        HEART_RATE,
        SPO2,
        MUSCLE_MASS,
        HYDRATION,
        BONE_MASS,
        PWV,
        VASCULAR_AGE,
        VISCERAL_FAT,
        BMR,
        METABOLIC_AGE
    )
    val requested = fullBodyComposition
}

/** Odpověď Withings je HTTP 200 s polem `status`; 0 = úspěch. */
internal object Wire {
    val json = Json { ignoreUnknownKeys = true }

    class Envelope(val status: Int, val body: JsonObject?, val error: String?)

    fun parse(text: String): Envelope {
        val root = runCatchingCancellable { json.parseToJsonElement(text).jsonObject }.getOrNull() ?: throw ProviderError.Server(0)
        val status = root["status"]?.jsonPrimitive?.intOrNull ?: throw ProviderError.Server(0)
        return Envelope(status, root["body"] as? JsonObject, root["error"]?.jsonPrimitive?.contentOrNull)
    }

    /** Mapování stavu Withings na chyby poskytovatele; nikdy se nelogují těla ani tokeny. */
    fun check(e: Envelope): JsonObject {
        if (e.status == 0) return e.body ?: JsonObject(emptyMap())
        val err = e.error?.lowercase().orEmpty()
        val isAuthError = when (e.status) {
            401, 403, 102, 214, 247, 250, 501, 2553, 2554, 2555, 2556 -> true
            100 -> err.contains("session") || err.contains("token") || err.contains("auth") || err.contains("cookie")
            else -> err.contains("session") || err.contains("unauthorized") || err.contains("forbidden") ||
                    err.contains("credential") || err.contains("oauth") || err.contains("expired") || err.contains("auth")
        }
        if (isAuthError) throw ProviderError.Unauthorized()
        if (e.status == 601) throw ProviderError.RateLimited(null)
        throw ProviderError.Server(e.status)
    }
}

/** Parser `measuregrps` z odpovědi Withings (`getmeas`). */
object WithingsApi {
    fun parse(body: JsonObject): List<MeasureGroup> {
        val defaultTz = body["timezone"]?.jsonPrimitive?.contentOrNull
        return (body["measuregrps"] as? JsonArray).orEmpty().mapNotNull { g ->
            val o = g.jsonObject
            val grp = o["grpid"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val date = o["date"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
            val deleted = (o["deleted"]?.jsonPrimitive?.intOrNull ?: 0) != 0 ||
                (o["deleted"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() == true)
            MeasureGroup(
                grpId = grp,
                date = date,
                modified = o["modified"]?.jsonPrimitive?.longOrNull ?: date,
                attrib = o["attrib"]?.jsonPrimitive?.intOrNull ?: -1,
                category = o["category"]?.jsonPrimitive?.intOrNull ?: 1,
                deviceId = o["deviceid"]?.jsonPrimitive?.contentOrNull,
                timezone = o["timezone"]?.jsonPrimitive?.contentOrNull ?: defaultTz,
                measures = (o["measures"] as? JsonArray).orEmpty().mapNotNull { m ->
                    val mo = m.jsonObject
                    val v = mo["value"]?.jsonPrimitive?.doubleOrNull ?: return@mapNotNull null
                    val u = mo["unit"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val t = mo["type"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                    val pos = mo["position"]?.jsonPrimitive?.intOrNull
                    val algo = mo["algo"]?.jsonPrimitive?.intOrNull
                    Measure(t, v * 10.0.pow(u), position = pos, algo = algo)
                },
                deleted = deleted,
            )
        }
    }
}
