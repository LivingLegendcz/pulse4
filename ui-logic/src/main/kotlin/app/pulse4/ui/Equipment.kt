package app.pulse4.ui

import app.pulse4.domain.Tr
import app.pulse4.domain.tr
import app.pulse4.figure.Demo
import app.pulse4.figure.Movements
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.ExerciseGroup.BACK
import app.pulse4.training.ExerciseGroup.CHEST
import app.pulse4.training.ExerciseGroup.LEGS
import app.pulse4.training.ExerciseGroup.MOBILITY
import app.pulse4.training.ExerciseGroup.PILATES
import app.pulse4.training.ExerciseGroup.SHOULDERS
import java.util.concurrent.ConcurrentHashMap

/** Čím se cvičí, v pořadí nabídky. U [weighed] se zadává každý kus s váhou. */
enum class Gear(private val label: Tr, val weighed: Boolean = false) {
    KETTLEBELL(Tr("Kettlebelly", "Kettlebells"), weighed = true),
    DUMBBELL(Tr("Jednoručky", "Dumbbells"), weighed = true),
    BARBELL(Tr("Velká činka s kotouči", "Barbell with plates")),
    BENCH(Tr("Posilovací lavice", "Weight bench")),
    BOX(Tr("Bedna, schod nebo pevná židle", "Box, step or sturdy chair")),
    BAR(Tr("Hrazda", "Pull-up bar")),
    DIP_BARS(Tr("Bradla", "Dip bars")),
    BANDS(Tr("Odporová guma", "Resistance band")),
    SUSPENSION(Tr("Závěsný systém nebo kruhy", "Suspension trainer or rings")),
    MEDICINE_BALL(Tr("Medicinbal", "Medicine ball")),
    BALL(Tr("Gymnastický míč", "Exercise ball")),
    BALANCE(Tr("Bosu nebo kluzáky", "Bosu or sliders")),
    AB_WHEEL(Tr("Posilovací kolečko", "Ab wheel")),
    ROLLER(Tr("Pěnový válec", "Foam roller")),
    JUMP_ROPE(Tr("Švihadlo", "Jump rope")),
    SANDBAG(Tr("Pytel s pískem", "Sandbag")),
    MACHINES(Tr("Kladka a posilovací stroje", "Cable and weight machines")),
    CARDIO_MACHINES(Tr("Kardio trenažér", "Cardio machine")),
    FUNCTIONAL(Tr("Lana, saně nebo pneumatika", "Ropes, sled or tire")),
    ;

    val title: String get() = label()
}

/**
 * Vybavení, podle kterého se navrhují cviky. [pieces] jsou jednotlivá závaží v gramech, dva stejné kusy jsou v seznamu
 * dvakrát; [other] je zbytek. Když [limited] neplatí, navrhuje se všechno jako v posilovně a zadané kusy jen čekají.
 */
data class Equipment(val limited: Boolean = false, val pieces: Map<Gear, List<Int>> = emptyMap(), val other: Set<Gear> = emptySet()) {
    val empty: Boolean get() = other.isEmpty() && pieces.values.all { it.isEmpty() }

    fun add(gear: Gear, grams: Int) = copy(limited = true, pieces = pieces + (gear to (pieces[gear].orEmpty() + grams).sorted().take(MAX_PIECES)))
    fun remove(gear: Gear, grams: Int) = copy(pieces = pieces + (gear to pieces[gear].orEmpty().minus(grams)))
    fun toggle(gear: Gear) = copy(limited = true, other = if (gear in other) other - gear else other + gear)

    fun allows(entry: ExerciseCatalog.Entry): Boolean = !limited || ExerciseNeed.of(entry).let { need -> need.gear.all(::has) && (need.pieces == 0 || weights(need).isNotEmpty()) }

    /** Na lavici se dá vystoupit i opřít stejně jako o bednu. */
    private fun has(gear: Gear) = gear in other || (gear == Gear.BOX && Gear.BENCH in other)

