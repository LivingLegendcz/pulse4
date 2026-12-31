package app.pulse4.android.di

import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** Typ aktivity Garmin Connect (`activityType.typeKey`) → sport pro přehledy (F-12), podle [ActivityKinds]. */
internal object GarminActivityTypes {
    const val UNSPECIFIED = "other"

    /** Typy, kterými Garmin říká jen „nevím“: určený druh nepřepíšou, rozhodne soubor z hodinek. */
    private val SAYS_NOTHING = setOf(UNSPECIFIED, "uncategorized", "all", "any")

    fun informative(typeKey: String?): String? = typeKey?.takeUnless { it.lowercase() in SAYS_NOTHING }

    /** Nadřazený typ jako záloha pro typeKey, který tabulka nezná (nové podtypy běhu, kola…). */
    private val BY_PARENT: Map<Int, Sport> = mapOf(
        1 to Sport.RUNNING, 2 to Sport.CYCLING, 3 to Sport.HIKING, 26 to Sport.SWIMMING, 29 to Sport.STRENGTH,
    )

    /** Sport podle typu, nebo null, když typ neznáme (rozhodne pak FIT soubor). */
    fun sportOf(typeKey: String?, parentTypeId: Int?): Sport? = ActivityKinds.of(informative(typeKey))?.sport ?: BY_PARENT[parentTypeId]

    /** Položka seznamu aktivit nese typ, který tabulka zná (i když patří mezi „Ostatní“). */
    fun isKnown(obj: JsonObject): Boolean {
        val type = obj["activityType"] as? JsonObject
        val key = (type?.get("typeKey") as? JsonPrimitive)?.content
        val parent = (type?.get("parentTypeId") as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
        return sportOf(key, parent) != null
    }
}
