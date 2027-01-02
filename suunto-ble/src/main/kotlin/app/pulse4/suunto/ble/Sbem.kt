@file:Suppress("MagicNumber") // rozložení bajtů je dané protokolem (viz docs/suunto-ble.md)

package app.pulse4.suunto.ble

import app.pulse4.domain.tr
import kotlin.math.abs
import kotlin.math.pow

/*
 * SBEM: formát, ve kterém hodinky ukládají tréninky a spánek. Řada bloků [číslo][délka][hodnota]. Co které číslo
 * u tréninku znamená, se liší podle modelu i verze hodinek, proto se to vždy bere z tabulky, kterou hodinky samy pošlou.
 */

internal class SbemChunk(val id: Int, val value: ByteArray)

/** Bloky souboru. U [strict] musí soubor končit přesně za posledním blokem, jinak je neúplný. */
@Suppress("CyclomaticComplexMethod") // dvě šířky čísla a dvě délky
internal fun sbemChunks(file: ByteArray, magic: String, strict: Boolean = true): Sequence<SbemChunk> {
    val head = magic.toByteArray(Charsets.US_ASCII)
    if (file.size < head.size || !head.indices.all { file[it] == head[it] }) throw SuuntoException(tr("Neznámý formát dat z hodinek.", "Unknown format of the watch data."))
    return sequence {
        var pos = head.size
        while (pos < file.size) {
            var at = pos
            fun take(size: Int): Long? = if (at + size > file.size) null else {
                (if (size == 1) u8(file, at).toLong() else if (size == 2) u16(file, at).toLong() else u32(file, at)).also { at += size }
            }
            val id = take(1).let { if (it == 0xFFL) take(2) else it }
            val length = take(1).let { if (it == 0xFFL) take(4) else it }
            if (id == null || length == null || at + length > file.size) {
                if (strict) throw SuuntoException(tr("Data z hodinek jsou neúplná.", "The watch data are incomplete."))
                return@sequence
            }
            pos = at + length.toInt()
            yield(SbemChunk(id.toInt(), file.copyOfRange(at, pos)))
        }
    }
}

/**
 * Rozbalení tréninku (formát heatshrink, okno 2^7, opakování 2^5). Bity od nejvyššího: 1 a osm bitů je samostatný bajt,
 * 0 a dvanáct bitů je opakování dřívějšího úseku.
 */
@Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // čtečka bitů a dva druhy značek
internal fun unpack(data: ByteArray): ByteArray {
    var out = ByteArray(maxOf(64, data.size * 3))
    var length = 0
    var pos = 0L
    fun read(bits: Int): Int {
        if (pos + bits > data.size * 8L) return -1
        var value = 0
        repeat(bits) {
            value = (value shl 1) or ((data[(pos shr 3).toInt()].toInt() shr (7 - (pos and 7).toInt())) and 1)
            pos++
        }
        return value
    }
    fun append(b: Byte) {
        if (length == out.size) out = out.copyOf(out.size * 2)
        out[length++] = b
    }
    while (true) {
        when (read(1)) {
            1 -> read(8).takeIf { it >= 0 }?.let { append(it.toByte()) } ?: break
            0 -> {
                val distance = read(7) + 1
                val count = read(5) + 1
                if (distance == 0 || count == 0) break
                repeat(count) { append(if (distance <= length) out[length - distance] else 0) }
            }
            else -> break
        }
    }
    return out.copyOf(length)
}

/** Převod hodnoty z hodinek, třeba `x/5-1000`. Vrací násobek a posun; `null`, když výraz není přímková úměra. */
internal fun linear(expression: String): Pair<Double, Double>? = try {
    val formula = Formula(expression)
    val offset = formula.at(0.0)
    val scale = formula.at(1.0) - offset
    val far = formula.at(1000.0)
    val expected = offset + 1000.0 * scale
    (scale to offset).takeIf { far.isFinite() && abs(far - expected) <= 1e-9 * maxOf(1.0, abs(expected)) }
} catch (_: NumberFormatException) {
    null
}

