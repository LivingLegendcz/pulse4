package app.pulse4.android.di

import app.pulse4.domain.Sport
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Typ aktivity Garmin Connect (`activityType.typeKey`) → sport pro přehledy (F-12).
 *
 * Výčet sportů je záměrně krátký. Co do něj nepatří, je „Ostatní“, ne nejbližší podobný sport: veslování, kajak
 * a paddleboard nejsou plavání (počítaly by se do plaveckých součtů a dostaly by plavecké pohledy) a jóga, dechová
 * cvičení nebo eliptický trenažér nejsou silový trénink. Stejné pravidlo drží import FIT (`FitImporter.mapSport`).
 */
internal object GarminActivityTypes {
    private val RUNNING = setOf(
        "running", "trail_running", "treadmill_running", "track_running", "street_running", "ultra_run", "virtual_run",
        "indoor_running", "obstacle_run",
    )
    private val CYCLING = setOf(
        "cycling", "road_biking", "gravel_cycling", "mountain_biking", "indoor_cycling", "virtual_ride", "cyclocross",
        "e_bike_mountain", "e_bike_fitness", "bmx", "recumbent_cycling", "track_cycling",
    )
    private val SWIMMING = setOf("swimming", "lap_swimming", "open_water_swimming", "pool_swimming")
    private val WALKING = setOf("walking", "casual_walking", "speed_walking", "indoor_walking")
    private val HIKING = setOf(
        "hiking", "mountaineering", "rock_climbing", "bouldering", "snowshoe_ws", "backcountry_skiing_snowboarding_ws",
    )
    private val STRENGTH = setOf("strength_training", "fitness_equipment", "hiit", "indoor_cardio", "cardio_training")

    /** Známé typy, které do žádného sportu výčtu nepatří. */
    private val OTHER = setOf(
        "stand_up_paddleboarding_v2", "stand_up_paddleboarding", "kayaking_v2", "kayaking", "rowing_v2", "rowing",
        "indoor_rowing", "paddling", "paddling_v2", "whitewater_rafting_kayaking", "sailing_v2", "surfing_v2",
        "yoga", "pilates", "breathwork", "mobility", "elliptical", "stair_climbing", "meditation",
    )

    private val BY_KEY: Map<String, Sport> = buildMap {
        RUNNING.forEach { put(it, Sport.RUNNING) }
        CYCLING.forEach { put(it, Sport.CYCLING) }
        SWIMMING.forEach { put(it, Sport.SWIMMING) }
        WALKING.forEach { put(it, Sport.WALKING) }
        HIKING.forEach { put(it, Sport.HIKING) }
        STRENGTH.forEach { put(it, Sport.STRENGTH) }
        OTHER.forEach { put(it, Sport.OTHER) }
    }

    /** Nadřazený typ jako záloha pro typeKey, který tabulka nezná (nové podtypy běhu, kola…). */
    private val BY_PARENT: Map<Int, Sport> = mapOf(
        1 to Sport.RUNNING, 2 to Sport.CYCLING, 3 to Sport.HIKING, 26 to Sport.SWIMMING, 29 to Sport.STRENGTH,
    )

    /** Sport podle typu, nebo null, když typ neznáme (rozhodne pak FIT soubor). */
    fun sportOf(typeKey: String?, parentTypeId: Int?): Sport? = BY_KEY[typeKey?.lowercase()] ?: BY_PARENT[parentTypeId]

    /** Položka seznamu aktivit nese typ, který tabulka zná (včetně výslovného „Ostatní“). */
    fun isKnown(obj: JsonObject): Boolean {
        val type = obj["activityType"] as? JsonObject
        val key = (type?.get("typeKey") as? JsonPrimitive)?.content
        val parent = (type?.get("parentTypeId") as? JsonPrimitive)?.content?.toDoubleOrNull()?.toInt()
        return sportOf(key, parent) != null
    }
}
