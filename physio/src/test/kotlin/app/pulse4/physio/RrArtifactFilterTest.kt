package app.pulse4.physio

import app.pulse4.domain.Quality
import java.util.Random
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Adaptivní filtr artefaktů: dechová sinusová arytmie (i silná a pomalá) musí zůstat celá,
 * skutečné artefakty (vynechaný a falešný úder, extrasystola) se musí najít.
 * Čísla jsou ověřená referenční implementací v numpy na stejných řadách.
 */
class RrArtifactFilterTest {
    private val filter = RrArtifactFilter()

    private fun breathing(n: Int, meanMs: Double, amplitude: Double, beatsPerBreath: Double): List<Double> =
        List(n) { meanMs * (1.0 + amplitude * sin(2.0 * PI * it / beatsPerBreath)) }

    private fun plainRmssd(rr: List<Double>): Double =
        sqrt((1 until rr.size).sumOf { (rr[it] - rr[it - 1]) * (rr[it] - rr[it - 1]) } / (rr.size - 1))

    private fun flagged(rr: List<Double>, breakBefore: Set<Int> = emptySet()): List<Int> {
        val ok = filter.classify(rr, breakBefore)
        return ok.indices.filter { !ok[it] }
    }

    /**
     * Glasgow University ECG database (GUDB), osoba 18, úloha „sitting“ (2 minuty, 64 bpm), R vlny z hrudního
     * pásu, 250 Hz. Howell & Porr 2018, DOI 10.5525/gla.researchdata.716, licence CC BY 3.0.
     * Učebnicová dechová arytmie: RR 708–1248 ms, největší změna mezi sousedními údery 37 %, žádná
     * dvojice krátký–dlouhý (žádná extrasystola). Původní filtr (20 % od mediánu) vyřadil 22 ze 126 úderů.
     */
    private val strongBreathingArrhythmia: List<Double> = listOf(
        808, 840, 892, 892, 824, 776, 756, 788, 896, 992, 1028, 992, 896, 828, 784, 816,
        904, 936, 928, 892, 800, 744, 708, 708, 768, 1024, 1048, 1080, 1028, 984, 920, 872,
        812, 776, 780, 920, 1108, 1096, 1064, 924, 828, 860, 876, 844, 812, 796, 936, 1072,
        1124, 1068, 1004, 884, 796, 796, 900, 1104, 1120, 1052, 1004, 968, 960, 892, 836, 780,
        776, 924, 1056, 1112, 1088, 1092, 1072, 1008, 868, 784, 772, 824, 1000, 1040, 1044, 1016,
        972, 948, 920, 856, 828, 820, 924, 1092, 1084, 1100, 1060, 1032, 1012, 900, 824, 812,
        1044, 1248, 1196, 1164, 1128, 1000, 892, 872, 1196, 1056, 964, 924, 960, 1064, 1136, 1132,
        1100, 984, 872, 852, 960, 1076, 1140, 1112, 1068, 948, 848, 792, 840, 960,
    ).map { it.toDouble() }

    /**
     * GUDB, osoba 00, úloha „maths“: na indexech 107–108 je předčasný stah s kompenzační pauzou
     * (…, 816, 700, 1052, 844, …), jinak pravidelný rytmus s RMSSD kolem 47 ms.
     */
    private val recordingWithPrematureBeat: List<Double> = listOf(
        884, 800, 840, 792, 760, 828, 868, 812, 900, 844, 784, 832, 808, 784, 840, 808,
        788, 896, 904, 812, 864, 832, 780, 828, 832, 776, 860, 908, 848, 880, 932, 872,
        844, 784, 760, 784, 772, 840, 908, 888, 840, 852, 796, 792, 832, 880, 836, 932,
        932, 820, 828, 836, 816, 772, 736, 788, 836, 820, 888, 940, 928, 860, 912, 880,
        848, 888, 912, 880, 908, 944, 916, 892, 928, 888, 836, 888, 868, 820, 860, 852,
        800, 840, 876, 812, 876, 920, 868, 884, 856, 784, 800, 812, 744, 728, 740, 772,
        796, 736, 728, 764, 868, 864, 804, 828, 824, 772, 816, 700, 1052, 844, 884, 840,
        832, 900, 880, 808, 844, 860, 804, 848, 820, 764, 808, 844, 796, 832, 856, 836,
        848, 900, 828, 792, 744, 780, 768, 808, 880, 856, 804, 872, 832, 756, 776,
    ).map { it.toDouble() }

