@file:Suppress("MagicNumber") // čísla zpráv a polí jsou daná formátem FIT (viz docs/garmin-ble-provenance.md)

package app.pulse4.training

import app.pulse4.domain.Sport
import java.io.ByteArrayOutputStream
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneOffset
import java.util.zip.CRC32

/** Údaje ze souboru tréninku, podle kterých k němu hodinky přiřadí den v kalendáři. */
data class WatchFileId(val manufacturer: Int, val product: Int, val serial: Long, val createdMs: Long)

/** Začátek času ve FIT (31. 12. 1989) v sekundách od roku 1970. */
internal const val EPOCH_S = 631_065_600L

/** Trénink připravený pro hodinky na den [date] (ISO). */
class WatchWorkout(val date: String, val id: WatchFileId, val fit: ByteArray)

/**
 * Soubory pro kalendář tréninků v hodinkách: každý trénink zvlášť a rozvrh, který říká, na který den patří. Hodinky
 * si rozvrh spojí jen s tréninky, které přijdou spolu s ním, a každý nový rozvrh nahradí celý předchozí.
 */
object WatchFit {
    /** Nejdelší název tréninku a rozvrhu v bajtech, bez koncové nuly. */
    const val MAX_NAME_BYTES = 48
    private const val GARMIN = 1
    private const val CONNECT = 65_534
    private const val DAY_S = 86_400L
    private const val POOL_CM = WorkoutValidator.POOL_M * 100
    private const val KILOGRAM = 1
    private const val POUND = 2
    private const val UNKNOWN = 65_534
    private val INTENSITY = mapOf(StepType.WORK to 0, StepType.REST to 1, StepType.WARMUP to 2, StepType.COOLDOWN to 3, StepType.RECOVERY to 4)

    /**
     * Vlastní soubor tréninku. Totožnost závisí jen na [scheduledId], dni a obsahu: opakované odeslání téhož tréninku
     * je pro hodinky tentýž soubor, upravený trénink je nový. Začátek názvu, který přidává Pulse4, ji nemění.
     */
    fun workout(w: Workout, scheduledId: String, date: String): WatchWorkout {
        val createdMs = (LocalDate.parse(date).toEpochDay() * DAY_S + crc32(w.signature() + w.name) % DAY_S) * 1000
        val id = WatchFileId(GARMIN, CONNECT, crc32(scheduledId).coerceIn(1L, 0x7FFF_FFFFL), createdMs)
        val steps = steps(w)
        val out = FitFile(bigEndian = false, protocol = 0x20, profile = 21_208)
        out.message(0, enum(0, 5), u16(1, id.manufacturer), u16(2, id.product), u32(4, seconds(createdMs)), u32z(3, id.serial))
        val kind = w.watchKind ?: WorkoutKind.OTHER
        val pool = if (kind == WorkoutKind.SWIM) arrayOf(u16(14, POOL_CM), enum(15, 0)) else emptyArray()
        out.message(26, enum(4, kind.fitSport), enum(11, kind.fitSubSport), u32z(5, 32), u16(6, steps.size), text(8, GarminWorkoutMapper.nameInGarmin(w)), *pool)
        steps.forEachIndexed { i, s -> out.message(27, u16(254, i), *s) }
        titles(w).forEachIndexed { i, (code, title) -> out.message(264, u16(254, i), u16(0, code.first), u16(1, code.second), text(2, title)) }
        return WatchWorkout(date, id, out.toByteArray())
    }