    /** Váhy v gramech, které na cvik jsou, od nejlehčí; na dvojici se počítají jen dva stejně těžké kusy téhož druhu. */
    fun weights(need: ExerciseNeed): List<Int> =
        if (!limited || need.pieces == 0) emptyList()
        else need.kinds.flatMap { kind -> pieces[kind].orEmpty().groupingBy { it }.eachCount().filterValues { it >= need.pieces }.keys }.distinct().sorted()

    /**
     * Čím na cviku začít: na nohy nejtěžší kus, na tlaky a přítahy prostřední, na paže a střed těla nejlehčí. Rozdělení
     * je naše, sílu člověka neznáme; proto o stupeň lehčí u cviku na jedné noze a u toho, kdo začíná ([easier]).
     */
    fun startWeight(entry: ExerciseCatalog.Entry, easier: Boolean = false): Int? {
        val own = weights(ExerciseNeed.of(entry))
        val heavy = (if (entry.group == LEGS) 2 else if (entry.group in MIDDLE) 1 else 0) - (if (easier) 1 else 0) - (if (ONE_LEG.containsMatchIn(entry.name)) 1 else 0)
        return if (heavy >= 2) own.lastOrNull() else if (heavy == 1) own.getOrNull((own.size - 1) / 2) else own.firstOrNull()
    }

    /** Co z vybavení je, jedním řádkem: „Kettlebelly 8, 12 a 16 kg · Hrazda“. */
    fun summary(): String = (
        Gear.entries.filter { it.weighed }.mapNotNull { gear ->
            val own = pieces[gear].orEmpty().groupingBy { it }.eachCount().toSortedMap().map { (g, n) -> (if (n > 1) "$n× " else "") + ExerciseForm.kilograms(g) }
            own.takeIf { it.isNotEmpty() }?.let { "${gear.title} ${joined(it)} kg" }
        } + Gear.entries.filter { it in other }.map { it.title }
        ).joinToString(" · ").ifEmpty { tr("Jen vlastní váha", "Body weight only") }

    fun format(): String = (listOf(if (limited) "1" else "0") + pieces.filterValues { it.isNotEmpty() }.map { (gear, all) -> "${gear.name}=${all.joinToString(",")}" } + other.sorted().map { it.name }).joinToString(";")

    companion object {
        val PIECE_G = 500..100_000
        private const val MAX_PIECES = 30
        private val MIDDLE = setOf(CHEST, BACK, SHOULDERS)
        private val ONE_LEG = Regex("SINGLE_LEG|ONE_LEG|PISTOL|BALANC|FIGURE_FOUR")

        /** Neznámé položky z novější verze se vynechají. */
        fun parse(saved: String?): Equipment {
            val parts = saved.orEmpty().split(';')
            fun gear(name: String) = Gear.entries.firstOrNull { it.name == name }
            return Equipment(
                limited = parts.first() == "1",
                pieces = parts.filter { '=' in it }.mapNotNull { p -> gear(p.substringBefore('='))?.takeIf { it.weighed }?.to(p.substringAfter('=').split(',').mapNotNull { it.toIntOrNull() }.filter { it in PIECE_G }.sorted().take(MAX_PIECES)) }.toMap(),
                other = parts.mapNotNull(::gear).filterNot { it.weighed }.toSet(),
            )
        }

        private fun joined(items: List<String>) = if (items.size == 1) items.single() else items.dropLast(1).joinToString(", ") + tr(" a ", " and ") + items.last()
    }
}

/** Co je ke cviku potřeba: všechno z [gear] a k tomu [pieces] stejně těžkých závaží jednoho druhu z [kinds]. */
data class ExerciseNeed(val gear: Set<Gear>, val pieces: Int = 0, val kinds: Set<Gear> = emptySet()) {
    /** „2 stejně těžké jednoručky, lavice“. */
    fun text(): String = (listOfNotNull(piecesText()) + gear.sorted().map { it.title.replaceFirstChar(Char::lowercaseChar) }).joinToString(", ").ifEmpty { tr("nic, stačí vlastní váha", "nothing, just your body weight") }