    @Test fun `slow breathing arrhythmia of a high HRV athlete is kept whole`() {
        // 50 bpm, 8 úderů na dech (asi 6 dechů/min), RSA ±12,5 %: RMSSD 81,4 ms. Původní filtr vyřadil 11,3 % úderů
        // a RMSSD nadhodnotil o 10 %.
        val rr = breathing(150, 1200.0, 0.125, 8.0)
        val m = HrvCalculator.compute(rr)!!
        assertEquals(0.0, m.artifactRatio)
        assertEquals(81.37, m.rmssdMs, 0.01)
        // Stejná amplituda při rychlejším dechu (4 údery na dech).
        val fast = HrvCalculator.compute(breathing(150, 1200.0, 0.125, 4.0))!!
        assertEquals(0.0, fast.artifactRatio)
        assertEquals(150.0, fast.rmssdMs, 0.01)
    }

    @Test fun `breathing arrhythmia from 4 to 12 beats per breath and 5 to 20 percent amplitude is never flagged`() {
        val noise = Random(14)
        for (mean in listOf(800.0, 1100.0, 1200.0, 1500.0)) {
            for (period in listOf(4.0, 4.5, 5.0, 6.0, 7.0, 7.3, 8.0, 9.0, 10.0, 12.0)) {
                for (amplitude in listOf(0.05, 0.075, 0.10, 0.125, 0.15, 0.175, 0.20)) {
                    val clean = breathing(180, mean, amplitude, period)
                    if (clean.max() > 1950.0) continue
                    assertEquals(emptyList(), flagged(clean), "průměr $mean ms, $period úderů na dech, amplituda $amplitude")
                    val noisy = clean.map { it + 10.0 * noise.nextGaussian() }
                    assertEquals(emptyList(), flagged(noisy), "se šumem 10 ms: průměr $mean ms, $period úderů na dech, amplituda $amplitude")
                }
            }
        }
    }

    @Test fun `real sinus recording with strong breathing arrhythmia has no artifacts and is graded reliable`() {
        val rr = strongBreathingArrhythmia
        val metrics = HrvCalculator.compute(rr)!!
        assertEquals(0, metrics.totalBeats - metrics.acceptedBeats, "vyřazené údery")
        assertEquals(87.5, plainRmssd(rr), 0.05)
        assertEquals(plainRmssd(rr), metrics.rmssdMs, 1e-9)
        val config = MorningHrvConfig(measureMs = 120_000)
        val warnings = MorningHrvGrading.warnings(config, metrics, shortened = false, contactLost = false)
        assertEquals(emptySet(), warnings)
        assertEquals(Quality.OK, MorningHrvGrading.quality(config, metrics, warnings))
    }

    @Test fun `premature beat with compensatory pause in a real recording is removed as a pair`() {
        val rr = recordingWithPrematureBeat
        assertEquals(listOf(107, 108), flagged(rr))
        val metrics = HrvCalculator.compute(rr)!!
        assertEquals(59.0, plainRmssd(rr), 0.05)
        assertEquals(47.5, metrics.rmssdMs, 0.05)
    }

    @Test fun `missed extra and premature beats are found inside breathing arrhythmia`() {
        for ((mean, amplitude, period) in listOf(Triple(900.0, 0.08, 6.0), Triple(900.0, 0.10, 8.0), Triple(850.0, 0.12, 7.0))) {
            val base = breathing(180, mean, amplitude, period)
            for (pos in 10 until 170) {
                // Vynechaný úder: dva intervaly splynou v jeden.
                val missed = base.toMutableList().apply { this[pos] = this[pos] + removeAt(pos + 1) }
                assertEquals(listOf(pos), flagged(missed), "vynechaný úder na $pos ($mean, $amplitude, $period)")
                // Falešně detekovaný úder: jeden interval se rozdělí na dva, vyřadit se musí obě části.
                val extra = base.toMutableList().apply {
                    val first = this[pos] * 0.45
                    this[pos] = this[pos] - first
                    add(pos, first)
                }
                assertEquals(listOf(pos, pos + 1), flagged(extra), "falešný úder na $pos ($mean, $amplitude, $period)")
                // Extrasystola: předčasný stah o 30 % a kompenzační pauza.
                val premature = base.toMutableList().apply {
                    val shift = this[pos] * 0.30
                    this[pos] = this[pos] - shift
                    this[pos + 1] = this[pos + 1] + shift
                }
                val found = flagged(premature)
                assertTrue(found.containsAll(listOf(pos, pos + 1)), "extrasystola na $pos ($mean, $amplitude, $period): $found")
                assertTrue(found.size <= 3, "kromě extrasystoly nejvýš jeden sousední úder: $found")
            }
        }
    }

