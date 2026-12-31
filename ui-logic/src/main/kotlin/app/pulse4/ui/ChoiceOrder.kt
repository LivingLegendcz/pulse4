package app.pulse4.ui

import app.pulse4.analytics.TrainingChoice
import app.pulse4.analytics.TrainingOption

/** Vlastní pořadí druhů pohybu na kartě „Dnešní trénink“, uložené jako jména oddělená čárkou. */
object ChoiceOrder {
    /** `null`, když si ho uživatel nenastavil. Neznámá jména se vynechají a chybějící druhy přijdou na konec. */
    fun parse(saved: String?): List<TrainingChoice>? {
        val known = saved.orEmpty().split(',').mapNotNull { name -> TrainingChoice.entries.firstOrNull { it.name == name.trim() } }
        return if (known.isEmpty()) null else (known + TrainingChoice.entries).distinct()
    }

    fun format(order: List<TrainingChoice>): String = order.joinToString(",") { it.name }

    /** Přesune položku na [from] o [by] míst; za kraj seznamu ne. */
    fun move(order: List<TrainingChoice>, from: Int, by: Int): List<TrainingChoice> =
        if (from !in order.indices || from + by !in order.indices) order else order.toMutableList().apply { add(from + by, removeAt(from)) }

    /** Dnešní nabídka ve vlastním pořadí; bez něj zůstane, jak je. */
    fun sort(options: List<TrainingOption>, saved: String?): List<TrainingOption> =
        parse(saved)?.let { order -> options.sortedBy { order.indexOf(it.choice) } } ?: options
}