/** Výraz s `x`, `PI`, čísly, závorkami a operacemi + - * / ^. */
private class Formula(text: String) {
    private val text = text.filterNot(Char::isWhitespace)
    private var pos = 0
    private var x = 0.0

    fun at(value: Double): Double {
        pos = 0
        x = value
        return sum().also { if (pos != text.length) throw NumberFormatException(text) }
    }

    private fun take(token: String): Boolean = text.startsWith(token, pos).also { if (it) pos += token.length }

    private fun sum(): Double {
        var value = product()
        while (true) value = if (take("+")) value + product() else if (take("-")) value - product() else return value
    }

    private fun product(): Double {
        var value = signed()
        while (true) value = if (take("*")) value * signed() else if (take("/")) value / signed() else return value
    }

    private fun signed(): Double = if (take("-")) -signed() else atom().let { if (take("^")) it.pow(signed()) else it }

    private fun atom(): Double = when {
        take("(") -> sum().also { if (!take(")")) throw NumberFormatException(text) }
        take("PI") -> Math.PI
        take("x") -> x
        else -> {
            val number = NUMBER.matchAt(text, pos)?.value ?: throw NumberFormatException(text)
            pos += number.length
            number.toDouble()
        }
    }

    private companion object {
        val NUMBER = Regex("[0-9]+(\\.[0-9]*)?([eE][+-]?[0-9]+)?")
    }
}

/** Tabulka polí, kterou hodinky posílají ke každému tréninku. */
internal class SbemTable(raw: ByteArray) {
    private class Field(
        val name: String,
        val format: String,
        /** Počet bajtů; -1 je text ukončený nulou, `null` neznámý formát. */
        val size: Int?,
        /** Hodnota, která znamená „neměřeno“. */
        val missing: Double?,
        /** Násobek a posun; `null`, když převod neznáme a hodnotu nejde použít. */
        val scale: Pair<Double, Double>?,
        /** Pole, ke kterému se tento rozdíl přičítá; 0 u běžné hodnoty. */
        val deltaOf: Int,
    )

    private val fields = HashMap<Int, Field>()
    private val groups = HashMap<Int, List<Int>>()

    init {
        for (chunk in sbemChunks(raw, MAGIC)) {
            if (chunk.id != 0 || chunk.value.size < 3) continue
            val id = u16(chunk.value, 0)
            val text = String(chunk.value, 2, chunk.value.size - 2, Charsets.UTF_8).substringBefore('\u0000')
            val tags = text.split('\n').filter { it.startsWith("<") && '>' in it }.associate { it.substring(1).substringBefore('>') to it.substringAfter('>') }
            val group = tags["GRP"]
            if (group != null) groups[id] = group.split(',').mapNotNull { it.trim().toIntOrNull() } else fields[id] = field(tags)
        }
        if (groups.isEmpty()) throw SuuntoException(tr("Tabulka polí z hodinek je prázdná.", "The field table from the watch is empty."))
    }

    private fun field(tags: Map<String, String>): Field {
        val path = tags["PTH"].orEmpty()
        val form = tags["FRM"].orEmpty()
        val format = form.substringBefore(',').substringBefore(':')
        return Field(
            name = PREFIXES.fold(path) { rest, prefix -> rest.removePrefix(prefix) }.replace('+', '.'),
            format = format,
            size = if (form.isEmpty()) 0 else SIZES[format],
            missing = form.takeUnless { format == "enum" }?.split(',')?.firstOrNull { it.startsWith("nillable=") }?.substringAfter('=')?.toDoubleOrNull(),
            scale = if ("MOD" in tags) linear(tags.getValue("MOD").substringBefore(',')) else 1.0 to 0.0,
            deltaOf = tags["DELTAREF"]?.trim()?.toIntOrNull() ?: 0,
        )
    }

