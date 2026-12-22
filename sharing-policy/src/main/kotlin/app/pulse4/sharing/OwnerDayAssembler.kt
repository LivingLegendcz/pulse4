package app.pulse4.sharing

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.SleepWindows
import app.pulse4.domain.TrendSelector
import app.pulse4.domain.Weighings
import java.time.LocalDate
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Z pozorování jednoho místního dne sestaví hodnoty polí. Pole bez dat se vynechá, nikdy se nenahradí nulou. */
object OwnerDayAssembler {
    /** Pořadí zdrojů spánku: když den hlásí víc zdrojů, sečte se jen ten první z tohoto seznamu. */
    private val SLEEP_PROVIDER_ORDER = listOf(
        Provider.GARMIN_PERSONAL,
        Provider.GARMIN_EXTENDED, Provider.GARMIN_DIRECT,
        Provider.WITHINGS_API,
        Provider.HEALTH_CONNECT,
        Provider.MANUAL,
    )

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

        // Překrývající se okna téhož zdroje jsou tatáž noc uložená dvakrát: do součtu jde jen jedno z nich.
        val sleepDur = SleepWindows.distinctNights(selectPreferredProvider(of(MetricType.SLEEP_DURATION), SLEEP_PROVIDER_ORDER))
        if (sleepDur.isNotEmpty()) {
            values[Field.SLEEP_DURATION] = JsonPrimitive(sleepDur.sumOf { it.value })
            fieldTimestamps[Field.SLEEP_DURATION] = sleepDur.maxOf(::tsOf)
        }
        of(MetricType.SLEEP_SCORE).lastOrNull()?.let {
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
            values[Field.BB_LAST] = JsonPrimitive(peak.value)
            fieldTimestamps[Field.BB_LAST] = tsOf(peak)
            values[Field.BB_MIN_MAX] = buildJsonObject { put("min", bb.minOf { it.value }); put("max", bb.maxOf { it.value }) }
            fieldTimestamps[Field.BB_MIN_MAX] = bbMaxTs
            values[Field.BB_SERIES] = series(bb)
            fieldTimestamps[Field.BB_SERIES] = bbMaxTs
        }
        of(MetricType.RESTING_HEART_RATE).lastOrNull()?.let {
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

        return OwnerDay(date, values, day.maxOfOrNull(::tsOf), fieldTimestamps)
    }

    private fun selectPreferredProvider(
        samples: List<MetricObservation>,
        preference: List<Provider>,
    ): List<MetricObservation> {
        if (samples.isEmpty()) return emptyList()
        val byProvider = samples.groupBy { it.provider }
        if (byProvider.size <= 1) return samples
        val chosen = preference.firstOrNull { it in byProvider } ?: samples.first().provider
        return byProvider[chosen].orEmpty()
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
