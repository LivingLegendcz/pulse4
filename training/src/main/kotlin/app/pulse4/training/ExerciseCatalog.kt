package app.pulse4.training

import app.pulse4.domain.Tr
import app.pulse4.domain.tr
import kotlinx.serialization.Serializable

/**
 * Cvik v kroku tréninku. [category] a [name] jsou klíče katalogu Garminu (např. `SQUAT` a `GOBLET_SQUAT`), takže je
 * zná Garmin Connect i hodinky. Krok s [reps] končí po opakováních; jeho délka je [DurationSpec.LapButton], aby ho
 * přečetla i starší verze aplikace, která opakování nezná.
 */
@Serializable
data class Exercise(val category: String, val name: String = "", val reps: Int? = null, val weightG: Int? = null) {
    val wellFormed: Boolean
        get() = KEY.matches(category) && (name.isEmpty() || KEY.matches(name)) && (reps == null || reps in REPS) && (weightG == null || weightG in WEIGHT_G)

    companion object {
        val REPS = 1..999
        val WEIGHT_G = 10..500_000
        const val G_PER_KG = 1000.0
        private val KEY = Regex("[A-Z0-9_]{1,80}")
    }
}

enum class ExerciseGroup(private val label: Tr) {
    CHEST(Tr("Hrudník", "Chest")),
    BACK(Tr("Záda", "Back")),
    SHOULDERS(Tr("Ramena", "Shoulders")),
    ARMS(Tr("Paže", "Arms")),
    LEGS(Tr("Nohy a hýždě", "Legs and glutes")),
    CORE(Tr("Břicho a střed těla", "Core")),
    CARDIO(Tr("Kardio", "Cardio")),
    MOBILITY(Tr("Jóga a protažení", "Yoga and stretching")),
    PILATES(Tr("Pilates")),
    ;

    val title: String get() = label()
}

/**
 * Všechny cviky, které Garmin Connect u tréninku uloží beze změny (neznámý název tiše zahodí), s čísly z veřejného
 * profilu FIT. Český název mají všechny; anglický mají vlastní jen běžné ([Entry.common]), ostatním se složí z klíče.
 * [Entry.demo] je ukázka, kterou předvádí figurína v seznamu cviků.
 * Data jsou v `exercises.txt`; čtou se až při prvním použití.
 */
object ExerciseCatalog {
    class Entry(val group: ExerciseGroup, val category: String, val categoryCode: Int, val name: String, val nameCode: Int, val czech: String, val english: String, val common: Boolean, val demo: String) {
        val title: String get() = tr(czech, english)
        val key: String get() = "$category/$name"
    }

    private val lines: List<String> by lazy {
        ExerciseCatalog::class.java.getResourceAsStream("/app/pulse4/training/exercises.txt")!!.bufferedReader().use { it.readLines() }.filter { !it.startsWith("#") }
    }

    /** Napřed běžné cviky v pořadí nabídky, potom zbytek katalogu. */
    val entries: List<Entry> by lazy {
        val codes = lines.filter { it.startsWith("@") }.associate { l -> l.drop(1).split(' ').let { it[0] to it[1].toInt() } }
        lines.filter { it[0].isLetter() }.map { line ->
            val texts = line.split('|')
            val (group, key, code, demo) = texts[0].split(' ')
            val (category, name) = key.split('/')
            Entry(ExerciseGroup.valueOf(group), category, codes.getValue(category), name, code.toInt(), texts[1], texts.getOrNull(2) ?: readable(category, name), common = texts.size > 2, demo)
        }
    }

    /** Další česká slova k anglickým slovům z názvů: cvik jde najít i pod slovem, které v jeho českém názvu není. */
    val synonyms: Map<String, List<String>> by lazy {
        lines.filter { it.startsWith("~") }.flatMap { l -> l.drop(1).split(':').let { (en, cs) -> en.split(' ').map { it to cs.split(' ') } } }.toMap()
    }

    private val byKey by lazy { entries.associateBy { it.key } }

    fun find(e: Exercise): Entry? = find("${e.category}/${e.name}")

    fun find(key: String): Entry? = byKey[key]

    /** Cvik mimo nabídku (z novější verze aplikace) se ukáže aspoň klíčem Garminu. */
    fun title(e: Exercise): String = find(e)?.title ?: readable(e.category, e.name)

    /** `SANDBAG/BACK_SQUAT` je „Sandbag back squat“: u náčiní, které v názvu cviku chybí, patří do názvu i kategorie. */
    private fun readable(category: String, name: String): String {
        val gear = GEAR[category]?.takeIf { it !in name }?.let { "${it}_" }.orEmpty()
        val seated = if (name.endsWith(WHEELCHAIR)) " (wheelchair)" else ""
        return (gear + name.removeSuffix(WHEELCHAIR).ifEmpty { category }).trim('_').replace('_', ' ').lowercase().replaceFirstChar(Char::uppercase) + seated
    }

    private const val WHEELCHAIR = "_WHEELCHAIR"
    private val GEAR = mapOf(
        "BANDED_EXERCISES" to "BANDED", "SUSPENSION" to "SUSPENSION", "SANDBAG" to "SANDBAG", "BATTLE_ROPE" to "BATTLE_ROPE",
        "SLED" to "SLED", "LADDER" to "LADDER", "TIRE" to "TIRE",
    )
}
