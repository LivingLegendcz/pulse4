package app.pulse4.android.ble

import app.pulse4.domain.tr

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

    /** Volba, která v seznamu ukáže i zařízení neohlašující tep. */
    fun allDevicesLabel(): String = tr("Hledat všechna Bluetooth zařízení", "Search all Bluetooth devices")

    fun sourceLabel(source: HrCandidateSource): String = when (source) {
        HrCandidateSource.ADVERTISES_HR -> tr("Vysílá tep", "Broadcasting heart rate")
        HrCandidateSource.CONNECTED -> tr(
            "Připojené k telefonu, službu tepu ověřím při připojení",
            "Connected to the phone, heart rate service will be checked when connecting",
        )
        HrCandidateSource.BONDED -> tr("Spárované v telefonu, musí být zapnuté a v dosahu", "Paired with the phone, must be on and in range")
        HrCandidateSource.OTHER_NEARBY -> tr("V okolí, tep neohlašuje", "Nearby, does not announce heart rate")
    }

    /** Rady, co zkusit, seřazené od nejčastější příčiny. Prázdné, dokud hledání běží a nic nebrání. */
    fun tips(s: HrSearchState): List<String> = buildList {
        if (!s.bluetoothOn) {
            add(tr("Zapněte Bluetooth.", "Turn on Bluetooth."))
            return@buildList
        }
        if (!s.finished || s.found > 0) return@buildList
        add(tr(
            "Hrudní pás se probudí, až když má kontakt s kůží: navlhčete elektrody a nasaďte ho.",
            "A chest strap wakes up only when it touches skin: moisten the electrodes and put it on.",
        ))
        add(
            tr(
                "Hodinky Garmin: na hodinkách spusťte „Vysílat tep“ (dlouze podržte tlačítko a v ovládání najděte vysílání tepu).\n\n",
                "Garmin watch: start “Broadcast Heart Rate” on the watch (hold the button and find heart rate broadcasting in the controls).\n\n",
            ) +
                tr("Vysílá jen po dobu, kdy je tato obrazovka na hodinkách otevřená.", "It broadcasts only while that screen is open on the watch."),
        )
        add(tr(
            "Zařízení může vysílat jen do jedné aplikace nebo hodinek naráz. Ukončete jiné sportovní aplikace, které ho můžou držet.",
            "The device may broadcast to only one app or watch at a time. Close other sports apps that may be holding it.",
        ))
        if (!s.anyDevice) add(tr(
            "Zapněte „${allDevicesLabel()}“, některé hodinky službu tepu v okolí neohlašují.",
            "Turn on “${allDevicesLabel()}”, some watches do not announce the heart rate service nearby.",
        ))
        if (s.sdkInt < ANDROID_12) add(tr(
            "Na Androidu 11 a starším musí být pro hledání Bluetooth zapnutá poloha v rychlém nastavení.",
            "On Android 11 and older, location must be on in quick settings for a Bluetooth search.",
        ))
        add(tr(
            "Galaxy Watch ani Apple Watch standardní tep přes Bluetooth nevysílají, ty tu použít nejde.",
            "Neither Galaxy Watch nor Apple Watch broadcasts standard heart rate over Bluetooth, so they cannot be used here.",
        ))
    }
}
