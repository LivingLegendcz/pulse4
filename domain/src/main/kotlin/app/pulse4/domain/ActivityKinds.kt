package app.pulse4.domain

/** Přesný druh aktivity: klíč podle Garminu, sport přehledů, do kterého se počítá, a název v jazyce aplikace. */
class ActivityKind internal constructor(val key: String, val sport: Sport, private val label: Tr, /** Nabízí se v úpravě aktivity. */ val offered: Boolean) {
    val name: String get() = label()

    internal fun titles(): List<String> = label.both()
}

/**
 * Jediný seznam druhů aktivit pro hodinky (FIT), účet Garmin i úpravy. Klíče jsou `typeKey` z veřejného seznamu Garminu
 * (connect.garmin.com/web-translations/activity_types, 2026-12-31).
 *
 * Výčet [Sport] je záměrně krátký a slouží součtům: co do něj nepatří, je „Ostatní“, ne nejbližší podobný sport (F-12).
 * Uživatel ale vždy vidí název druhu. „Multisport“ je jen záznam, který opravdu spojuje víc sportů.
 */
object ActivityKinds {
    const val MULTISPORT = "multi_sport"

    /** Aktivita složená z úseků téhož druhu; v Garminu se dá ořezat jen jako celek s úseky, proto ne tady. */
    const val PARTS_TAG = "has-legs"

    private fun offered(sport: Sport, key: String, name: Tr) = ActivityKind(key, sport, name, true)
    private fun known(sport: Sport, key: String, name: Tr) = ActivityKind(key, sport, name, false)

