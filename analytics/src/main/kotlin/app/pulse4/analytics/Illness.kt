package app.pulse4.analytics

import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Nemoc, kterou si člověk sám označil, a postupný návrat po ní.
 *
 * Kolik dní má návrat trvat, žádná studie nestanovila. Konsenzus MOV k nemocem dýchacích cest (Schwellnus et al. 2022,
 * Br J Sports Med 56:1066) radí začít po odeznění příznaků krátce a zvolna a pak zvyšovat postupně, po těžší nemoci
 * pomaleji. Proto návrat trvá stejně dlouho jako nemoc ([MIN_RETURN]–[MAX_RETURN] dní) a má tři stejné díly; délka
 * i dělení jsou naše pravidla.
 */
data class Illness(val from: LocalDate, /** První den bez příznaků; `null` = nemoc trvá. */ val wellFrom: LocalDate? = null) {
    enum class Step { SHORT, EASY, REGULAR }

    /** Kolikátý den návratu z kolika. */
    data class Return(val day: Int, val of: Int) {
        val step: Step get() = Step.entries[(day - 1) * Step.entries.size / of]
    }

    fun dayOfIllness(today: LocalDate): Int = (ChronoUnit.DAYS.between(from, today).toInt() + 1).coerceAtLeast(1)

    /** `null`, když nemoc trvá nebo už je návrat hotový. */
    fun returning(today: LocalDate): Return? {
        val well = wellFrom ?: return null
        val length = ChronoUnit.DAYS.between(from, well).toInt().coerceIn(MIN_RETURN, MAX_RETURN)
        return Return((ChronoUnit.DAYS.between(well, today).toInt() + 1).coerceAtLeast(1), length).takeIf { it.day <= length }
    }

    override fun toString(): String = "$from/${wellFrom ?: ""}"

    companion object {
        const val MIN_RETURN = 3
        const val MAX_RETURN = 14

        fun parse(saved: String?): Illness? {
            val days = saved.orEmpty().split('/').map { runCatching { LocalDate.parse(it) }.getOrNull() }
            return days.first()?.let { Illness(it, days.getOrNull(1)) }
        }

        /** Nemoc od dneška; když se vrátí během návratu, počítá se dál ta původní. */
        fun marked(before: Illness?, today: LocalDate): Illness =
            before?.takeIf { it.wellFrom == null || it.returning(today) != null }?.copy(wellFrom = null) ?: Illness(today)
    }
}