    /** Rozvrh pro [workouts]; [name] je název plánu, který hodinky ukážou v kalendáři. */
    fun schedule(workouts: List<WatchWorkout>, name: String, nowMs: Long): ByteArray {
        require(workouts.isNotEmpty()) // prázdný rozvrh by kalendář v hodinkách smazal
        val sorted = workouts.sortedBy { it.date }
        val out = FitFile(bigEndian = true, protocol = 0x10, profile = 21_213)
        out.message(0, enum(0, 7), u16(1, GARMIN), u16(2, CONNECT), u32(4, seconds(nowMs)), u32z(3, 1), u16(5, 1))
        out.message(49, u16(0, 26), u8(1, 0))
        val end = noon(sorted.last().date)
        out.message(
            137, u16(254, 1), text(0, name), u32(1, noon(sorted.first().date)), u32(2, end), u32(3, end),
            enum(4, 1), enum(5, 0), enum(6, 1), u8(7, (sorted.size - 1).coerceAtMost(255)), u8(8, 60),
        )
        for (w in sorted) out.message(
            28, u16(0, w.id.manufacturer), u16(1, w.id.product), u32z(2, w.id.serial), u32(3, seconds(w.id.createdMs)),
            enum(5, 0), u32(6, noon(w.date)), enum(4, 0), u8(10, 0), u16(7, 1),
        )
        return out.toByteArray()
    }

    /** Kroky v pořadí, v jakém je hodinky projdou; opakování je krok navíc, který se vrací na začátek skupiny. */
    private fun steps(w: Workout): List<Array<FitField>> = buildList {
        val perLeg = if (w.sport == Sport.CYCLING) 1 else 2 // běžecká kadence je ve FIT v krocích jedné nohy
        for (node in w.nodes) when (node) {
            is WorkoutNode.Step -> add(step(node, perLeg))
            is WorkoutNode.Repeat -> {
                val first = size
                node.steps.forEach { add(step(it, perLeg)) }
                add(fields(intensity = 0, duration = 6 to first.toLong(), target = 2, value = node.count.toLong(), range = null))
            }
        }
    }

    /** Názvy cviků, které hodinky ukážou u kroku; podle čísel by je pojmenovaly samy, jen ne nutně všechny. */
    private fun titles(w: Workout): List<Pair<Pair<Int, Int>, String>> =
        w.nodes.flatMap { if (it is WorkoutNode.Repeat) it.steps else listOf(it as WorkoutNode.Step) }
            .mapNotNull { it.exercise }.distinctBy { it.category to it.name }.map { codes(it) to ExerciseCatalog.title(it) }

    private fun codes(e: Exercise): Pair<Int, Int> = ExerciseCatalog.find(e)?.let { it.categoryCode to it.nameCode } ?: (UNKNOWN to 0)

    private fun step(s: WorkoutNode.Step, perLeg: Int): Array<FitField> {
        val duration = s.exercise?.reps?.let { 29 to it.toLong() } ?: when (val d = s.duration) {
            is DurationSpec.Time -> 0 to d.seconds * 1000L
            is DurationSpec.Distance -> 1 to d.meters * 100L
            DurationSpec.LapButton -> 5 to FitFile.EMPTY_U32
        }
        // Tep a výkon mají posun, aby se nepletly s procenty.
        val (target, range) = when (val t = s.target) {
            TargetSpec.None -> 2 to null
            is TargetSpec.Pace -> 0 to (1_000_000L / t.maxSecPerKm to 1_000_000L / t.minSecPerKm)
            is TargetSpec.HeartRate -> 1 to (t.minBpm + 100L to t.maxBpm + 100L)
            is TargetSpec.Cadence -> 3 to ((t.min / perLeg).toLong() to (t.max / perLeg).toLong())
            is TargetSpec.Power -> 4 to (t.minW + 1000L to t.maxW + 1000L)
        }
        val exercise = s.exercise?.let { e ->
            val (category, name) = codes(e)
            listOfNotNull(u16(10, category), u16(11, name), e.weightG?.let { u16(12, it / 10) })
        }.orEmpty()
        return fields(INTENSITY.getValue(s.stepType), duration, target, 0, range, if (exercise.size > 2) KILOGRAM else POUND) + exercise
    }