    /**
     * Projde soubor a pro každý blok zavolá [visit] s jeho časem (UTC v ms), posunem zóny v minutách a hodnotami v jednotkách
     * hodinek (tep a kadence v Hz, poloha v radiánech, teplota v kelvinech). Chybějící měření v hodnotách není. Mapa se
     * mezi bloky používá znovu, protože trénink jich má statisíce.
     */
    fun read(file: ByteArray, visit: (timeMs: Long?, offsetMin: Int?, values: Map<String, Double>) -> Unit) {
        val running = HashMap<Int, Double>()
        val values = HashMap<String, Double>()
        for (chunk in sbemChunks(file, MAGIC)) {
            values.clear()
            val offset = readGroup(groups[chunk.id] ?: continue, chunk.value, running, values)
            visit(values[TIME]?.toLong()?.takeIf { it > 0 }, offset, values)
        }
    }

    @Suppress("CyclomaticComplexMethod", "LoopWithTooManyJumpStatements") // jedna větev na druh pole
    private fun readGroup(members: List<Int>, value: ByteArray, running: HashMap<Int, Double>, out: HashMap<String, Double>): Int? {
        var offset: Int? = null
        var pos = 0
        for (id in members) {
            val field = fields[id] ?: break
            val size = field.size ?: break // dál už rozdělení bloku neznáme
            if (size < 0) {
                while (pos < value.size && value[pos] != 0.toByte()) pos++
                pos++
                continue
            }
            if (size == 0) continue
            if (pos + size > value.size) break // blok smí být kratší než seznam polí
            if (field.format == "local64") {
                val quarters = value[pos + 7].toInt()
                offset = offset ?: (quarters * 15)
                val utc = ((u64(value, pos) and LOCAL_MS) - quarters * QUARTER_MS).toDouble()
                running[id] = utc // další bloky nesou jen rozdíl proti tomuto času
                out[field.name] = utc
            } else {
                number(id, field, raw(field.format, value, pos), running)?.let { (name, number) -> out[name] = number }
            }
            pos += size
        }
        return offset
    }

    @Suppress("ReturnCount") // každý důvod, proč hodnota chybí, končí zvlášť
    private fun number(id: Int, field: Field, raw: Double, running: HashMap<Int, Double>): Pair<String, Double>? {
        val base = field.deltaOf.takeIf { it != 0 }
        val target = if (base == null) field else fields[base] ?: return null
        val absolute = if (base == null) raw else raw + (running[base] ?: return null)
        if (base == null && absolute == target.missing) return null // nesmí být základem dalších rozdílů
        running[base ?: id] = absolute
        val (factor, shift) = target.scale ?: return null
        return target.name to absolute * factor + shift
    }

    private fun raw(format: String, b: ByteArray, at: Int): Double = when (format) {
        "int8", "dint8" -> b[at].toDouble()
        "uint16" -> u16(b, at).toDouble()
        "int16", "dint16" -> u16(b, at).toShort().toDouble()
        "uint32" -> u32(b, at).toDouble()
        "int32" -> u32(b, at).toInt().toDouble()
        "float32" -> f32(b, at).toDouble()
        "float64" -> Double.fromBits(u64(b, at))
        else -> u8(b, at).toDouble()
    }

    companion object {
        const val MAGIC = "SBEM0103"
        const val TIME = "TimeISO8601"
        private const val QUARTER_MS = 15 * 60_000L
        private const val LOCAL_MS = 0x00FFFFFFFFFFFFFFL
        private val PREFIXES = listOf("Samples.TimelineSample.Attributes.suunto/sml.", "Samples+TimelineSample.", "Samples.TimelineSample.")
        private val SIZES = mapOf(
            "uint8" to 1, "int8" to 1, "bool" to 1, "enum" to 1, "dint8" to 1, "duint8" to 1,
            "uint16" to 2, "int16" to 2, "dint16" to 2,
            "uint32" to 4, "int32" to 4, "float32" to 4,
            "float64" to 8, "local64" to 8,
            "d0" to 0, "utf8" to -1,
        )
    }
}
