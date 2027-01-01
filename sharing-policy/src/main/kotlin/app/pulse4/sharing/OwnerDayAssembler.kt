package app.pulse4.sharing

import app.pulse4.domain.DailySources
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.SleepWindows
import app.pulse4.domain.TrendSelector
import app.pulse4.domain.WatchWindows
import app.pulse4.domain.Weighings
import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Z pozorování jednoho místního dne sestaví hodnoty polí. Pole bez dat se vynechá, nikdy se nenahradí nulou. */
object OwnerDayAssembler {
    /**
     * Váha a tělesný tuk jdou přes stejný výběr jako trend: jedno měření na shluk duplicit napříč zdroji a bez nejednoznačných
     * (podezřelých) měření. [weightPreference] je priorita zdrojů, výchozí je stejná jako u vlastníkova trendu.
     * Volající předává řádky už omezené na vlastníkův pohled (aktivní profil, ochranný váhový filtr, vyřazená a
     * nerozhodnutá vážení – viz `Weighings`), takže se sdílí totéž, co vlastník vidí ve svých grafech.
     */
    fun assemble(
        date: LocalDate,
        observations: List<MetricObservation>,
        weightPreference: List<Provider> = Weighings.DEFAULT_PREFERENCE,
    ): OwnerDay {
        val live = observations.filter { !it.deleted && it.localDate == date.toString() }
        val body = setOf(MetricType.WEIGHT, MetricType.BODY_FAT)
        val day = live.filter { it.type !in body } +
            body.flatMap { t -> TrendSelector.points(live.filter { it.type == t }, weightPreference) }
        fun of(t: MetricType) = day.filter { it.type == t }.sortedBy { it.startUtcMs }
        fun tsOf(o: MetricObservation): Long = o.endUtcMs ?: o.startUtcMs
        val values = LinkedHashMap<Field, JsonElement>()
        val fieldTimestamps = LinkedHashMap<Field, Long>()

        // Zdroj hodnoty dne vybírá stejné pravidlo jako vlastníkův souhrn ([DailySources], E-V03): když den hlásí víc
        // zdrojů, sečte se spánek jen toho prvního a denní souhrny (skóre spánku, klidový tep) se berou jen z něj.
        // Překrývající se okna téhož zdroje jsou tatáž noc uložená dvakrát: do součtu jde jen jedno z nich.
        val sleepDur = SleepWindows.distinctNights(DailySources.ofPreferredProvider(of(MetricType.SLEEP_DURATION)))
        if (sleepDur.isNotEmpty()) {
            values[Field.SLEEP_DURATION] = JsonPrimitive(sleepDur.sumOf { it.value })
            fieldTimestamps[Field.SLEEP_DURATION] = sleepDur.maxOf(::tsOf)
        }
        DailySources.summaryOf(of(MetricType.SLEEP_SCORE))?.let {
            values[Field.SLEEP_SCORE] = JsonPrimitive(it.value)
            fieldTimestamps[Field.SLEEP_SCORE] = tsOf(it)
        }

        val bb = of(MetricType.BODY_BATTERY)
        if (bb.isNotEmpty()) {
            val bbMaxTs = bb.maxOf(::tsOf)
            // Denní hodnotou Body Battery je denní maximum, stejně jako ve vlastníkových grafech: z Garmin Connect
            // přichází jeden řádek s maximem dne, přímo z hodinek řada úseků. Poslední vzorek dne by u obou zdrojů
            // znamenal něco jiného. Název pole zůstává kvůli starším verzím příjemců.
            val peak = bb.maxBy { it.value }
            if (WatchWindows.coverDayPeak(bb)) {
                values[Field.BB_LAST] = JsonPrimitive(peak.value)
                fieldTimestamps[Field.BB_LAST] = tsOf(peak)
            }
            values[Field.BB_MIN_MAX] = buildJsonObject { put("min", bb.minOf { it.value }); put("max", bb.maxOf { it.value }) }
            fieldTimestamps[Field.BB_MIN_MAX] = bbMaxTs
            values[Field.BB_SERIES] = series(bb)
            fieldTimestamps[Field.BB_SERIES] = bbMaxTs
        }
        DailySources.summaryOf(of(MetricType.RESTING_HEART_RATE))?.let {
            values[Field.HR_DAILY] = JsonPrimitive(it.value)
            fieldTimestamps[Field.HR_DAILY] = tsOf(it)
        }
        val hrSeries = of(MetricType.HEART_RATE)
        if (hrSeries.isNotEmpty()) {
            values[Field.HR_SERIES] = series(hrSeries)
            fieldTimestamps[Field.HR_SERIES] = hrSeries.maxOf(::tsOf)
        }
        val hrv = of(MetricType.HRV)
        if (hrv.isNotEmpty()) {
            val hrvMaxTs = hrv.maxOf(::tsOf)
            values[Field.HRV_DAILY] = JsonPrimitive(hrv.sumOf { it.value } / hrv.size)
            fieldTimestamps[Field.HRV_DAILY] = hrvMaxTs
            values[Field.HRV_SERIES] = series(hrv)
            fieldTimestamps[Field.HRV_SERIES] = hrvMaxTs
        }
        of(MetricType.WEIGHT).lastOrNull()?.let {
            values[Field.WEIGHT] = JsonPrimitive(it.value)
            fieldTimestamps[Field.WEIGHT] = tsOf(it)
        }
        of(MetricType.BODY_FAT).lastOrNull()?.let {
            values[Field.BODY_FAT] = JsonPrimitive(it.value)
            fieldTimestamps[Field.BODY_FAT] = tsOf(it)
        }
        DailySources.ofPreferredProvider(of(MetricType.STEPS)).putSum(Field.STEPS_DAILY, values, fieldTimestamps)

        return OwnerDay(date, values, day.maxOfOrNull(::tsOf), fieldTimestamps)
    }

    private fun List<MetricObservation>.putSum(field: Field, values: MutableMap<Field, JsonElement>, times: MutableMap<Field, Long>) {
        if (isEmpty()) return
        values[field] = JsonPrimitive(sumOf { it.value })
        times[field] = maxOf { it.endUtcMs ?: it.startUtcMs }
    }

    /** Sestaví den jen z pozorování povolených zdrojovým filtrem grantu (`ShareGrant.sources`). */
    fun assembleForGrant(
        date: LocalDate,
        observations: List<MetricObservation>,
        grant: ShareGrant,
        weightPreference: List<Provider> = Weighings.DEFAULT_PREFERENCE,
    ): OwnerDay = assemble(date, observations.filter { grant.allowsProvider(it.provider) }, weightPreference)

    private fun series(o: List<MetricObservation>) = JsonArray(o.map { JsonArray(listOf(JsonPrimitive(it.startUtcMs), JsonPrimitive(it.value))) })
}
