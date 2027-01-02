package app.pulse4.domain

import kotlinx.serialization.Serializable

@Serializable
enum class Provider {
    GARMIN_PERSONAL,
    GARMIN_EXTENDED,
    HEALTH_CONNECT,
    WITHINGS_API,
    MANUAL,
    /** Garmin hodinky čtené přímo přes vlastní BLE spojení (FIT soubory z hodinek, bez Garmin Connect a cloudu). */
    GARMIN_DIRECT,
    /** Přímé měření ze zařízení se standardním Bluetooth Heart Rate profilem (hrudní pás, hodinky ve vysílání tepu). */
    BLE_HEART_RATE,
    /** Hodinky Withings čtené přímo přes Bluetooth, bez čekání na účet Withings. */
    WITHINGS_DIRECT,
    /** Hodinky Polar čtené přímo přes Bluetooth. */
    POLAR_DIRECT,
    /** Účet Coros. */
    COROS,
    /** Hodinky Suunto čtené přímo přes Bluetooth. */
    SUUNTO_DIRECT,
}

/** Vnitřní jednotky jsou jednotné; převody se dělají při importu a zobrazení. */
@Serializable
enum class MetricType(val unit: String) {
    SLEEP_DURATION("s"),
    SLEEP_SCORE("score"),
    SLEEP_DEEP("s"),
    SLEEP_LIGHT("s"),
    SLEEP_REM("s"),
    SLEEP_AWAKE("s"),
    SLEEP_AWAKE_COUNT("count"),
    SLEEP_NAP("s"),
    BODY_BATTERY("score"),
    HEART_RATE("bpm"),
    RESTING_HEART_RATE("bpm"),
    HRV("ms"),
    /** Ranní krátkodobý test HRV (RMSSD vleže z RR intervalů, typicky 2–5 min). Jiná metodika než noční HRV. */
    HRV_MORNING("ms"),
    /**
     * Zdravotní snímek (dvouminutové měření v klidu, které na hodinkách spouští uživatel). Hodnotou řádku je průměrný tep,
     * ostatní čísla nese `origin`, viz [HealthSnapshots].
     */
    HEALTH_SNAPSHOT("bpm"),
    /** O kolik tepů klesl tep za první minutu po zátěži, měřeno v aplikaci bez aktivity. Průběh nese `origin`. */
    HR_RECOVERY("bpm"),
    /**
     * Dechové cvičení s odezvou srdce. Hodnotou řádku je rozkmit tepu s dechem, tempo a HRV nese `origin`. Do ranního
     * ani nočního HRV se nepočítá: při pomalém dechu je HRV vždy vyšší.
     */
    BREATHING_HRV("bpm"),
    STRESS("score"),
    STEPS("count"),
    /** Celkový výdej od půlnoci (klidový i aktivní), jak ho počítají hodinky. */
    CALORIES("kcal"),
    /** Část [CALORIES] spálená pohybem. */
    ACTIVE_CALORIES("kcal"),
    /** Vzdálenost chůze a běhu od půlnoci. */
    DISTANCE("m"),
    /** Vystoupaná patra od půlnoci. */
    FLOORS("count"),
    /** Nastoupané výškové metry od půlnoci. */
    ASCENT("m"),
    /** Nadmořská výška podle výškoměru hodinek. */
    ALTITUDE("m"),
    /** Minuty intenzity od začátku týdne (pondělí). Hodnota dne je průběžný týdenní součet. */
    INTENSITY_MINUTES("min"),
    RESPIRATION("brpm"),
    SPO2("%"),
    /** Teplota naměřená hodinkami na zápěstí. */
    TEMPERATURE("°C"),
    WEIGHT("kg"),
    BODY_FAT("%"),
    FAT_FREE_MASS("kg"),
    MUSCLE_MASS("kg"),
    BONE_MASS("kg"),
    BODY_WATER("%"),
    VISCERAL_FAT("idx"),
    VASCULAR_AGE("yr"),
    PULSE_WAVE_VELOCITY("m/s"),
    BMR("kcal"),
    METABOLIC_AGE("yr"),
    ECG("ms"),
    ECG_HR("bpm"),
    ECG_QTC("ms"),
    ECG_QRS("ms"),
    ECG_AFIB("class"),
}

@Serializable
enum class EcgAfibClassification(val code: Double) {
    NONE_DETECTED(0.0),
    AFIB(1.0),
    INCONCLUSIVE(2.0),
    UNKNOWN(-1.0);

    companion object {
        fun fromWithingsCode(code: Int?): EcgAfibClassification = when (code) {
            0 -> NONE_DETECTED
            1 -> AFIB
            2 -> INCONCLUSIVE
            else -> UNKNOWN
        }

        /**
         * Uložená hodnota `ECG_AFIB` je kód klasifikace, ne míra: nesmí se porovnávat prahem (`>= 1`), jinak se
         * neprůkazný záznam (2) ukáže jako nález a neznámá klasifikace (-1) jako norma. Cokoli jiného než přesný
         * kód je neznámá klasifikace.
         */
        fun fromValue(value: Double): EcgAfibClassification = when (value) {
            NONE_DETECTED.code -> NONE_DETECTED
            AFIB.code -> AFIB
            INCONCLUSIVE.code -> INCONCLUSIVE
            else -> UNKNOWN
        }
    }
}

@Serializable
enum class Quality { OK, ESTIMATED, SUSPECT }

/**
 * Jedno měření. Čas je UTC, pásmo a místní den se ukládají vedle (spánek přes půlnoc
 * zůstává intervalem a zároveň nese den přiřazený poskytovatelem).
 */
@Serializable
data class MetricObservation(
    val id: String,
    val provider: Provider,
    val accountId: String,
    val externalId: String?,
    val type: MetricType,
    val startUtcMs: Long,
    val endUtcMs: Long? = null,
    val value: Double,
    val zoneId: String,
    val localDate: String? = null,
    val quality: Quality = Quality.OK,
    val sourceVersion: Int = 1,
    val deleted: Boolean = false,
    /** Původ záznamu u zprostředkovaných zdrojů (např. balíček aplikace v Health Connect, ID zařízení Withings). */
    val origin: String? = null,
) {
    init {
        require(value.isFinite()) { tr("Hodnota měření musí být konečné číslo", "The measured value must be a finite number") }
        endUtcMs?.let { require(it >= startUtcMs) { tr("Konec před začátkem", "The end is before the start") } }
    }
}

/** Stav hodnoty na kartě: „není sdíleno“, „zařízení neměří“, „zatím nesynchronizováno“ a skutečná nula jsou různé stavy. */
sealed interface Reading<out T> {
    data class Value<T>(val value: T, val measuredAtUtcMs: Long, val fetchedAtUtcMs: Long) : Reading<T>
    data object NotShared : Reading<Nothing>
    data object DeviceDoesNotMeasure : Reading<Nothing>
    data object NotSyncedYet : Reading<Nothing>
}