    /** První v každém sportu je ten obecný. */
    val ALL: List<ActivityKind> = listOf(
        offered(Sport.RUNNING, "running", Tr("Běh", "Running")),
        offered(Sport.RUNNING, "street_running", Tr("Běh na silnici", "Street running")),
        offered(Sport.RUNNING, "trail_running", Tr("Běh v terénu", "Trail running")),
        offered(Sport.RUNNING, "track_running", Tr("Běh na dráze", "Track running")),
        offered(Sport.RUNNING, "treadmill_running", Tr("Běh na páse", "Treadmill running")),
        offered(Sport.RUNNING, "virtual_run", Tr("Virtuální běh", "Virtual running")),
        offered(Sport.RUNNING, "ultra_run", Tr("Ultramaraton", "Ultra run")),
        known(Sport.RUNNING, "indoor_running", Tr("Běh v hale", "Indoor running")),
        known(Sport.RUNNING, "obstacle_run", Tr("Překážkový běh", "Obstacle run")),
        known(Sport.RUNNING, "canicross", Tr("Běh se psem", "Canicross")),
        offered(Sport.CYCLING, "cycling", Tr("Kolo", "Cycling")),
        offered(Sport.CYCLING, "road_biking", Tr("Silniční kolo", "Road cycling")),
        offered(Sport.CYCLING, "mountain_biking", Tr("Horské kolo", "Mountain biking")),
        offered(Sport.CYCLING, "gravel_cycling", Tr("Gravel", "Gravel cycling")),
        offered(Sport.CYCLING, "indoor_cycling", Tr("Kolo v hale nebo trenažér", "Indoor cycling")),
        offered(Sport.CYCLING, "virtual_ride", Tr("Virtuální jízda", "Virtual cycling")),
        offered(Sport.CYCLING, "e_bike_fitness", Tr("Elektrokolo", "E-bike")),
        offered(Sport.CYCLING, "e_bike_mountain", Tr("Horské elektrokolo", "E-mountain bike")),
        known(Sport.CYCLING, "downhill_biking", Tr("Sjezd na kole", "Downhill biking")),
        known(Sport.CYCLING, "enduro_mtb", Tr("Enduro na kole", "Enduro mountain biking")),
        known(Sport.CYCLING, "e_enduro_mtb", Tr("Enduro na elektrokole", "E-bike enduro")),
        known(Sport.CYCLING, "cyclocross", Tr("Cyklokros", "Cyclocross")),
        known(Sport.CYCLING, "track_cycling", Tr("Dráhové kolo", "Track cycling")),
        known(Sport.CYCLING, "recumbent_cycling", Tr("Lehokolo", "Recumbent cycling")),
        known(Sport.CYCLING, "bmx", Tr("BMX", "BMX")),
        known(Sport.CYCLING, "hand_cycling", Tr("Handbike", "Handcycling")),
        known(Sport.CYCLING, "indoor_hand_cycling", Tr("Handbike v hale", "Indoor handcycling")),
        offered(Sport.WALKING, "walking", Tr("Chůze", "Walking")),
        offered(Sport.WALKING, "casual_walking", Tr("Procházka", "Casual walking")),
        offered(Sport.WALKING, "speed_walking", Tr("Rychlá chůze", "Speed walking")),
        known(Sport.WALKING, "indoor_walking", Tr("Chůze na páse", "Indoor walking")),
        known(Sport.WALKING, "rucking", Tr("Chůze se zátěží", "Rucking")),
        offered(Sport.HIKING, "hiking", Tr("Turistika", "Hiking")),
        offered(Sport.HIKING, "mountaineering", Tr("Horolezectví", "Mountaineering")),
        offered(Sport.HIKING, "rock_climbing", Tr("Lezení na skále", "Rock climbing")),
        offered(Sport.HIKING, "bouldering", Tr("Bouldering", "Bouldering")),
        known(Sport.HIKING, "indoor_climbing", Tr("Lezení na stěně", "Indoor climbing")),
        known(Sport.HIKING, "snow_shoe", Tr("Sněžnice", "Snowshoeing")),
        known(Sport.HIKING, "backcountry_skiing_snowboarding", Tr("Skialpinismus", "Backcountry skiing")),
        known(Sport.HIKING, "backcountry_skiing", Tr("Skialpinismus", "Backcountry skiing")),
        known(Sport.HIKING, "backcountry_snowboarding", Tr("Snowboard ve volném terénu", "Backcountry snowboarding")),
        offered(Sport.SWIMMING, "swimming", Tr("Plavání", "Swimming")),
        offered(Sport.SWIMMING, "lap_swimming", Tr("Plavání v bazénu", "Pool swimming")),
        offered(Sport.SWIMMING, "open_water_swimming", Tr("Plavání venku", "Open water swimming")),
        offered(Sport.STRENGTH, "strength_training", Tr("Posilování", "Strength training")),
        offered(Sport.STRENGTH, "hiit", Tr("Intervalový trénink (HIIT)", "HIIT")),
        offered(Sport.STRENGTH, "indoor_cardio", Tr("Kardio", "Cardio")),
        known(Sport.STRENGTH, "cardio_training", Tr("Kardio", "Cardio")),
        known(Sport.STRENGTH, "fitness_equipment", Tr("Cvičení v posilovně", "Gym workout")),
        offered(Sport.OTHER, "other", Tr("Jiná aktivita", "Other activity")),
        offered(Sport.OTHER, "breathwork", Tr("Dechové cvičení", "Breathwork")),
        offered(Sport.OTHER, "meditation", Tr("Meditace", "Meditation")),
        offered(Sport.OTHER, "yoga", Tr("Jóga", "Yoga")),
        offered(Sport.OTHER, "pilates", Tr("Pilates", "Pilates")),
        offered(Sport.OTHER, "mobility", Tr("Protahování a mobilita", "Stretching and mobility")),
        offered(Sport.OTHER, "elliptical", Tr("Eliptický trenažér", "Elliptical")),
        offered(Sport.OTHER, "stair_climbing", Tr("Schody", "Stair climbing")),
        offered(Sport.OTHER, "indoor_rowing", Tr("Veslařský trenažér", "Indoor rowing")),
        offered(Sport.OTHER, "rowing_v2", Tr("Veslování", "Rowing")),
        offered(Sport.OTHER, "kayaking_v2", Tr("Kajak", "Kayaking")),
        offered(Sport.OTHER, "stand_up_paddleboarding_v2", Tr("Paddleboard", "Stand-up paddleboarding")),
        known(Sport.OTHER, "floor_climbing", Tr("Výstup do pater", "Floor climbing")),
        known(Sport.OTHER, "jump_rope", Tr("Švihadlo", "Jump rope")),
        known(Sport.OTHER, "dance", Tr("Tanec", "Dancing")),
        known(Sport.OTHER, "boxing", Tr("Box", "Boxing")),
        known(Sport.OTHER, "mixed_martial_arts", Tr("Bojové sporty", "Martial arts")),
        known(Sport.OTHER, "tennis", Tr("Tenis", "Tennis")),
        known(Sport.OTHER, "table_tennis", Tr("Stolní tenis", "Table tennis")),
        known(Sport.OTHER, "platform_tennis", Tr("Platformový tenis", "Platform tennis")),
        known(Sport.OTHER, "paddelball", Tr("Padel", "Padel")),
        known(Sport.OTHER, "pickleball", Tr("Pickleball", "Pickleball")),
        known(Sport.OTHER, "squash", Tr("Squash", "Squash")),
        known(Sport.OTHER, "badminton", Tr("Badminton", "Badminton")),
        known(Sport.OTHER, "racquetball", Tr("Raketbal", "Racquetball")),
        known(Sport.OTHER, "racket_sports", Tr("Raketový sport", "Racket sport")),
        known(Sport.OTHER, "racquet_sports", Tr("Raketový sport", "Racket sport")),
        known(Sport.OTHER, "soccer", Tr("Fotbal", "Football")),
        known(Sport.OTHER, "american_football", Tr("Americký fotbal", "American football")),
        known(Sport.OTHER, "basketball", Tr("Basketbal", "Basketball")),
        known(Sport.OTHER, "volleyball", Tr("Volejbal", "Volleyball")),
        known(Sport.OTHER, "baseball", Tr("Baseball", "Baseball")),
        known(Sport.OTHER, "softball", Tr("Softball", "Softball")),
        known(Sport.OTHER, "cricket", Tr("Kriket", "Cricket")),
        known(Sport.OTHER, "rugby", Tr("Ragby", "Rugby")),
        known(Sport.OTHER, "lacrosse", Tr("Lakros", "Lacrosse")),
        offered(Sport.OTHER, "ice_hockey", Tr("Lední hokej", "Ice hockey")),
        offered(Sport.OTHER, "field_hockey", Tr("Pozemní hokej", "Field hockey")),
        known(Sport.OTHER, "ultimate_disc", Tr("Ultimate frisbee", "Ultimate frisbee")),
        known(Sport.OTHER, "disc_golf", Tr("Discgolf", "Disc golf")),
        known(Sport.OTHER, "team_sports", Tr("Týmový sport", "Team sport")),
        known(Sport.OTHER, "golf", Tr("Golf", "Golf")),
        known(Sport.OTHER, "archery", Tr("Lukostřelba", "Archery")),
        known(Sport.OTHER, "shooting", Tr("Střelba", "Shooting")),
        known(Sport.OTHER, "horseback_riding", Tr("Jízda na koni", "Horse riding")),
        offered(Sport.OTHER, "inline_skating", Tr("Inline brusle", "Inline skating")),
        offered(Sport.OTHER, "skating", Tr("Bruslení", "Skating")),
        known(Sport.OTHER, "cross_country_skiing", Tr("Běžky", "Cross-country skiing")),
        known(Sport.OTHER, "skate_skiing", Tr("Běžky bruslením", "Skate skiing")),
        known(Sport.OTHER, "cross_country_indoor_skiing", Tr("Běžkařský trenažér", "Indoor cross-country skiing")),
        known(Sport.OTHER, "resort_skiing_snowboarding", Tr("Lyže nebo snowboard", "Skiing or snowboarding")),
        known(Sport.OTHER, "resort_skiing", Tr("Lyžování", "Skiing")),
        known(Sport.OTHER, "snow_skiing", Tr("Lyžování", "Skiing")),
        known(Sport.OTHER, "resort_snowboarding", Tr("Snowboard", "Snowboarding")),
        known(Sport.OTHER, "snowboarding", Tr("Snowboard", "Snowboarding")),
        known(Sport.OTHER, "skijoring", Tr("Skijöring", "Skijoring")),
        known(Sport.OTHER, "snowmobiling", Tr("Sněžný skútr", "Snowmobiling")),
        known(Sport.OTHER, "winter_sports", Tr("Zimní sport", "Winter sport")),
        known(Sport.OTHER, "paddling", Tr("Kánoe", "Canoeing")),
        known(Sport.OTHER, "paddle_sports", Tr("Pádlování", "Paddling")),
        known(Sport.OTHER, "whitewater_rafting_kayaking", Tr("Divoká voda", "Whitewater")),
        known(Sport.OTHER, "whitewater_rafting", Tr("Divoká voda", "Whitewater")),
        known(Sport.OTHER, "sailing", Tr("Plachtění", "Sailing")),
        known(Sport.OTHER, "boating", Tr("Plavba lodí", "Boating")),
        known(Sport.OTHER, "surfing", Tr("Surfování", "Surfing")),
        known(Sport.OTHER, "windsurfing", Tr("Windsurfing", "Windsurfing")),
        known(Sport.OTHER, "kiteboarding", Tr("Kitesurfing", "Kitesurfing")),
        known(Sport.OTHER, "wind_kite_surfing", Tr("Windsurfing nebo kitesurfing", "Windsurfing or kitesurfing")),
        known(Sport.OTHER, "wakeboarding", Tr("Wakeboarding", "Wakeboarding")),
        known(Sport.OTHER, "wakesurfing", Tr("Wakesurfing", "Wakesurfing")),
        known(Sport.OTHER, "waterskiing", Tr("Vodní lyže", "Water skiing")),
        known(Sport.OTHER, "water_tubing", Tr("Jízda na nafukovacím kruhu", "Water tubing")),
        known(Sport.OTHER, "water_sports", Tr("Vodní sport", "Water sport")),
        known(Sport.OTHER, "snorkeling", Tr("Šnorchlování", "Snorkeling")),
        known(Sport.OTHER, "diving", Tr("Potápění", "Diving")),
        known(Sport.OTHER, "single_gas_diving", Tr("Potápění", "Diving")),
        known(Sport.OTHER, "multi_gas_diving", Tr("Potápění", "Diving")),
        known(Sport.OTHER, "gauge_diving", Tr("Potápění", "Diving")),
        known(Sport.OTHER, "ccr_diving", Tr("Potápění", "Diving")),
        known(Sport.OTHER, "apnea_diving", Tr("Potápění na nádech", "Freediving")),
        known(Sport.OTHER, "apnea_hunting", Tr("Lov na nádech", "Freedive hunting")),
        known(Sport.OTHER, "pool_apnea", Tr("Nádechové potápění v bazénu", "Pool freediving")),
        known(Sport.OTHER, "fishing", Tr("Rybaření", "Fishing")),
        known(Sport.OTHER, "hunting", Tr("Lov", "Hunting")),
        known(Sport.OTHER, "hunting_fishing", Tr("Lov nebo rybaření", "Hunting or fishing")),
        known(Sport.OTHER, "flying", Tr("Létání", "Flying")),
        known(Sport.OTHER, "hang_gliding", Tr("Závěsné létání", "Hang gliding")),
        known(Sport.OTHER, "sky_diving", Tr("Seskok padákem", "Skydiving")),
        known(Sport.OTHER, "wingsuit_flying", Tr("Let ve wingsuitu", "Wingsuit flying")),
        known(Sport.OTHER, "rc_drone", Tr("Dron", "Drone")),
        known(Sport.OTHER, "motorcycling", Tr("Motorka", "Motorcycling")),
        known(Sport.OTHER, "motocross", Tr("Motokros", "Motocross")),
        known(Sport.OTHER, "atv", Tr("Čtyřkolka", "ATV")),
        known(Sport.OTHER, "overland", Tr("Jízda terénním autem", "Overlanding")),
        known(Sport.OTHER, "auto_racing", Tr("Automobilové závody", "Auto racing")),
        known(Sport.OTHER, "driving_general", Tr("Jízda autem", "Driving")),
        known(Sport.OTHER, "driving", Tr("Jízda autem", "Driving")),
        known(Sport.OTHER, "e_sport", Tr("Hraní her", "Gaming")),
        known(Sport.OTHER, "onshore_grinding", Tr("Jachtařské kliky na břehu", "Onshore grinding")),
        known(Sport.OTHER, "offshore_grinding", Tr("Jachtařské kliky na moři", "Offshore grinding")),
        known(Sport.OTHER, "wheelchair_push_run", Tr("Závodní jízda na vozíku", "Wheelchair push, run speed")),
        known(Sport.OTHER, "wheelchair_push_walk", Tr("Jízda na vozíku", "Wheelchair push, walk speed")),
        known(Sport.OTHER, "para_sports", Tr("Parasport", "Parasport")),
        known(Sport.OTHER, "transition", Tr("Přechod mezi sporty", "Transition")),
        known(Sport.OTHER, MULTISPORT, Tr("Multisport", "Multisport")),
        known(Sport.OTHER, "multi_sport_triathlon", Tr("Triatlon", "Triathlon")),
        known(Sport.OTHER, "triathlon", Tr("Triatlon", "Triathlon")),
    )

