package app.pulse4.suunto.ble

import app.pulse4.domain.ActivityKinds
import app.pulse4.domain.Sport

/** Čísla sportů v hodinkách Suunto a jim odpovídající druhy aktivit v Pulse4 ([ActivityKinds]). */
internal object SuuntoSports {
    /** Neznámé číslo (novější hodinky) je „Jiná aktivita“, ne chyba. */
    fun kind(id: Int): String = KINDS[id] ?: "other"

    fun sport(id: Int): Sport = ActivityKinds.of(kind(id))?.sport ?: Sport.OTHER

    /** Kadenci pěšky počítají hodinky na jednu nohu, Pulse4 ukazuje kroky obou. */
    fun onFoot(id: Int): Boolean = sport(id).let { it == Sport.RUNNING || it == Sport.WALKING || it == Sport.HIKING }

    private val KINDS: Map<Int, String> = mapOf(
        2 to ActivityKinds.MULTISPORT, 3 to "running", 4 to "cycling", 5 to "mountain_biking", 6 to "swimming", 7 to "gravel_cycling",
        8 to "inline_skating", 9 to "indoor_cardio", 10 to "yoga", 11 to "hiking", 12 to "walking", 13 to "sailing", 14 to "kayaking_v2",
        15 to "rowing_v2", 16 to "rock_climbing", 17 to "indoor_cycling", 18 to "hiit", 19 to "triathlon", 20 to "resort_skiing",
        21 to "resort_snowboarding", 22 to "cross_country_skiing", 23 to "strength_training", 24 to "basketball", 25 to "soccer",
        26 to "ice_hockey", 27 to "volleyball", 28 to "american_football", 29 to "softball", 31 to "baseball", 32 to "paddelball",
        33 to "tennis", 34 to "badminton", 35 to "table_tennis", 36 to "racquetball", 37 to "squash", 38 to "mixed_martial_arts",
        39 to "boxing", 40 to "team_sports", 42 to "jump_rope", 43 to "track_running", 44 to "trail_running", 46 to "skating",
        47 to "soccer", 48 to "field_hockey", 51 to "diving", 52 to "apnea_diving", 53 to "snorkeling", 54 to "surfing",
        55 to ActivityKinds.MULTISPORT, 56 to ActivityKinds.MULTISPORT, 57 to ActivityKinds.MULTISPORT, 58 to "obstacle_run",
        59 to "cross_country_skiing", 60 to "skate_skiing", 63 to "cricket", 64 to "elliptical", 65 to "dance", 66 to "golf",
        68 to "team_sports", 69 to "horseback_riding", 70 to "skating", 71 to "indoor_rowing", 72 to "paddling", 73 to "auto_racing",
        74 to "mountaineering", 75 to "trail_running", 76 to "rugby", 77 to "backcountry_skiing", 78 to "backcountry_skiing",
        79 to "mobility", 80 to "resort_skiing", 81 to "track_running", 82 to "trail_running", 83 to "open_water_swimming",
        84 to "walking", 85 to "snow_shoe", 86 to "windsurfing", 87 to "strength_training", 88 to "inline_skating",
        89 to "stand_up_paddleboarding_v2", 90 to "hiit", 91 to "kiteboarding", 92 to "flying", 93 to "treadmill_running",
        94 to "ultimate_disc", 95 to "indoor_cardio", 96 to "hiking", 97 to "fishing", 98 to "hunting", 99 to "transition",
        101 to "wheelchair_push_walk", 102 to "pilates", 103 to "yoga", 104 to "strength_training", 105 to "e_bike_fitness",
        106 to "e_bike_mountain", 107 to "cyclocross", 108 to "hand_cycling", 109 to "backcountry_skiing",
        110 to "backcountry_snowboarding", 111 to "cross_country_skiing", 112 to "meditation",
    )
}
