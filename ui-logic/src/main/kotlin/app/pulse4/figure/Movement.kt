@file:Suppress("MagicNumber") // pole oddělená svislítkem v moves.txt

package app.pulse4.figure

import app.pulse4.domain.Tr
import app.pulse4.training.ExerciseCatalog

/** Svaly, které figurína umí zvýraznit. Pořadí odpovídá číslům v `body.bin`. */
enum class Muscle(private val label: Tr) {
    CHEST(Tr("Prsní svaly", "Chest")),
    SHOULDERS(Tr("Ramena", "Shoulders")),
    BICEPS(Tr("Biceps", "Biceps")),
    TRICEPS(Tr("Triceps", "Triceps")),
    FOREARMS(Tr("Předloktí", "Forearms")),
    TRAPS(Tr("Trapézy", "Traps")),
    UPPER_BACK(Tr("Horní záda", "Upper back")),
    LATS(Tr("Široký sval zad", "Lats")),
    LOWER_BACK(Tr("Spodní záda", "Lower back")),
    ABS(Tr("Břicho", "Abs")),
    OBLIQUES(Tr("Šikmé břišní svaly", "Obliques")),
    GLUTES(Tr("Hýždě", "Glutes")),
    QUADS(Tr("Přední stehna", "Quads")),
    HAMSTRINGS(Tr("Zadní stehna", "Hamstrings")),
    ADDUCTORS(Tr("Vnitřní stehna", "Inner thighs")),
    HIP_FLEXORS(Tr("Ohybače kyčle", "Hip flexors")),
    CALVES(Tr("Lýtka", "Calves")),
    SHINS(Tr("Holeně", "Shins")),
    NECK(Tr("Krk", "Neck")),
    ;

    val title: String get() = label()

    /** Jestli je sval vidět zezadu, ne zepředu. */
    val behind: Boolean get() = this in setOf(TRICEPS, TRAPS, UPPER_BACK, LATS, LOWER_BACK, GLUTES, HAMSTRINGS, CALVES)
}

/** Co cvik se svalem dělá, od nejsilnějšího účinku. */
enum class Effect(private val label: Tr, private val ofMuscle: Tr, private val explained: Tr) {
    STRENGTHENS(Tr("Posiluje", "Strengthens"), Tr("Sval se posiluje", "The muscle gets stronger"), Tr("dělá hlavní práci", "it does the main work")),
    HELPS(Tr("Pomáhá", "Helps"), Tr("Sval jen pomáhá", "The muscle only helps"), Tr("hlavní práci dělá jiný sval", "another muscle does the main work")),
    STEADIES(Tr("Zpevňuje", "Steadies"), Tr("Sval jen zpevňuje tělo", "The muscle only steadies the body"), Tr("drží polohu, ale nehýbe s vámi", "it holds the position without moving you")),
    STRETCHES(Tr("Protahuje", "Stretches"), Tr("Sval se protahuje", "The muscle is stretched"), Tr("cvik ho natahuje", "the exercise lengthens it")),
    ;

    val title: String get() = label()

    /** Role jednoho vybraného svalu, srozumitelná i bez okolí, a co přesně znamená. */
    val role: String get() = ofMuscle()
    val meaning: String get() = explained()
}

/** Jak ruka drží: dlaní k tělu, od těla (nadhmat), nebo k sobě (podhmat). */
enum class Hold { NEUTRAL, OVER, UNDER }

/** Jeden pohyb, který figurína předvede; víc podobných cviků katalogu sdílí jeden. */
class Movement(
    val id: String, private val name: Tr, private val how: Tr, private val warning: Tr, val yaw: Double,
    val load: String, val hold: Hold?, val place: Map<String, List<Double>>, val muscles: Map<Muscle, Effect>, val poses: List<Pose>,
) {
    val title: String get() = name()
    val howTo: String get() = how()
    val watchOut: String get() = warning()
}

/** Ukázka jednoho cviku: pohyb, čím se cvičí, jestli vsedě nebo na vozíku a jaké pomůcky ([Aids]) k tomu patří. */
data class Demo(val movement: Movement, val load: String, val seat: Seat, val aids: Map<String, List<Double>> = emptyMap(), private val without: Set<String> = emptySet()) {
    /** Co kolem figuríny stojí. Kladka zmizí, když ruce místo jejích držadel drží něco jiného. */
    val place: Map<String, List<Double>> = (movement.place - without + aids).filterKeys { it != "cable" || movement.load.isEmpty() || load.startsWith("cable") || load == "pullbar" }

    enum class Seat { NONE, BENCH, WHEELCHAIR }

    /** Na vozíku nohy nepracují, i když je stejný pohyb ve stoji zapojí. */
    val muscles: Map<Muscle, Effect> get() = if (seat == Seat.WHEELCHAIR) movement.muscles.filterKeys { it !in LEGS } else movement.muscles

