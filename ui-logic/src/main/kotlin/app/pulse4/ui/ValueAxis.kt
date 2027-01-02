package app.pulse4.ui

import kotlin.math.ceil
import kotlin.math.floor

/** Svislá osa grafu: celá čísla po „kulatém“ kroku, do kterých se vejdou všechny hodnoty. */
data class ValueAxis(val low: Int, val high: Int, val step: Int) {
    val lines: IntProgression get() = low..high step step

    /** Kde mezi spodní (0) a horní (1) čarou hodnota leží. */
    fun part(value: Double): Float = ((value - low) / (high - low)).toFloat()

    companion object {
        private const val MAX_STEPS = 4
        private val ROUND = listOf(1, 2, 5)

        /** [limit] je nejvyšší možná hodnota, třeba 100 %: nad ni osa nepokračuje. */
        fun of(values: List<Double>, fromZero: Boolean = false, limit: Int? = null): ValueAxis {
            val min = if (fromZero) 0.0 else values.min()
            val max = maxOf(values.max(), min)
            val steps = generateSequence(1) { it * 10 }.flatMap { ten -> ROUND.map { it * ten } }
            val step = steps.first { ceil(max / it) - floor(min / it) <= MAX_STEPS }
            val low = floor(min / step).toInt() * step
            val high = ceil(max / step).toInt() * step
            if (low < high) return ValueAxis(low, high, step)
            // Všechny hodnoty stejné: okolo nich zůstane místo.
            return ValueAxis(maxOf(low - step, 0), (high + step).let { if (limit == null) it else minOf(it, maxOf(limit, 1)) }, step)
        }
    }
}
