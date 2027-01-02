package app.pulse4.domain

/**
 * Ze kterého zdroje se bere denní hodnota, když ji za den hlásí víc zařízení (E-V03). Jedno pravidlo pro vlastníkův
 * souhrn dne (`Aggregation` v ui-logic) i pro den sdílený s příjemci (`OwnerDayAssembler`): dřív sdílený den bral
 * klidový tep a skóre spánku jako „poslední vzorek napříč zdroji“, takže příjemce viděl jiné číslo než vlastník.
 */
object DailySources {
    /**
     * Pořadí zdrojů. Přímo z hodinek až za cloudem Garminu: při souběhu obou cest (např. přechodné období) se kroky
     * a spánek nesčítají dvakrát a denní souhrn nepřeskakuje mezi zdroji.
     */
    val PROVIDER_ORDER: List<Provider> = listOf(
        Provider.GARMIN_PERSONAL,
        Provider.GARMIN_EXTENDED,
        Provider.GARMIN_DIRECT,
        Provider.WITHINGS_API,
        Provider.WITHINGS_DIRECT,
        Provider.COROS,
        Provider.POLAR_DIRECT,
        Provider.SUUNTO_DIRECT,
        Provider.HEALTH_CONNECT,
        Provider.MANUAL,
    )

    /**
     * Denní souhrny, které každé zařízení počítá po svém (klidový tep dne u Garminu × minimum tepu jednoho spánku
     * u Withings, fáze a skóre spánku). Hodnotou dne je poslední vzorek jediného zdroje podle [PROVIDER_ORDER].
     */
    val SUMMARY_TYPES: Set<MetricType> = setOf(
        MetricType.RESTING_HEART_RATE,
        MetricType.BODY_BATTERY,
        MetricType.HRV_MORNING,
        MetricType.HR_RECOVERY,
        MetricType.SLEEP_SCORE,
        MetricType.SLEEP_DEEP,
        MetricType.SLEEP_LIGHT,
        MetricType.SLEEP_REM,
        MetricType.SLEEP_AWAKE,
        MetricType.SLEEP_AWAKE_COUNT,
        MetricType.SLEEP_NAP,
    )

    /** Vzorky jediného zdroje podle [PROVIDER_ORDER] v původním pořadí; při jednom zdroji beze změny. */
    fun ofPreferredProvider(samples: List<MetricObservation>): List<MetricObservation> {
        val byProvider = samples.groupBy { it.provider }
        if (byProvider.size <= 1) return samples
        val chosen = PROVIDER_ORDER.firstOrNull { it in byProvider } ?: samples.first().provider
        return byProvider[chosen].orEmpty()
    }

    /**
     * Bez oken přímo z hodinek, když tentýž den hlásí i účet Garmin: jde o stejné hodinky a denní průměr z účtu by se
     * jinak rozmělnil desítkami oken, která nemusí pokrývat celý den.
     */
    fun withoutRepeatedWatch(samples: List<MetricObservation>): List<MetricObservation> =
        if (samples.any { it.provider == Provider.GARMIN_PERSONAL || it.provider == Provider.GARMIN_EXTENDED }) {
            samples.filterNot(WatchWindows::isWindow)
        } else {
            samples
        }

    /** Hodnota denního souhrnu: poslední vzorek (podle začátku) preferovaného zdroje, `null` bez vzorků. */
    fun summaryOf(samples: List<MetricObservation>): MetricObservation? =
        ofPreferredProvider(samples.sortedBy { it.startUtcMs }).lastOrNull()
}
