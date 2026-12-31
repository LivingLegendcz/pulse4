package app.pulse4.analytics

import app.pulse4.analytics.NightDeviation.Input
import app.pulse4.analytics.NightDeviation.Result
import java.util.Random
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NightDeviationTest {
    /** Vyrovnaná historie kolem 100 s robustní SD kolem 10. */
    private fun history(n: Int = 60) = (0 until n).map { 100.0 + ((it * 7) % 13 - 6) * 2.2 }

    private fun input(key: String, today: Double?, days: Int = 60, higherIsBetter: Boolean = true) =
        Input(key, today, history(days), higherIsBetter, minSpread = 1.0)

    private fun day(vararg inputs: Input<String>) = assertIs<Result.Day<String>>(NightDeviation.evaluate(inputs.toList()))

    @Test
    fun `two inputs clearly worse make the day below usual, worst first`() {
        val d = day(input("a", 75.0), input("b", 65.0), input("c", 100.0))
        assertTrue(d.below)
        assertEquals(listOf("b", "a"), d.differing.map { it.key })
        assertEquals(3, d.compared.size)
        assertEquals(100.0, d.compared.first().usual, 0.5)
    }

    @Test
    fun `a single swing is named but does not change the verdict`() {
        val d = day(input("a", 75.0), input("b", 100.0))
        assertFalse(d.below)
        assertEquals(listOf("a"), d.differing.map { it.key })
    }

    @Test
    fun `one extreme input is enough`() = assertTrue(day(input("a", 40.0), input("b", 100.0)).below)

    @Test
    fun `direction decides what is worse`() {
        assertFalse(day(input("a", 125.0), input("b", 125.0)).below)
        assertTrue(day(input("a", 125.0, higherIsBetter = false), input("b", 125.0, higherIsBetter = false)).below)
    }

    @Test
    fun `an ordinary day lists nothing`() {
        val d = day(input("a", 95.0), input("b", 108.0))
        assertFalse(d.below)
        assertTrue(d.differing.isEmpty())
    }

    @Test
    fun `a value inside the range but close to the worse limit is pointed out, two make the day below usual`() {
        val low = day(input("a", 83.0), input("b", 100.0))
        assertFalse(low.below)
        assertTrue(low.differing.isEmpty())
        assertEquals("a" to false, low.nearWorse?.let { it.key to it.aboveUsual })
        assertEquals("a" to true, day(input("a", 117.0, higherIsBetter = false), input("b", 100.0)).nearWorse?.let { it.key to it.aboveUsual })
        val better = day(input("a", 117.0), input("b", 100.0))
        assertTrue(better.compared.first().nearEdge)
        assertNull(better.nearWorse)
        assertNull(day(input("a", 75.0), input("b", 100.0)).nearWorse, "za hranicí už je odchylka, ne blízkost")
        val both = day(input("a", 83.0), input("b", 83.0))
        assertTrue(both.below)
        assertNull(both.nearWorse)
    }

    @Test
    fun `short history, missing night and no data are different states`() {
        assertEquals(Result.Learning(12), NightDeviation.evaluate(listOf(input("a", 60.0, days = 30), input("b", 60.0, days = 12))))
        assertEquals(Result.Learning(0), NightDeviation.evaluate(listOf(input("a", 60.0, days = 30))))
        assertEquals(Result.WaitingForNight, NightDeviation.evaluate(listOf(input("a", null), input("b", null))))
        assertEquals(Result.WaitingForNight, NightDeviation.evaluate(listOf(input("a", 100.0), input("b", null))))
        assertEquals(Result.NoData, NightDeviation.evaluate(listOf(input("a", null, days = 0), input("b", null, days = 0))))
        assertIs<Result.Day<String>>(NightDeviation.evaluate(listOf(input("a", 100.0, days = 21), input("b", 100.0, days = 21))))
    }

    @Test
    fun `flat history does not turn a unit change into an extreme and broken values are ignored`() {
        val flat = Input("a", 51.0, List(30) { 50.0 }, higherIsBetter = false, minSpread = 1.5)
        val broken = Input("b", 50.0, List(30) { 50.0 } + listOf(Double.NaN, 0.0, -1.0), higherIsBetter = true, minSpread = 0.05, logScale = true)
        val d = day(flat, broken)
        assertFalse(d.below)
        assertTrue(d.differing.isEmpty())
        assertEquals(30, d.compared.last().days)
        assertEquals(Result.WaitingForNight, NightDeviation.evaluate(listOf(flat.copy(today = Double.NaN), broken.copy(today = 0.0))))
    }

    @Test
    fun `ordinary noise rarely triggers the card and a really bad night usually does`() {
        val rnd = Random(7)
        val shares = listOf(21, 60).flatMap { days -> listOf(0.0, 0.3).map { shared -> simulate(rnd, days, shared) } }
        shares.forEach { (falseAlarms, caught) ->
            assertTrue(falseAlarms in 0.03..0.14, "false alarms $shares")
            assertTrue(caught > 0.70, "caught $shares")
        }
    }

    /** Podíl běžných dní hlášených jako pod normálem a podíl zachycených nocí, kdy se tři z pěti vstupů zhorší o 2 SD. */
    private fun simulate(rnd: Random, days: Int, shared: Double, runs: Int = 4000): Pair<Double, Double> {
        var alarms = 0
        var caught = 0
        repeat(runs) {
            val common = DoubleArray(days + 1) { rnd.nextGaussian() * sqrt(shared) }
            val inputs = (0 until 5).map { k ->
                val x = common.map { it + rnd.nextGaussian() * sqrt(1 - shared) }
                Input(k, x.last(), x.dropLast(1), higherIsBetter = true, minSpread = 0.01)
            }
            if ((NightDeviation.evaluate(inputs) as Result.Day).below) alarms++
            val bad = inputs.map { if (it.key < 3) it.copy(today = it.today!! - 2.0) else it }
            if ((NightDeviation.evaluate(bad) as Result.Day).below) caught++
        }
        return alarms.toDouble() / runs to caught.toDouble() / runs
    }
}
