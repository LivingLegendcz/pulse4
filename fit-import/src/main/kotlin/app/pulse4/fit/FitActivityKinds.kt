package app.pulse4.fit

import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport
import com.garmin.fit.SessionMesg
import com.garmin.fit.SubSport
import com.garmin.fit.Sport as FitSport

/** Sport a podsport ze souboru FIT → klíč druhu v [ActivityKinds], stejný, jaký téže aktivitě dá účet Garmin. */
internal object FitActivityKinds {
    /** Podsporty, které druh určí samy, ať je sport jakýkoli. */
    private val BY_SUB = mapOf(
        SubSport.BREATHING to "breathwork", SubSport.YOGA to "yoga", SubSport.PILATES to "pilates",
        SubSport.FLEXIBILITY_TRAINING to "mobility", SubSport.ELLIPTICAL to "elliptical",
        SubSport.STAIR_CLIMBING to "stair_climbing", SubSport.INDOOR_ROWING to "indoor_rowing",
        SubSport.STRENGTH_TRAINING to "strength_training", SubSport.CARDIO_TRAINING to "indoor_cardio",
        SubSport.HIIT to "hiit", SubSport.AMRAP to "hiit", SubSport.EMOM to "hiit", SubSport.TABATA to "hiit",
        SubSport.INDOOR_CLIMBING to "indoor_climbing", SubSport.BOULDERING to "bouldering", SubSport.RUCKING to "rucking",
        SubSport.PICKLEBALL to "pickleball", SubSport.PADEL to "paddelball", SubSport.SQUASH to "squash",
        SubSport.BADMINTON to "badminton", SubSport.RACQUETBALL to "racquetball", SubSport.TABLE_TENNIS to "table_tennis",
        SubSport.PLATFORM to "platform_tennis", SubSport.ULTIMATE to "ultimate_disc", SubSport.ESPORT to "e_sport",
        SubSport.SINGLE_GAS_DIVING to "single_gas_diving", SubSport.MULTI_GAS_DIVING to "multi_gas_diving",
        SubSport.GAUGE_DIVING to "gauge_diving", SubSport.CCR_DIVING to "ccr_diving",
        SubSport.APNEA_DIVING to "apnea_diving", SubSport.APNEA_HUNTING to "apnea_hunting", SubSport.DYNAMIC_APNEA to "pool_apnea",
        SubSport.RC_DRONE to "rc_drone", SubSport.WINGSUIT to "wingsuit_flying", SubSport.ATV to "atv",
        SubSport.MOTOCROSS to "motocross", SubSport.OVERLAND to "overland", SubSport.TRIATHLON to "multi_sport_triathlon",
        SubSport.BIKE_TO_RUN_TRANSITION to "transition", SubSport.RUN_TO_BIKE_TRANSITION to "transition",
        SubSport.SWIM_TO_BIKE_TRANSITION to "transition",
    )

    /** Podsporty, jejichž význam závisí na sportu. */
    private val BY_BOTH: Map<FitSport, Map<SubSport, String>> = mapOf(
        FitSport.RUNNING to mapOf(
            SubSport.TREADMILL to "treadmill_running", SubSport.STREET to "street_running", SubSport.TRAIL to "trail_running",
            SubSport.TRACK to "track_running", SubSport.INDOOR_RUNNING to "indoor_running", SubSport.ULTRA to "ultra_run",
            SubSport.OBSTACLE to "obstacle_run", SubSport.VIRTUAL_ACTIVITY to "virtual_run",
        ),
        FitSport.CYCLING to mapOf(
            SubSport.SPIN to "indoor_cycling", SubSport.INDOOR_CYCLING to "indoor_cycling", SubSport.ROAD to "road_biking",
            SubSport.MOUNTAIN to "mountain_biking", SubSport.DOWNHILL to "downhill_biking", SubSport.ENDURO to "enduro_mtb",
            SubSport.RECUMBENT to "recumbent_cycling", SubSport.CYCLOCROSS to "cyclocross", SubSport.BMX to "bmx",
            SubSport.HAND_CYCLING to "hand_cycling", SubSport.INDOOR_HAND_CYCLING to "indoor_hand_cycling",
            SubSport.TRACK_CYCLING to "track_cycling", SubSport.GRAVEL_CYCLING to "gravel_cycling",
            SubSport.MIXED_SURFACE to "gravel_cycling", SubSport.VIRTUAL_ACTIVITY to "virtual_ride",
            SubSport.E_BIKE_FITNESS to "e_bike_fitness", SubSport.E_BIKE_MOUNTAIN to "e_bike_mountain",
            SubSport.E_BIKE_ENDURO to "e_enduro_mtb",
        ),
        FitSport.E_BIKING to mapOf(
            SubSport.MOUNTAIN to "e_bike_mountain", SubSport.E_BIKE_MOUNTAIN to "e_bike_mountain",
            SubSport.ENDURO to "e_enduro_mtb", SubSport.E_BIKE_ENDURO to "e_enduro_mtb",
        ),
        FitSport.WALKING to mapOf(
            SubSport.INDOOR_WALKING to "indoor_walking", SubSport.TREADMILL to "indoor_walking",
            SubSport.CASUAL_WALKING to "casual_walking", SubSport.SPEED_WALKING to "speed_walking",
        ),
        FitSport.SWIMMING to mapOf(SubSport.LAP_SWIMMING to "lap_swimming", SubSport.OPEN_WATER to "open_water_swimming"),
        FitSport.CROSS_COUNTRY_SKIING to mapOf(SubSport.SKATE_SKIING to "skate_skiing", SubSport.INDOOR_SKIING to "cross_country_indoor_skiing"),
        FitSport.ALPINE_SKIING to mapOf(SubSport.BACKCOUNTRY to "backcountry_skiing"),
        FitSport.SNOWBOARDING to mapOf(SubSport.BACKCOUNTRY to "backcountry_snowboarding"),
        FitSport.HOCKEY to mapOf(SubSport.FIELD to "field_hockey", SubSport.ICE to "ice_hockey"),
    )