    @Test fun `asymmetric breathing wave with one abrupt step per breath is not mistaken for premature beats`() {
        // 5 úderů na dech: čtyři kroky +20 ms a jeden skok −80 ms, šum 5 ms. Kvartily by prudké kroky neviděly
        // (je jich 20 %) a práh by spadl na úroveň šumu.
        val noise = Random(5)
        val rr = List(180) { 960.0 + (it % 5) * 20.0 + 5.0 * noise.nextGaussian() }
        assertEquals(emptyList(), flagged(rr))
    }

    @Test fun `interval after a gap is not compared with the beats before the gap`() {
        // Po výpadku se tep ustálí jinde: bez hranice by skok 900 → 1050 ms nebyl artefakt, ale ani s hranicí
        // se žádný úder nevyřadí, protože každý úsek je sám v sobě pravidelný.
        val shifted = List(20) { 900.0 } + List(20) { 1050.0 }
        assertEquals(emptyList(), flagged(shifted, breakBefore = setOf(20)))
        // Dlouhý interval hned za mezerou se pozná podle návratu dalšího úderu, i když nemá předchůdce.
        val rr = List(40) { 900.0 + 15.0 * sin(2.0 * PI * it / 5.0) }.toMutableList()
        rr[20] = 1500.0
        assertEquals(listOf(20), flagged(rr, breakBefore = setOf(20)))
        // Pozvolný pokles na začátku záznamu (doznívající ustálení) artefakt není.
        val settling = listOf(924.0, 872.0, 792.0, 740.0) + List(60) { 740.0 + 35.0 * sin(2.0 * PI * it / 5.0) }
        assertEquals(emptyList(), flagged(settling))
    }

    @Test fun `thresholds stay bounded when a third of the intervals are doubled`() {
        // Každý třetí interval dvojnásobný: rozptyl řady je samý artefakt, bez horní meze prahu by prošlo vše.
        val pattern = listOf(1000.0, 1040.0, 980.0, 1020.0)
        val rr = List(121) { if ((it + 1) % 3 == 0) pattern[it % 4] * 1.9 else pattern[it % 4] }
        val ok = filter.classify(rr)
        assertTrue(rr.indices.filter { (it + 1) % 3 == 0 }.none { ok[it] }, "každý zdvojený interval je vyřazen")
        assertTrue(HrvCalculator.compute(rr).let { it == null || it.artifactRatio > 0.20 }, "záznam je nad hranicí pro odmítnutí")
    }

    @Test fun `low variability does not shrink the thresholds to sensor noise`() {
        // RMSSD kolem 3 ms: kroky do 20 ms nejsou artefakt, skok o 150 ms a zpět ano.
        val noise = Random(3)
        val rr = List(120) { 700.0 + 2.0 * noise.nextGaussian() }.toMutableList()
        assertEquals(emptyList(), flagged(rr))
        rr[60] = 850.0
        assertEquals(listOf(60), flagged(rr))
    }

    @Test fun `rmssd of filtered series stays within two percent for clean recordings`() {
        for (rr in listOf(strongBreathingArrhythmia, breathing(150, 1200.0, 0.15, 8.0), breathing(170, 1000.0, 0.06, 4.5))) {
            val m = HrvCalculator.compute(rr)!!
            val expected = plainRmssd(rr)
            assertTrue(abs(m.rmssdMs - expected) / expected <= 0.02, "RMSSD ${m.rmssdMs} místo $expected")
        }
    }
}
