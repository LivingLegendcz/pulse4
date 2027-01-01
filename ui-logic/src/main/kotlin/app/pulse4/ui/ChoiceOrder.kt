package app.pulse4.ui

import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingOption

/** Vlastní pořadí druhů pohybu na kartě „Dnešní trénink“, uložené jako jména oddělená čárkou. */
object ChoiceOrder {
    /** Pauza se neřadí: její místo určuje, jak je člověk odpočatý. */
    val ALL: List<TrainingChoice> = TrainingChoice.entries - TrainingChoice.REST

    /** `null`, když si ho uživatel nenastavil. Neznámá jména se vynechají a chybějící druhy přijdou na konec. */
    fun parse(saved: String?): List<TrainingChoice>? {
        val known = saved.orEmpty().split(',').mapNotNull { name -> ALL.firstOrNull { it.name == name.trim() } }
        return if (known.isEmpty()) null else (known + ALL).distinct()
    }

    fun format(order: List<TrainingChoice>): String = order.joinToString(",") { it.name }

    /** Přesune položku na [from] o [by] míst; za kraj seznamu ne. */
    fun move(order: List<TrainingChoice>, from: Int, by: Int): List<TrainingChoice> =
        if (from !in order.indices || from + by !in order.indices) order else order.toMutableList().apply { add(from + by, removeAt(from)) }

    /** Dnešní nabídka ve vlastním pořadí; bez něj zůstane, jak je. */
    fun sort(options: List<TrainingOption>, saved: String?): List<TrainingOption> =
        parse(saved)?.let { order ->
            val rest = options.indexOfFirst { it.choice == TrainingChoice.REST }
            val moves = options.filter { it.choice in order }.sortedBy { order.indexOf(it.choice) }
            if (rest < 0) moves else moves.take(rest) + options[rest] + moves.drop(rest)
        } ?: options
}
