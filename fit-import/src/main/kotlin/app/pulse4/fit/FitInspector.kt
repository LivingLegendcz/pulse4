@file:Suppress("MagicNumber") // čísla polí FIT profilu

package app.pulse4.fit

import app.pulse4.domain.tr
import com.garmin.fit.Decode
import com.garmin.fit.FileIdMesg
import com.garmin.fit.FitRuntimeException
import com.garmin.fit.Mesg
import com.garmin.fit.MesgListener
import com.garmin.fit.MesgNum
import java.io.ByteArrayInputStream

/** Souhrn nezdokumentovaného pole v jednom typu FIT zprávy (pro ověřování polí na reálných hodinkách). */
data class UnknownFieldStat(
    val fieldNum: Int,
    val count: Int,
    val minValue: Long?,
    val maxValue: Long?,
)

/** Souhrn jednoho typu FIT zprávy (`MesgNum`) v souboru. */
data class FitMesgSummary(
    val mesgNum: Int,
    val name: String,
    val count: Int,
    val unknownFields: List<UnknownFieldStat>,
)

data class FitInspectionReport(
    val fileInfo: FitFileInfo?,
    val totalMessages: Int,
    val messages: List<FitMesgSummary>,
) {
    fun format(): String = buildString {
        val fi = fileInfo
        appendLine(
            "FIT type=${fi?.type} mfg=${fi?.manufacturer} product=${fi?.product} " +
                "serial=${fi?.serialNumber} msgs=$totalMessages",
        )
        for (m in messages) {
            append("  mesg ${m.mesgNum} (${m.name}): ${m.count}x")
            if (m.unknownFields.isNotEmpty()) {
                val uf = m.unknownFields.joinToString(", ") { f ->
                    val range = if (f.minValue != null && f.maxValue != null) " [${f.minValue}..${f.maxValue}]" else ""
                    "f${f.fieldNum}:${f.count}x$range"
                }
                append(" | unknown: $uf")
            }
            appendLine()
        }
    }
}

/**
 * Čistý inspektor FIT souborů pro diagnostiku: vypíše typy zpráv a nezdokumentovaná čísla polí
 * (např. Body Battery, stres, Garmin monitoring/HRV) na konkrétním firmwaru hodinek (Fenix 7, FR 955, Venu 2S).
 */
object FitInspector {
    private const val MAX_MESSAGES = 500_000

    private class FieldAcc(var count: Int = 0, var min: Long? = null, var max: Long? = null) {
        fun record(v: Long?) {
            count++
            if (v != null) {
                min = min?.let { minOf(it, v) } ?: v
                max = max?.let { maxOf(it, v) } ?: v
            }
        }
    }

    private class MesgAcc(val num: Int, val name: String) {
        var count = 0
        val unknown = sortedMapOf<Int, FieldAcc>()
    }

    private class LimitHit : RuntimeException()

    /**
     * Všechny zprávy souboru, jedna na řádek: jméno a hodnoty polí tak, jak je hodinky poslaly. Neznámé pole je `fN`.
     * Časy (`uint32` ve FIT sekundách) převádí [time]. Poškozený nebo příliš dlouhý soubor skončí poznámkou na konci.
     */
    @Suppress("TooGenericExceptionCaught") // nedůvěryhodný vstup: chyba dekodéru je poznámka, ne pád
    fun dump(bytes: ByteArray, maxMessages: Int, time: (Long) -> String): List<String> {
        val out = ArrayList<String>()
        try {
            Decode().read(
                ByteArrayInputStream(bytes),
                MesgListener { m: Mesg ->
                    if (out.size >= maxMessages) throw LimitHit()
                    val name = m.name?.takeIf { it.isNotBlank() && it != UNKNOWN } ?: tr("zpráva ${m.num}", "message ${m.num}")
                    out += m.fields.joinToString(prefix = "$name: ") { f ->
                        val label = f.name?.takeIf { it.isNotBlank() && it != UNKNOWN } ?: "f${f.num}"
                        val values = (0 until f.numValues).map { i ->
                            val raw = f.getLongValue(i)
                            if (raw != null && raw in TIME_RANGE && TIME_NAMES.any(label::endsWith)) {
                                time((raw + com.garmin.fit.DateTime.OFFSET / 1000L) * 1000L)
                            } else {
                                f.getValue(i)?.toString() ?: "—"
                            }
                        }
                        "$label=${values.joinToString("|")}"
                    }
                },
            )
        } catch (_: LimitHit) {
            out += tr("… výpis zkrácen na $maxMessages zpráv", "… list shortened to $maxMessages messages")
        } catch (e: RuntimeException) {
            out += tr("… zbytek souboru nejde přečíst (${e.javaClass.simpleName})", "… the rest of the file cannot be read (${e.javaClass.simpleName})")
        }
        return out
    }

    private const val UNKNOWN = "unknown"
    /** FIT sekundy let 2021 až 2053; menší čísla ve stejných polích časem nejsou. */
    private val TIME_RANGE = 1_000_000_000L..2_000_000_000L
    private val TIME_NAMES = listOf("timestamp", "_time", "time_created")

    @Suppress("ReturnCount", "TooGenericExceptionCaught")
    fun inspect(bytes: ByteArray): FitInspectionReport? {
        if (bytes.isEmpty() || bytes.size > FitImporter.MAX_BYTES) return null
        return try {
            if (!Decode().isFileFit(ByteArrayInputStream(bytes))) return null
            var info: FitFileInfo? = null
            var total = 0
            val byNum = sortedMapOf<Int, MesgAcc>()
            Decode().read(
                ByteArrayInputStream(bytes),
                MesgListener { m: Mesg ->
                    if (++total > MAX_MESSAGES) throw LimitHit()
                    if (m.num == MesgNum.FILE_ID) {
                        val f = FileIdMesg(m)
                        info = FitFileInfo(f.type?.value?.toInt(), f.manufacturer, f.product, f.serialNumber, f.timeCreated?.date?.time)
                    }
                    val acc = byNum.getOrPut(m.num) { MesgAcc(m.num, m.name?.takeIf { it.isNotBlank() } ?: "unknown") }
                    acc.count++
                    for (field in m.fields) {
                        val isUnknown = field.name.isNullOrBlank() || field.name == "unknown"
                        if (isUnknown) {
                            acc.unknown.getOrPut(field.num) { FieldAcc() }.record((field.value as? Number)?.toLong())
                        }
                    }
                },
            )
            FitInspectionReport(
                fileInfo = info,
                totalMessages = total,
                messages = byNum.values.map { a ->
                    FitMesgSummary(
                        mesgNum = a.num,
                        name = a.name,
                        count = a.count,
                        unknownFields = a.unknown.entries.map { (k, v) -> UnknownFieldStat(k, v.count, v.min, v.max) },
                    )
                },
            )
        } catch (_: LimitHit) {
            null
        } catch (_: FitRuntimeException) {
            null
        } catch (_: RuntimeException) {
            null
        }
    }
}