    private fun fields(intensity: Int, duration: Pair<Int, Long>, target: Int, value: Long, range: Pair<Long, Long>?, weightUnit: Int = POUND) = arrayOf(
        enum(7, intensity), enum(1, duration.first), u32(2, duration.second), enum(3, target), u32(4, value),
        u32(5, range?.first ?: FitFile.EMPTY_U32), u32(6, range?.second ?: FitFile.EMPTY_U32),
        u32(20, 0), u16(13, weightUnit), // stejně jako v souborech z Garmin Connect; bez toho hodinky trénink v kalendáři zamlčí
    )

    private fun crc32(text: String): Long = CRC32().apply { update(text.toByteArray()) }.value
    private fun seconds(epochMs: Long): Long = epochMs / 1000 - EPOCH_S

    /** Den se zapisuje jako poledne UTC, takže ho žádné časové pásmo neposune na sousední. */
    private fun noon(date: String): Long = LocalDate.parse(date).toEpochSecond(LocalTime.NOON, ZoneOffset.UTC) - EPOCH_S

    private fun text(num: Int, v: String): FitField {
        var cut = v
        while (cut.toByteArray().size > MAX_NAME_BYTES) cut = cut.substring(0, cut.offsetByCodePoints(cut.length, -1))
        if (cut != v) cut = cut.substringBeforeLast(' ')
        val bytes = cut.toByteArray() + 0
        return FitField(num, 0x07, bytes.size, 0, bytes)
    }
}

internal fun enum(num: Int, v: Int) = FitField(num, 0x00, 1, v.toLong())
internal fun u8(num: Int, v: Int) = FitField(num, 0x02, 1, v.toLong())
internal fun u16(num: Int, v: Int) = FitField(num, 0x84, 2, v.toLong())
internal fun u32(num: Int, v: Long) = FitField(num, 0x86, 4, v)
internal fun u32z(num: Int, v: Long) = FitField(num, 0x8C, 4, v)

/** Jedno pole zprávy: číslo, základní typ a velikost podle FIT; text nese [bytes]. */
internal class FitField(val num: Int, val type: Int, val size: Int, val value: Long, val bytes: ByteArray? = null)

/** Skládá FIT soubor: hlavička, definice při každé změně tvaru zprávy, data a kontrolní součty. */
internal class FitFile(private val bigEndian: Boolean, private val protocol: Int, private val profile: Int) {
    private val body = ByteArrayOutputStream()
    private var defined: List<Int> = emptyList()

    fun message(num: Int, vararg fields: FitField) {
        val shape = listOf(num) + fields.flatMap { listOf(it.num, it.size, it.type) }
        if (shape != defined) {
            body.write(0x40)
            body.write(0)
            body.write(if (bigEndian) 1 else 0)
            body.write(number(num.toLong(), 2, bigEndian))
            body.write(fields.size)
            shape.drop(1).forEach(body::write)
            defined = shape
        }
        body.write(0)
        fields.forEach { body.write(it.bytes ?: number(it.value, it.size, bigEndian)) }
    }

    fun toByteArray(): ByteArray {
        val start = byteArrayOf(14, protocol.toByte()) + number(profile.toLong(), 2) + number(body.size().toLong(), 4) + ".FIT".toByteArray()
        val file = start + number(crc16(start), 2) + body.toByteArray()
        return file + number(crc16(file), 2)
    }

    private fun number(v: Long, size: Int, big: Boolean = false) =
        ByteArray(size) { (v ushr (8 * if (big) size - 1 - it else it)).toByte() }

    /** CRC-16 formátu FIT (obrácený polynom 0xA001). */
    private fun crc16(data: ByteArray): Long = data.fold(0) { crc, b ->
        (0 until 8).fold(crc xor (b.toInt() and 0xFF)) { c, _ -> if (c and 1 == 1) (c ushr 1) xor 0xA001 else c ushr 1 }
    }.toLong()

    companion object {
        /** Hodnota „nevyplněno“. */
        const val EMPTY_U32 = 0xFFFF_FFFFL
    }
}