    private val BY_KEY = ALL.associateBy { plain(it.key) }

    /** Obecný druh sportu sám o sobě nic nového neříká („Běh“ u běhu). */
    private val GENERIC = ALL.distinctBy { it.sport }.map { it.key }.toSet()

    /** Dech a zklidnění: tělo odpočívá, takže se nepočítají jako pohyb. */
    private val RESTING = setOf("breathwork", "meditation")
    private val CALM = RESTING + setOf("yoga", "pilates", "mobility")

    /** Patří do silových součtů, ale série ani váhy v nich nejsou. */
    private val CARDIO = setOf("hiit", "indoor_cardio", "cardio_training")

    /** Garmin téže aktivitě mění koncovku podle verze a sezony (`rowing` / `rowing_v2`, `skating` / `skating_ws`). */
    private fun plain(key: String): String = key.lowercase().removeSuffix("_ws").removeSuffix("_v2")

    fun of(key: String?): ActivityKind? = key?.let { BY_KEY[plain(it)] }

    /** Druh, který říká víc než samotný sport přehledů; u obecného a neznámého `null`. */
    fun specific(key: String?): ActivityKind? = of(key)?.takeUnless { it.key in GENERIC }

    fun isResting(kind: ActivityKind?): Boolean = kind?.key in RESTING
    fun isCardio(kind: ActivityKind?): Boolean = kind?.key in CARDIO
    fun isCalm(kind: ActivityKind?): Boolean = kind?.key in CALM