    private val BY_SPORT = mapOf(
        FitSport.RUNNING to "running", FitSport.CYCLING to "cycling", FitSport.E_BIKING to "e_bike_fitness",
        FitSport.WALKING to "walking", FitSport.HIKING to "hiking", FitSport.MOUNTAINEERING to "mountaineering",
        FitSport.ROCK_CLIMBING to "rock_climbing", FitSport.SNOWSHOEING to "snow_shoe", FitSport.SWIMMING to "swimming",
        FitSport.HIIT to "hiit", FitSport.FITNESS_EQUIPMENT to "fitness_equipment", FitSport.TRANSITION to "transition",
        FitSport.MULTISPORT to ActivityKinds.MULTISPORT, FitSport.MEDITATION to "meditation", FitSport.MOBILITY to "mobility",
        FitSport.FLOOR_CLIMBING to "floor_climbing", FitSport.JUMP_ROPE to "jump_rope", FitSport.DANCE to "dance",
        FitSport.BOXING to "boxing", FitSport.MIXED_MARTIAL_ARTS to "mixed_martial_arts", FitSport.RACKET to "racket_sports",
        FitSport.TENNIS to "tennis", FitSport.SOCCER to "soccer", FitSport.AMERICAN_FOOTBALL to "american_football",
        FitSport.BASKETBALL to "basketball", FitSport.VOLLEYBALL to "volleyball", FitSport.BASEBALL to "baseball",
        FitSport.CRICKET to "cricket", FitSport.RUGBY to "rugby", FitSport.LACROSSE to "lacrosse", FitSport.HOCKEY to "ice_hockey",
        FitSport.TEAM_SPORT to "team_sports", FitSport.GOLF to "golf", FitSport.DISC_GOLF to "disc_golf",
        FitSport.ARCHERY to "archery", FitSport.SHOOTING to "shooting", FitSport.HORSEBACK_RIDING to "horseback_riding",
        FitSport.INLINE_SKATING to "inline_skating", FitSport.ICE_SKATING to "skating",
        FitSport.CROSS_COUNTRY_SKIING to "cross_country_skiing", FitSport.ALPINE_SKIING to "resort_skiing",
        FitSport.SNOWBOARDING to "resort_snowboarding", FitSport.SNOWMOBILING to "snowmobiling", FitSport.WINTER_SPORT to "winter_sports",
        FitSport.ROWING to "rowing", FitSport.PADDLING to "paddling", FitSport.CANOEING to "paddling", FitSport.KAYAKING to "kayaking",
        FitSport.STAND_UP_PADDLEBOARDING to "stand_up_paddleboarding", FitSport.RAFTING to "whitewater_rafting",
        FitSport.SAILING to "sailing", FitSport.BOATING to "boating", FitSport.SURFING to "surfing",
        FitSport.WINDSURFING to "windsurfing", FitSport.KITESURFING to "kiteboarding", FitSport.WAKEBOARDING to "wakeboarding",
        FitSport.WAKESURFING to "wakesurfing", FitSport.WATER_SKIING to "waterskiing", FitSport.WATER_TUBING to "water_tubing",
        FitSport.WATER_SPORT to "water_sports", FitSport.SNORKELING to "snorkeling", FitSport.DIVING to "diving",
        FitSport.POOL_APNEA to "pool_apnea", FitSport.FISHING to "fishing", FitSport.HUNTING to "hunting",
        FitSport.FLYING to "flying", FitSport.HANG_GLIDING to "hang_gliding", FitSport.SKY_DIVING to "sky_diving",
        FitSport.MOTORCYCLING to "motorcycling", FitSport.MOTOR_SPORTS to "auto_racing", FitSport.DRIVING to "driving_general",
        FitSport.VIDEO_GAMING to "e_sport", FitSport.GRINDING to "onshore_grinding", FitSport.PARA_SPORT to "para_sports",
        FitSport.WHEELCHAIR_PUSH_RUN to "wheelchair_push_run", FitSport.WHEELCHAIR_PUSH_WALK to "wheelchair_push_walk",
    )

    fun keyOf(sport: FitSport?, sub: SubSport?): String? = BY_BOTH[sport]?.get(sub) ?: BY_SUB[sub] ?: BY_SPORT[sport]

    fun profileName(session: SessionMesg): String? = session.sportProfileName?.trim()?.takeIf { it.isNotEmpty() }

    /** Obecný „trénink“ bez podsportu Garmin ukládá mezi posilování; co druh nemá vůbec, je „Ostatní“. */
    fun sportOf(sport: FitSport?, sub: SubSport?): Sport =
        ActivityKinds.of(keyOf(sport, sub))?.sport ?: if (sport == FitSport.TRAINING) Sport.STRENGTH else Sport.OTHER
}
