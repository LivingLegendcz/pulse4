package app.pulse4.training

import kotlin.test.Test
import kotlin.test.assertEquals

class WeightFitTest {
    /** Ověřeno čtečkou Garmin FIT SDK (garmin-fit-sdk pro Python): dvě zprávy weight_scale, prázdná pole chybí. */
    @Test
    fun a_weighing_carries_its_composition_and_leaves_out_what_was_not_measured() {
        val full = BodyWeighIn("a", 1_798_790_400_000L, "2027-01-01", "Europe/Prague", 80.25, 18.4, 55.1, 61.9, 3.2)
        val fit = WeightFit.file(listOf(full, full.copy(key = "b", atMs = full.atMs - 86_400_000L, fatPct = null, waterPct = null, muscleKg = null, boneKg = null)))
        val hex = fit.joinToString("") { "%02x".format(it) }
        fun u16(v: Int) = "%02x%02x".format(v and 0xFF, v shr 8)
        assertEquals(1, hex.split(u16(8025) + u16(1840) + u16(5510) + u16(320) + u16(6190)).size - 1)
        assertEquals(1, hex.split(u16(8025) + "ffff".repeat(4)).size - 1)
        assertEquals(fit.size - 16, (0 until 4).sumOf { (fit[4 + it].toInt() and 0xFF) shl (8 * it) })
    }
}