    /**
     * Druh podle názvu: Withings, Health Connect a starší stahování z Garminu ho mají jen v něm („Jóga“, „Praha - Jóga“).
     * Hledají se celá slova v obou jazycích, delší název má přednost („Stolní tenis“ před „Tenis“).
     */
    fun fromTitle(title: String?): ActivityKind? {
        if (title.isNullOrBlank()) return null
        val words = padded(title)
        return TITLE_WORDS.firstOrNull { (text, _) -> text in words }?.second
    }

    private val NOT_WORD = Regex("[^\\p{L}\\p{N}]+")

    private fun padded(text: String): String = " " + text.lowercase().replace(NOT_WORD, " ").trim() + " "

    /** Další běžné názvy v hodinkách a v jiných aplikacích; stačí začátek slova. */
    private val ALIASES = mapOf(
        "dých" to "breathwork", "dych" to "breathwork", "dechov" to "breathwork", "breath" to "breathwork",
        "meditac" to "meditation", "meditat" to "meditation", "protah" to "mobility", "protaž" to "mobility",
        "strečink" to "mobility", "stretching" to "mobility", "mobilit" to "mobility",
    )

    private val TITLE_WORDS: List<Pair<String, ActivityKind>> =
        (ALL.filter { it.sport == Sport.OTHER && it.key !in GENERIC && it.key != "transition" }.flatMap { kind -> kind.titles().map { padded(it) to kind } } +
            ALIASES.map { (start, key) -> " $start" to BY_KEY.getValue(plain(key)) }).sortedByDescending { it.first.length }
}

/** Druh aktivity: přesný typ, a když chybí nebo je obecný, u „Ostatní“ ještě podle názvu. */
fun Sport.kindOf(type: String?, title: String?): ActivityKind? =
    ActivityKinds.specific(type) ?: if (this == Sport.OTHER) ActivityKinds.fromTitle(title) else null

/** Název pro uživatele: vlastní, jinak přesný druh, jinak sport. */
val Activity.shownTitle: String get() = title?.takeIf { it.isNotBlank() } ?: ActivityKinds.specific(garminType)?.name ?: sport.czechName()

/** Celek složený z úseků: nejde ořezat ani mu změnit druh. */
val Activity.hasLegs: Boolean get() = garminType == ActivityKinds.MULTISPORT || ActivityKinds.PARTS_TAG in tags