    private fun piecesText(): String? = when {
        pieces == 0 -> null
        kinds.size > 1 -> if (pieces > 1) tr("2 stejně těžké jednoručky nebo kettlebelly", "2 equal dumbbells or kettlebells") else tr("jednoručka nebo kettlebell", "a dumbbell or a kettlebell")
        Gear.DUMBBELL in kinds -> if (pieces > 1) tr("2 stejně těžké jednoručky", "2 equal dumbbells") else tr("jednoručka", "a dumbbell")
        else -> if (pieces > 1) tr("2 stejně těžké kettlebelly", "2 equal kettlebells") else tr("kettlebell", "a kettlebell")
    }

    /**
     * Náčiní čteme z klíče Garminu, a když v něm není, z toho, s čím cvik předvádí figurína. Kde si nejsme jistí, radši
     * náčiní chceme: cvik se pak jen nenabídne mezi těmi „s mým vybavením“.
     */
    companion object {
        private val known = ConcurrentHashMap<String, ExerciseNeed>()
        private val ANY = setOf(Gear.KETTLEBELL, Gear.DUMBBELL)

        private val BY_CATEGORY = mapOf(
            "SANDBAG" to Gear.SANDBAG, "SUSPENSION" to Gear.SUSPENSION, "SLED" to Gear.FUNCTIONAL, "TIRE" to Gear.FUNCTIONAL, "BATTLE_ROPE" to Gear.FUNCTIONAL,
            "SLEDGE_HAMMER" to Gear.FUNCTIONAL, "LADDER" to Gear.FUNCTIONAL, "ELLIPTICAL" to Gear.CARDIO_MACHINES, "INDOOR_BIKE" to Gear.CARDIO_MACHINES,
            "STAIR_STEPPER" to Gear.CARDIO_MACHINES, "RUN_INDOOR" to Gear.CARDIO_MACHINES,
        )
        private val BY_NAME = listOf(
            Gear.BARBELL to Regex("BARBELL|EZ_BAR|T_BAR|TRAP_BAR|BODY_BAR|LANDMINE|BAR_HOLDS|OVER_BAR|ZERCHER"),
            Gear.MACHINES to Regex("CABLE|SMITH|MACHINE|LEG_PRESS|LEG_EXTENSIONS|PULLDOWN|PULL_DOWN|PRESSDOWN|GHD"),
            Gear.BANDS to Regex("(?<!IT_)BAND(ED|S)?(?![A-Z])"), Gear.SUSPENSION to Regex("TRX|SUSPENDED|(?<![A-Z])RING_"),
            Gear.BALL to Regex("SWISS_BALL|(?<!MEDICINE_|WALL_|SWISS_|BOSU_)BALL(?!_SLAM)(?![A-Z])"), Gear.BALANCE to Regex("BOSU|SLIDING|SLIDE_OUT|DISC"), Gear.MEDICINE_BALL to Regex("MEDICINE_BALL|WALL_BALL"),
            Gear.ROLLER to Regex("FOAM_ROLLER"), Gear.AB_WHEEL to Regex("AB_WHEEL"), Gear.JUMP_ROPE to Regex("JUMP_ROPE|(DOUBLE|TRIPLE)_UNDER"), Gear.FUNCTIONAL to Regex("ROPE_CLIMB"),
            Gear.DIP_BARS to Regex("PARALLETTE"), Gear.BAR to Regex("PULL_UP(?!S?_WITH_BAND)|CHIN_UP|HANG(ING)?_(?!SNATCH|PULL|CLEAN|POWER|SQUAT)|MUSCLE_UP"),
            Gear.BOX to Regex("BOX|STEP_UP|STEPOVER|DEPTH|CHAIR|CONCENTRATION|BENCH_(DIP|SQUAT|GET_UP)|ON_BENCH"), Gear.BENCH to Regex("BENCH_PRESS|THRUST_WITH_BENCH|ON_A_BENCH|PREACHER|INCLINE_(?!PUSH|DIP)|CHEST_SUPPORTED"),
        )
        /** Čím nahradí stroj, lavici nebo činku, se kterou pohyb předvádí figurína. */
        private val INSTEAD = setOf(Gear.BANDS, Gear.SUSPENSION, Gear.BALL, Gear.BALANCE, Gear.MACHINES)
        private val BY_PLACE = mapOf("bar" to Gear.BAR, "rails" to Gear.DIP_BARS, "cable" to Gear.MACHINES, "box" to Gear.BOX, "slope" to Gear.BENCH, "band" to Gear.BANDS, "bike" to Gear.CARDIO_MACHINES, "rope" to Gear.FUNCTIONAL)
        private val BY_LOAD = mapOf(
            "barbell" to Gear.BARBELL, "backbar" to Gear.BARBELL, "hipbar" to Gear.BARBELL, "medball" to Gear.MEDICINE_BALL, "jumprope" to Gear.JUMP_ROPE, "wheel" to Gear.AB_WHEEL,
            "ropes" to Gear.FUNCTIONAL, "hammer" to Gear.FUNCTIONAL, "poles" to Gear.CARDIO_MACHINES, "band" to Gear.BANDS, "handband" to Gear.BANDS, "bandR" to Gear.BANDS,
        )
        private val BY_MOVEMENT = mapOf(
            "LEG_CURL" to Gear.MACHINES, "LEG_EXTENSION" to Gear.MACHINES, "LEG_PRESS" to Gear.MACHINES, "ROWING" to Gear.CARDIO_MACHINES, "STAIRS" to null, "ROW_ONE_ARM" to null, "L_SIT" to null,
            "BENCH_PRESS" to Gear.BENCH, "FLYE" to Gear.BENCH, "SKULLCRUSHER" to Gear.BENCH, "PULLOVER" to Gear.BENCH, "HIP_THRUST" to Gear.BENCH, "REVERSE_HYPER" to Gear.BENCH,
        )
        private val WEIGHTS = setOf("dumbbell", "dumbbellR", "kettlebell", "kettleR", "kettle2", "plate", "goblet")

        /** Pohyby a názvy, na které stačí jeden kus; jinak se s jednoručkami cvičí po jedné v každé ruce. */
        private val ONE_MOVEMENT = setOf(
            "ROW_ONE_ARM", "LANDMINE_PRESS", "KICKBACK", "OVERHEAD_EXTENSION", "GET_UP", "SIDE_BEND", "WOODCHOP", "CHOP_UP", "SNATCH", "ROTATION_IN", "ROTATION_OUT",
            "RUSSIAN_TWIST", "SQUAT_GOBLET", "SQUAT_SUMO", "SWING", "PULLOVER", "RDL_SINGLE", "LUNGE_TURN", "CALF_SEATED", "TRIANGLE", "REVERSE_CRUNCH",
        )
        private val ONE_NAME = Regex("SINGLE_ARM|ONE_ARM|ONE_HAND|SINGLE_DUMBBELL|OFFSET_DUMBBELL|ONE_LEGGED|WAITER|HEX|SINGLE_LEG|DIAGONAL_RAISE|LEANING|LYING_DUMBBELL_RAISE|CONCENTRATION|PULLOVER|WEIGHTED|WITH_WEIGHT|PLATE|^DUMBBELL_ROW")
        private val TWO_KETTLEBELLS = setOf("KETTLEBELL_CHEST_PRESS", "KETTLEBELL_FLYE")

        fun of(entry: ExerciseCatalog.Entry): ExerciseNeed = known.getOrPut(entry.key) { read(entry) }

        private fun read(e: ExerciseCatalog.Entry): ExerciseNeed {
            val demo = Movements.of(e)
            BY_CATEGORY[e.category]?.let { return ExerciseNeed(setOf(it)) }
            val named = BY_NAME.filter { (_, words) -> words.containsMatchIn(e.name) }.map { it.first }.toSet() + setOfNotNull(Gear.BANDS.takeIf { e.category == "BANDED_EXERCISES" })
            val kinds = setOfNotNull(Gear.KETTLEBELL.takeIf { "KETTLEBELL" in e.name }, Gear.DUMBBELL.takeIf { "DUMBBELL" in e.name || "DUMBELL" in e.name })
            val freeWeight = kinds.isNotEmpty() || oneForBarbell(e, demo, named)
            val shown = if (e.group == MOBILITY || e.group == PILATES) emptySet() else shown(e, demo, named, freeWeight)
            // Kruhy a popruhy nahradí hrazdu i bradla.
            val gear = if (Gear.SUSPENSION in named) setOf(Gear.SUSPENSION) else named + shown
            val inHands = gear.none { it in LOADS } && demo?.load in WEIGHTS && e.group != PILATES
            val pieces = if (freeWeight || WEIGHTED.containsMatchIn(e.name) || inHands) pieces(e, demo, gear, kinds, freeWeight) else 0
            return ExerciseNeed(if (Gear.BENCH in gear) gear - Gear.BOX else gear, pieces, if (pieces == 0) emptySet() else kinds.ifEmpty { ANY })
        }

        /** Cvik jednou rukou, který figurína předvádí s velkou činkou, se cvičí s jedním závažím. */
        private fun oneForBarbell(e: ExerciseCatalog.Entry, demo: Demo?, named: Set<Gear>): Boolean {
            val otherLoad = Gear.BARBELL in named || named.any { it in INSTEAD } || "WEIGHTED" in e.name
            return !otherLoad && ONE_NAME.containsMatchIn(e.name) && demo?.load in BARBELLS
        }

        private fun pieces(e: ExerciseCatalog.Entry, demo: Demo?, gear: Set<Gear>, kinds: Set<Gear>, freeWeight: Boolean): Int {
            val one = ONE_NAME.containsMatchIn(e.name) || demo?.movement?.id in ONE_MOVEMENT
            return when {
                Gear.BARBELL in gear || (!freeWeight && Gear.MEDICINE_BALL in gear) -> 0
                one || (Gear.KETTLEBELL in kinds && e.name !in TWO_KETTLEBELLS) -> 1
                else -> 2
            }
        }

        private fun shown(e: ExerciseCatalog.Entry, demo: Demo?, named: Set<Gear>, freeWeight: Boolean): Set<Gear> {
            if (demo == null) return emptySet()
            val id = demo.movement.id
            val places = if (id in BY_MOVEMENT) listOfNotNull(BY_MOVEMENT[id]) else demo.movement.place.keys.mapNotNull(BY_PLACE::get)
            val seat = listOfNotNull(Gear.BOX.takeIf { demo.seat == Demo.Seat.BENCH })
            val instead = named.any { it in INSTEAD }
            val supports = setOf(Gear.BOX, Gear.BENCH, Gear.MACHINES)
            val fromPlace = (places + seat).filterNot { it in supports && (instead || "FLOOR" in e.name || "CONCENTRATION" in e.name) || it == Gear.MACHINES && (freeWeight || WEIGHTED.containsMatchIn(e.name) || named.any { n -> n in LOADS }) }
            val fromLoad = BY_LOAD[demo.load].takeUnless { instead || freeWeight || named.any { n -> n in LOADS } }
            return (fromPlace + listOfNotNull(fromLoad)).toSet()
        }

        private val WEIGHTED = Regex("(?<!BODY_)WEIGHT(ED|S)?(?![A-Z])(?!_JUMP_ROPE)|PLATE|FARMERS|LUNGE_AND_PRESS")
        private val BARBELLS = setOf("barbell", "backbar")
        private val LOADS = setOf(Gear.BARBELL, Gear.MACHINES, Gear.BANDS, Gear.SUSPENSION, Gear.MEDICINE_BALL)
    }
}
