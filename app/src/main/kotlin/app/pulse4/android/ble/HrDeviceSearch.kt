package app.pulse4.android.ble

/** Odkud o zařízení víme. Pořadí je zároveň pořadí v seznamu (nejpravděpodobnější nahoře). */
enum class HrCandidateSource {
    /** Vysílá v okolí a v reklamě ohlašuje službu Heart Rate (0x180D). */
    ADVERTISES_HR,
    /** Už je k telefonu připojené (typicky hodinky přes Garmin Connect); takové zařízení často přestane vysílat reklamu. */
    CONNECTED,
    /** Spárované v nastavení Bluetooth telefonu. */
    BONDED,
    /** Vysílá v okolí, ale službu Heart Rate v reklamě neohlašuje (jen při hledání všech zařízení). */
    OTHER_NEARBY,
}

/** Jedno zařízení v seznamu výběru pásu nebo hodinek. */
data class HrCandidate(
    val address: String,
    val name: String?,
    val source: HrCandidateSource,
    val rssi: Int? = null,
)

/** Stav hledání pro nápovědu, když se nic nenajde. */
data class HrSearchState(
    val bluetoothOn: Boolean,
    val finished: Boolean,
    val anyDevice: Boolean,
    val found: Int,
    val sdkInt: Int,
)

/**
 * Čistá logika výběru zařízení (bez Androidu, kvůli testům): slučování výsledků hledání se zařízeními, která už telefon
 * zná, a rady, co zkusit, když seznam zůstane prázdný.
 */
object HrDeviceSearch {
    private const val ANDROID_12 = 31

    /**
     * Sloučí kandidáty podle adresy. Silnější zdroj (nižší pořadí) vyhrává, název a síla signálu se doplní z ostatních.
     * Bezejmenná zařízení bez služby Heart Rate se vynechají, nedají se rozpoznat a zahltila by seznam.
     */
    fun merge(candidates: List<HrCandidate>): List<HrCandidate> =
        candidates.groupBy { it.address.uppercase() }.values
            .map { same ->
                val best = same.minBy { it.source.ordinal }
                best.copy(
                    name = best.name ?: same.firstNotNullOfOrNull { it.name?.takeIf(String::isNotBlank) },
                    rssi = same.mapNotNull { it.rssi }.maxOrNull(),
                )
            }
            .filter { it.source != HrCandidateSource.OTHER_NEARBY || !it.name.isNullOrBlank() }
            .sortedWith(compareBy<HrCandidate> { it.source.ordinal }.thenByDescending { it.rssi ?: Int.MIN_VALUE }.thenBy { it.name ?: it.address })

    fun sourceLabel(source: HrCandidateSource): String = when (source) {
        HrCandidateSource.ADVERTISES_HR -> "Vysílá tep"
        HrCandidateSource.CONNECTED -> "Připojené k telefonu, službu tepu ověřím při připojení"
        HrCandidateSource.BONDED -> "Spárované v telefonu, musí být zapnuté a v dosahu"
        HrCandidateSource.OTHER_NEARBY -> "V okolí, tep neohlašuje"
    }

    /** Rady, co zkusit, seřazené od nejčastější příčiny. Prázdné, dokud hledání běží a nic nebrání. */
    fun tips(s: HrSearchState): List<String> = buildList {
        if (!s.bluetoothOn) {
            add("Zapněte Bluetooth.")
            return@buildList
        }
        if (!s.finished || s.found > 0) return@buildList
        add("Hrudní pás se probudí, až když má kontakt s kůží: navlhčete elektrody a nasaďte ho.")
        add(
            "Hodinky Garmin: na hodinkách spusťte „Vysílat tep“ (dlouze podržte tlačítko a v ovládání najděte vysílání tepu). " +
                "Vysílá jen po dobu, kdy je tato obrazovka na hodinkách otevřená.",
        )
        add("Zařízení může vysílat jen do jedné aplikace nebo hodinek naráz. Ukončete Polar Beat, Zwift, Strava a jiné aplikace, které ho můžou držet.")
        if (!s.anyDevice) add("Zapněte „Hledat všechna BLE zařízení“, některé hodinky službu tepu v okolí neohlašují.")
        if (s.sdkInt < ANDROID_12) add("Na Androidu 11 a starším musí být pro hledání Bluetooth zapnutá poloha v rychlém nastavení.")
        add("Galaxy Watch ani Apple Watch standardní tep přes Bluetooth nevysílají, ty tu použít nejde.")
    }
}
