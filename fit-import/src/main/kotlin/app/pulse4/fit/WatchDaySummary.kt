package app.pulse4.fit

import app.pulse4.domain.MetricType
import com.garmin.fit.Mesg
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor

/**
 * Souhrn dne, který hodinky zapisují do souborů monitoringu: zpráva 24 (ve veřejném profilu není), pole 2 jsou bajty
 * `čas u32, druh, údaj, hodnota`. Význam je odvozený ze záznamu z fenixu 7 a porovnaný s Garmin Connect ze stejné
 * chvíle (viz docs/garmin-ble-provenance.md). Protože popis není oficiální, souhrn se použije, jen když v něm
 * celkové kalorie přesně souhlasí se součtem klidových a aktivních; jiný firmware tak nevloží nesmysl.
 */
internal class WatchDaySummary {
    private val byTime = LinkedHashMap<Long, MutableMap<Int, ByteBuffer>>()

    fun add(m: Mesg) {
        val field = m.getField(DATA_FIELD) ?: return
        val bytes = ByteArray(field.numValues) { i -> field.getLongValue(i)?.toByte() ?: 0 }
        if (bytes.size < VALUE_AT + Int.SIZE_BYTES || bytes[KIND_AT].toInt() != DAY_SUMMARY) return
        val data = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        byTime.getOrPut(data.getInt(0).toLong() and U32) { HashMap() }[bytes[ITEM_AT].toInt()] = data
    }

    fun totals(toMs: (Long) -> Long): List<DayTotal> = byTime.flatMap { (time, items) ->
        fun number(item: Int): Long? = items[item]?.getInt(VALUE_AT)?.toLong()?.and(U32)
        val parts = listOf(ACTIVE_CALORIES, RESTING_CALORIES).mapNotNull(::number)
        val calories = number(CALORIES)?.takeIf { it in 1..MAX_CALORIES && parts.size == 2 && it == parts.sum() } ?: return@flatMap emptyList()
        val ascent = items[ASCENT_M]?.getFloat(VALUE_AT)?.toDouble()?.takeIf { it in 0.0..MAX_ASCENT_M }
        listOfNotNull(
            MetricType.CALORIES to calories.toDouble(),
            MetricType.ACTIVE_CALORIES to parts.first().toDouble(),
            number(DISTANCE_CM)?.takeIf { it <= MAX_DISTANCE_CM }?.let { MetricType.DISTANCE to it / CM_PER_M },
            ascent?.let { MetricType.FLOORS to floor(it / FLOOR_M) },
            ascent?.let { MetricType.ASCENT to it },
            number(WEEK_INTENSITY)?.takeIf { it <= MINUTES_PER_WEEK }?.let { MetricType.INTENSITY_MINUTES to it.toDouble() },
        ).map { (type, value) -> DayTotal(type, toMs(time), value) }
    }

    companion object {
        const val MESG = 24
        private const val DATA_FIELD = 2
        private const val KIND_AT = 4
        private const val ITEM_AT = 5
        private const val VALUE_AT = 6
        private const val U32 = 0xFFFF_FFFFL
        private const val DAY_SUMMARY = 3
        private const val DISTANCE_CM = 3
        private const val CALORIES = 4
        private const val ACTIVE_CALORIES = 5
        private const val RESTING_CALORIES = 6
        private const val ASCENT_M = 7
        private const val WEEK_INTENSITY = 11
        private const val MAX_CALORIES = 30_000L
        private const val MAX_DISTANCE_CM = 50_000_000L
        private const val CM_PER_M = 100.0
        private const val MAX_ASCENT_M = 9_000.0
        private const val MINUTES_PER_WEEK = 10_080L

        /** Jedno patro Garminu jsou 3 metry (10 stop). */
        private const val FLOOR_M = 3.048
    }
}
