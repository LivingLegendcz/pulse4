package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.figure.BodyMap
import app.pulse4.figure.Effect
import app.pulse4.figure.Movements
import app.pulse4.figure.Muscle
import app.pulse4.training.ExerciseCatalog
import app.pulse4.training.ExerciseGroup
import app.pulse4.training.WorkoutKind
import java.text.Collator
import java.text.Normalizer
import java.util.Locale

/**
 * Hledání cviků tak, jak je lidé píšou: bez diakritiky, česky i anglicky, v libovolném pořadí, částí slova, dohromady
 * („legpress“), s překlepem i podle partie. Každé slovo dotazu se ohodnotí proti slovům cviku, nejlepší shody jsou první.
 */
object ExerciseSearch {
    private class Indexed(val entry: ExerciseCatalog.Entry, val names: Set<String>, val hints: Set<String>, val joined: List<String>)

    private val index: List<Indexed> by lazy {
        // Řádky seznamu ukazují i svaly; pohyby a obrys těla se načtou tady, ne až při kreslení.
        Movements.all
        BodyMap.standing
        ExerciseCatalog.entries.map { e ->
            val english = words(e.english) + words(e.name) + words(e.category)
            Indexed(
                e, (words(e.czech) + words(e.english)).toSet(),
                (english + english.flatMap { ExerciseCatalog.synonyms[it].orEmpty() } + GROUP_WORDS.getValue(e.group).split(' ') + if (e.dynamic) DYNAMIC_WORDS else emptyList()).toSet(),
                listOf(e.czech, e.english).map { words(it).joinToString("") },
            )
        }
    }
    private val vocabulary: Set<String> by lazy { index.flatMapTo(HashSet()) { it.names + it.hints } }

    /** Připraví slova katalogu mimo hlavní vlákno, aby první písmeno nečekalo. */
    fun warmUp() { runCatchingCancellable { vocabulary.size } }

    /**
     * Prázdný dotaz ukáže všechny cviky, napřed běžné a potom ostatní podle abecedy; když nesedí všechna slova, nabídnou se cviky,
     * kterým sedí nejvíc z nich. Partie a sval výsledek jen zúží, takže „Vše“ je vždycky totéž co všechny partie dohromady.
     * Jen cviky, na které stačí vybavení [own].
     */
    fun find(text: String, group: ExerciseGroup?, muscle: Muscle? = null, own: Equipment = Equipment()): List<ExerciseCatalog.Entry> {
        val pool = index.filter { own.allows(it.entry) }
        val all = words(text)
        val query = all.filter { it !in STOP }.ifEmpty { all }
        val found = if (query.isNotEmpty()) ranked(pool, query, all.joinToString("")) else {
            val (common, other) = pool.map { it.entry }.partition { it.common }
            common + other.sortedWith(compareBy(Collator.getInstance(Locale.forLanguageTag(tr("cs", "en")))) { it.title })
        }
        return found.filter { (group == null || it.group == group) && (muscle == null || muscle in it.effects()) }
    }

    /** Cvik, který se přesně tak jmenuje ([exact]) česky nebo anglicky, je vždy první. */
    private fun ranked(pool: List<Indexed>, query: List<String>, exact: String): List<ExerciseCatalog.Entry> {
        val matches = query.map(::matching)
        val hits = pool.mapNotNull { item ->
            val scores = query.indices.mapNotNull { score(query[it], matches[it], item) }
            if (scores.isEmpty()) null else Hit(item.entry, query.size - scores.size, if (exact in item.joined) -1 else scores.sum() + penalty(item.entry, query))
        }
        // Jedno sedící slovo ze tří už je jiný cvik.
        val missing = hits.minOfOrNull { it.missing }?.takeIf { it * 2 <= query.size }
        return hits.filter { it.missing == missing }.sortedWith(compareBy({ it.score }, { if (it.entry.common) 0 else it.entry.title.length })).map { it.entry }
    }

    /** Partie, kterou nabídka u druhu tréninku ukáže napřed. */
    fun groupFor(kind: WorkoutKind?): ExerciseGroup? = when (kind) {
        WorkoutKind.CARDIO, WorkoutKind.HIIT -> ExerciseGroup.CARDIO
        WorkoutKind.YOGA, WorkoutKind.MOBILITY -> ExerciseGroup.MOBILITY
        WorkoutKind.PILATES -> ExerciseGroup.PILATES
        else -> null
    }

    private class Hit(val entry: ExerciseCatalog.Entry, val missing: Int, val score: Int)

    private fun score(q: String, matching: Map<String, Int>, item: Indexed): Int? = listOfNotNull(
        item.names.mapNotNull { matching[it] }.minOrNull(),
        item.hints.mapNotNull { matching[it] }.minOrNull()?.plus(HINT),
        JOINED.takeIf { q.length >= MIN_JOINED && item.joined.any { q in it } },
    ).minOrNull()

    /** Slova katalogu, která slovu dotazu odpovídají, s cenou. Překlepy se zkoušejí, jen když nic nezačíná stejně. */
    private fun matching(q: String): Map<String, Int> {
        val direct = vocabulary.mapNotNull { w -> direct(q, w)?.let { w to it } }.toMap()
        if (direct.values.any { it < INSIDE } || q.length < MIN_TYPO) return direct
        val allowed = if (q.length < LONG) 1 else 2
        return direct + vocabulary.mapNotNull { w -> typos(q, w, allowed)?.let { w to TYPO + it } }
    }