    /** Svaly seskupené podle účinku, nejsilnější napřed. */
    val byEffect: List<Pair<Effect, List<Muscle>>> get() = muscles.entries.groupBy({ it.value }, { it.key }).toSortedMap().toList()

    companion object {
        /** Zápis je `POHYB[:náčiní][:seat|wheel][:pomůcky]`. */
        fun read(text: String, all: Map<String, Movement> = Movements.all): Demo? {
            val parts = text.split(':')
            val movement = all[parts[0]] ?: return null
            val (without, aids) = parts.getOrElse(3) { "" }.split('+').filter { it.isNotEmpty() }.partition { it.startsWith("-") }
            val seat = when (parts.getOrNull(2)) { "seat" -> Seat.BENCH; "wheel" -> Seat.WHEELCHAIR; else -> Seat.NONE }
            return Demo(movement, parts.getOrElse(1) { "" }.ifEmpty { movement.load }, seat, placed(aids), without.map { it.drop(1) }.toSet())
        }

        /** Věci a jejich rozměry: `box=.3,.2` nebo jen `flat`. */
        internal fun placed(items: List<String>) = items.associate { t -> t.substringBefore('=') to t.substringAfter('=', "").split(',').filter { it.isNotEmpty() }.map { it.toDouble() } }

        private val LEGS = setOf(Muscle.GLUTES, Muscle.QUADS, Muscle.HAMSTRINGS, Muscle.ADDUCTORS, Muscle.HIP_FLEXORS, Muscle.CALVES, Muscle.SHINS)
    }
}

object Movements {
    val all: Map<String, Movement> by lazy {
        val lines = Movements::class.java.getResourceAsStream("/app/pulse4/figure/moves.txt")!!.bufferedReader().use { it.readLines() }.filter { !it.startsWith("#") }
        val starts = lines.indices.filter { lines[it].startsWith("=") } + lines.size
        val blocks = LinkedHashMap<String, List<String>>()
        starts.zipWithNext { from, to -> lines.subList(from, to) }.forEach { b -> b[0].drop(1).substringBefore('|').split('<').let { blocks[it[0]] = if (it.size > 1) b.over(blocks.getValue(it[1])) else b } }
        blocks.mapValues { (_, block) -> read(block) }
    }

    /** Varianta `=NOVÝ<ZÁKLAD|…` převezme ze základu, co neříká: prázdná políčka hlavičky, rady i polohy. */
    private fun List<String>.over(base: List<String>): List<String> {
        val own = this[0].split('|')
        val head = base[0].split('|').mapIndexed { i, old -> if (i == 0) "=" + own[0].drop(1).substringBefore('<') else own.getOrNull(i).orEmpty().ifEmpty { old } }
        // Rada má čtyři části; když varianta říká jen první dvě (jak na to), platí varování ze základu.
        val advice = (getOrNull(1)?.takeIf { it.startsWith("*") } ?: base[1]).split('|').let { if (it.size < 4) it + base[1].split('|').drop(2) else it }.joinToString("|")
        val poses = drop(1).filter { !it.startsWith("*") }.ifEmpty { base.drop(2) }
        return listOf(head.joinToString("|"), advice) + poses
    }

    /** Postava bez cviku, na které se vybírá sval. */
    val standing: Movement by lazy { Movement("", Tr(""), Tr(""), Tr(""), -75.0, "", null, emptyMap(), emptyMap(), listOf(Pose.EMPTY.then("c=0,.935 f=0,.08,.16 o=14 k=1,0,.3 a=4,24,14,12"))) }

    /** Ukázka cviku z katalogu. */
    fun of(entry: ExerciseCatalog.Entry): Demo? = Demo.read(entry.demo, all)

    private fun read(lines: List<String>): Movement {
        val head = lines[0].drop(1).split('|')
        val text = lines[1].drop(1).split('|')
        val load = head[4].split('+')
        val poses = lines.drop(2).runningFold(Pose.EMPTY) { before, line -> before.then(line) }.drop(1)
        val place = Demo.placed(head[5].split(' ').filter { it.isNotEmpty() })
        val muscles = head[6].split(';').flatMapIndexed { i, names -> names.split(',').filter { it.isNotEmpty() }.map { Muscle.valueOf(it) to Effect.entries[i] } }
        return Movement(
            head[0], Tr(head[1], head[2]), Tr(text[0], text[1]), Tr(text[2], text[3]), head[3].toDouble(),
            load[0], load.getOrNull(1)?.let { h -> Hold.entries.first { it.name.startsWith(h) } }, place, muscles.toMap(), if ("mirror" in place) poses + poses.map { it.mirrored() } else poses,
        )
    }
}
