package app.pulse4.android.ui

import app.pulse4.android.R
import app.pulse4.android.di.GarminActivityTypes
import app.pulse4.domain.Sport

/** Typy, které jde aktivitě v editoru dát. Klíče jsou z účtu Garmin, první v každém sportu je ten obecný. */
internal val ACTIVITY_TYPE_NAMES: Map<String, Int> = linkedMapOf(
    "running" to R.string.activity_type_running,
    "street_running" to R.string.activity_type_street_running,
    "trail_running" to R.string.activity_type_trail_running,
    "track_running" to R.string.activity_type_track_running,
    "treadmill_running" to R.string.activity_type_treadmill_running,
    "virtual_run" to R.string.activity_type_virtual_run,
    "ultra_run" to R.string.activity_type_ultra_run,
    "cycling" to R.string.activity_type_cycling,
    "road_biking" to R.string.activity_type_road_biking,
    "mountain_biking" to R.string.activity_type_mountain_biking,
    "gravel_cycling" to R.string.activity_type_gravel_cycling,
    "indoor_cycling" to R.string.activity_type_indoor_cycling,
    "virtual_ride" to R.string.activity_type_virtual_ride,
    "e_bike_fitness" to R.string.activity_type_e_bike_fitness,
    "e_bike_mountain" to R.string.activity_type_e_bike_mountain,
    "walking" to R.string.activity_type_walking,
    "casual_walking" to R.string.activity_type_casual_walking,
    "speed_walking" to R.string.activity_type_speed_walking,
    "hiking" to R.string.activity_type_hiking,
    "mountaineering" to R.string.activity_type_mountaineering,
    "rock_climbing" to R.string.activity_type_rock_climbing,
    "bouldering" to R.string.activity_type_bouldering,
    "swimming" to R.string.activity_type_swimming,
    "lap_swimming" to R.string.activity_type_lap_swimming,
    "open_water_swimming" to R.string.activity_type_open_water_swimming,
    "strength_training" to R.string.activity_type_strength_training,
    "hiit" to R.string.activity_type_hiit,
    "indoor_cardio" to R.string.activity_type_indoor_cardio,
    "other" to R.string.activity_type_other,
    "yoga" to R.string.activity_type_yoga,
    "pilates" to R.string.activity_type_pilates,
    "breathwork" to R.string.activity_type_breathwork,
    "elliptical" to R.string.activity_type_elliptical,
    "stair_climbing" to R.string.activity_type_stair_climbing,
    "indoor_rowing" to R.string.activity_type_indoor_rowing,
    "rowing_v2" to R.string.activity_type_rowing_v2,
    "kayaking_v2" to R.string.activity_type_kayaking_v2,
    "stand_up_paddleboarding_v2" to R.string.activity_type_stand_up_paddleboarding_v2,
)

internal fun activityTypesOf(sport: Sport): List<Pair<String, Int>> =
    ACTIVITY_TYPE_NAMES.filterKeys { (GarminActivityTypes.sportOf(it, null) ?: Sport.OTHER) == sport }.toList()