    private fun direct(q: String, w: String): Int? = when {
        w == q -> 0
        w.startsWith(q) || (w.length >= MIN_STEM && q.startsWith(w) && q.length - w.length <= ENDING) -> PREFIX
        stem(w, q) -> INFLECTED
        q.length >= MIN_INSIDE && q in w -> INSIDE
        else -> null
    }

    /** „dřepy“ a „dřepu“, „kladkou“ a „kladka“: stejný začátek a jen jiná koncovka. */
    private fun stem(w: String, q: String): Boolean {
        val same = w.commonPrefixWith(q).length
        return same >= MIN_STEM && w.length - same <= 2 && q.length - same <= ENDING
    }

    /** Počet překlepů proti slovu nebo jeho začátku; nejvýš [allowed], jinak `null`. */
    private fun typos(q: String, w: String, allowed: Int): Int? {
        if (w.length < q.length - allowed || w.length < MIN_TYPO - 1) return null
        val d = Array(q.length + 1) { i -> IntArray(w.length + 1) { j -> if (i == 0) j else if (j == 0) i else 0 } }
        for (i in 1..q.length) for (j in 1..w.length) {
            val change = if (q[i - 1] == w[j - 1]) 0 else 1
            d[i][j] = minOf(d[i - 1][j] + 1, d[i][j - 1] + 1, d[i - 1][j - 1] + change)
            val swapped = i > 1 && j > 1 && q.regionMatches(i - 2, "${w[j - 1]}${w[j - 2]}", 0, 2)
            if (swapped) d[i][j] = minOf(d[i][j], d[i - 2][j - 2] + 1)
        }
        val best = minOf(d[q.length][w.length], d[q.length].drop(MIN_TYPO).minOrNull()?.plus(1) ?: Int.MAX_VALUE)
        return best.takeIf { it <= allowed }
    }

    /** Méně běžné podoby cviku až za běžné, pokud si o ně dotaz sám neřekne. */
    private fun penalty(e: ExerciseCatalog.Entry, query: List<String>): Int = (if (e.common) 0 else UNCOMMON) +
        (if (e.name.startsWith("WEIGHTED") && query.none { "weighted".startsWith(it) || it.startsWith("zate") }) SPECIAL else 0) +
        (if (e.name.endsWith("WHEELCHAIR") && query.none { "wheelchair".startsWith(it) || it.startsWith("vozi") }) SPECIAL else 0)

    private fun words(s: String): List<String> =
        Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).filter { it.category != CharCategory.NON_SPACING_MARK }.split(SEPARATOR).filter { it.isNotEmpty() }

    private val SEPARATOR = Regex("[^a-z0-9]+")
    private val STOP = setOf("s", "se", "na", "v", "ve", "o", "k", "ke", "z", "ze", "do", "pro", "a", "i", "the", "with", "on", "and", "of", "to", "for", "cvik", "cviky")
    private val DYNAMIC_WORDS = listOf("dynamika", "dynamicke", "vybusne", "explosive")
    private val GROUP_WORDS = mapOf(
        ExerciseGroup.CHEST to "hrudnik prsa prsni chest pecs", ExerciseGroup.BACK to "zada zadove back", ExerciseGroup.SHOULDERS to "ramena deltove shoulders delts",
        ExerciseGroup.ARMS to "paze ruce arms", ExerciseGroup.LEGS to "nohy hyzde zadek stehna legs glutes", ExerciseGroup.CORE to "bricho brisni stred core abs",
        ExerciseGroup.CARDIO to "kardio cardio", ExerciseGroup.MOBILITY to "joga protazeni mobilita yoga stretching mobility", ExerciseGroup.PILATES to "pilates",
    )
    private const val PREFIX = 1
    private const val INFLECTED = 2
    private const val INSIDE = 3
    private const val JOINED = 2
    private const val TYPO = 4
    private const val HINT = 2
    private const val UNCOMMON = 1
    private const val SPECIAL = 4
    private const val MIN_JOINED = 5
    private const val MIN_INSIDE = 3
    private const val MIN_STEM = 4
    private const val ENDING = 3
    private const val MIN_TYPO = 4
    private const val LONG = 7
}

/** Cviky podle svalu, který na figuríně člověk vybral. */
object MuscleSearch {
    /** Podle toho, co cvik s [muscle] dělá, od nejsilnějšího účinku. Napřed běžné cviky, a z nich ty, které míří hlavně na něj. */
    fun find(text: String, muscle: Muscle, own: Equipment = Equipment()): List<Pair<Effect, List<ExerciseCatalog.Entry>>> {
        val found = if (text.isNotBlank()) ExerciseSearch.find(text, null, muscle, own)
        else ExerciseCatalog.entries.filter(own::allows).sortedWith(compareBy({ !it.common }, { e -> e.effects().let { all -> all.values.count { it == all[muscle] } } }))
        return found.mapNotNull { e -> e.effects()[muscle]?.to(e) }.groupBy({ it.first }, { it.second }).toSortedMap().toList()
    }
}

private fun ExerciseCatalog.Entry.effects(): Map<Muscle, Effect> = Movements.of(this)?.muscles.orEmpty()
