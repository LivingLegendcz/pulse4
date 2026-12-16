package app.pulse4.garmin

import app.pulse4.domain.ImportKey
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.provider.SyncArea

/**
 * Které metriky Garmin Personal mají právě jednu hodnotu za kalendářní den (nebo noc) a jak se jim tvoří ID.
 *
 * Takový řádek se klíčuje jen dvojicí `(metrika, calendarDate)`. Identifikátor ani časy z odpovědi do klíče nepatří:
 * Garmin noc po dopočítání nebo po ruční úpravě času usnutí vrací s jiným začátkem (a jeho `id` spánku je roven
 * začátku), takže klíč odvozený z `id` nebo z časů by téže noci založil druhý řádek a spánek by se zobrazil dvakrát.
 * Stejné pravidlo sdílí ukládání v aplikaci (nahrazení řádků se starým klíčem) – jediný zdroj pravdy je tady.
 */
object GarminDayKeys {
    /** Noční souhrny: jedna hodnota za noc, den určuje `calendarDate` (den probuzení). */
    val NIGHT_METRICS: Set<MetricType> = setOf(
        MetricType.SLEEP_DURATION,
        MetricType.SLEEP_SCORE,
        MetricType.SLEEP_DEEP,
        MetricType.SLEEP_LIGHT,
        MetricType.SLEEP_REM,
        MetricType.SLEEP_AWAKE,
        MetricType.SLEEP_AWAKE_COUNT,
        MetricType.SLEEP_NAP,
        // Průměrná dechová frekvence ve spánku (pole nočního souhrnu) a noční průměr HRV.
        MetricType.RESPIRATION,
        MetricType.HRV,
    )

    /** Denní souhrny: jedna hodnota za kalendářní den. */
    val DAY_METRICS: Set<MetricType> = setOf(
        MetricType.BODY_BATTERY,
        MetricType.RESTING_HEART_RATE,
        MetricType.STEPS,
        MetricType.STRESS,
    )

    val ALL: Set<MetricType> = NIGHT_METRICS + DAY_METRICS

    /** Všechno z oblasti spánku je noční souhrn, i kdyby do ní přibyla další metrika. */
    fun isDayKeyed(spec: EndpointSpec): Boolean = spec.area == SyncArea.SLEEP || spec.metric in ALL

    /** Kanonické ID denního (nočního) řádku. */
    fun id(accountId: String, metric: MetricType, localDate: String): String =
        ImportKey.of(Provider.GARMIN_PERSONAL, accountId, null, listOf(metric.name, localDate))
}
