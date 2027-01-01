package app.pulse4.physio

import java.util.UUID

/** Stav kontaktu senzoru s kůží podle bitů 1–2 příznaků měření. */
enum class SensorContact { NOT_SUPPORTED, NOT_DETECTED, DETECTED }

/**
 * Jedno měření charakteristiky Heart Rate Measurement (0x2A37) standardního
 * Bluetooth Heart Rate profilu. RR intervaly jsou převedené na milisekundy.
 */
data class HeartRateMeasurement(
    val bpm: Int,
    val sensorContact: SensorContact,
    val energyExpendedKj: Int?,
    val rrIntervalsMs: List<Double>,
    /**
     * Kdy zpráva přišla z Bluetooth (monotónní hodiny, ms), nastavené hned v callbacku. Zpracování může za příchodem
     * zaostat (vyrovnávací paměť zpráv, vytížené vlákno) a dávka zpráv zpracovaná najednou by jinak vypadala jako
     * výpadek úderů, kdežto zprávy zahozené z plné paměti by se ztratily bez stopy (F-02). `null` = neznámé
     * (parser, testy); pak platí čas zpracování. Všechny zprávy jednoho záznamu mají čas ze stejných hodin.
     */
    val receivedAtMs: Long? = null,
    /** Kolik úderů před touto zprávou chybí, když to zdroj ví přesně; `null` = odhadne se z času příchodu. */
    val lostBeats: Int? = null,
)

/** UUID z Bluetooth SIG Assigned Numbers (16bitové hodnoty v základním UUID). */
object HeartRateGatt {
    val SERVICE: UUID = sig(0x180D)
    val MEASUREMENT: UUID = sig(0x2A37)
    val BODY_SENSOR_LOCATION: UUID = sig(0x2A38)
    val BATTERY_SERVICE: UUID = sig(0x180F)
    val BATTERY_LEVEL: UUID = sig(0x2A19)
    /** Client Characteristic Configuration Descriptor: zapnutí notifikací. */
    val CCCD: UUID = sig(0x2902)

    private const val SIG_BASE = "0000%04x-0000-1000-8000-00805f9b34fb"

    @Suppress("MagicNumber") // čísla výše jsou přidělená čísla Bluetooth SIG
    fun sig(short: Int): UUID = UUID.fromString(String.format(java.util.Locale.ROOT, SIG_BASE, short))
}

/**
 * Parser Heart Rate Measurement podle specifikace Heart Rate Service 1.0 (Bluetooth SIG):
 * - bit 0: formát tepu (0 = uint8, 1 = uint16),
 * - bity 1–2: stav kontaktu senzoru (bit 2 = podporováno, bit 1 = kontakt detekován),
 * - bit 3: přítomnost Energy Expended (uint16, kJ),
 * - bit 4: přítomnost RR intervalů (uint16, jednotka 1/1024 s), může jich být víc.
 * Všechna vícebajtová pole jsou little-endian.
 */
object HeartRateMeasurementParser {
    private const val FLAG_HR_UINT16 = 0x01
    private const val FLAG_CONTACT_DETECTED = 0x02
    private const val FLAG_CONTACT_SUPPORTED = 0x04
    private const val FLAG_ENERGY = 0x08
    private const val FLAG_RR = 0x10
    private const val RR_UNITS_PER_SECOND = 1024.0
    private const val MS_PER_SECOND = 1000.0
    private const val BYTE_MASK = 0xFF
    private const val BITS_PER_BYTE = 8

    /** Vrací `null` pro zprávu, ve které chybí povinná pole; neúplný poslední RR interval se zahodí. */
    fun parse(bytes: ByteArray): HeartRateMeasurement? {
        val flags = if (bytes.isEmpty()) 0 else u8(bytes, 0)
        val hrSize = if (flags and FLAG_HR_UINT16 != 0) 2 else 1
        val energySize = if (flags and FLAG_ENERGY != 0) 2 else 0
        val rrStart = 1 + hrSize + energySize
        if (bytes.isEmpty() || bytes.size < rrStart) return null
        val bpm = if (hrSize == 2) u16(bytes, 1) else u8(bytes, 1)
        val contact = when {
            flags and FLAG_CONTACT_SUPPORTED == 0 -> SensorContact.NOT_SUPPORTED
            flags and FLAG_CONTACT_DETECTED != 0 -> SensorContact.DETECTED
            else -> SensorContact.NOT_DETECTED
        }
        val energy = if (energySize > 0) u16(bytes, 1 + hrSize) else null
        val rr = ArrayList<Double>()
        if (flags and FLAG_RR != 0) {
            var offset = rrStart
            while (offset + 1 < bytes.size) {
                val raw = u16(bytes, offset)
                offset += 2
                if (raw > 0) rr += raw * MS_PER_SECOND / RR_UNITS_PER_SECOND
            }
        }
        return HeartRateMeasurement(bpm, contact, energy, rr)
    }

    private fun u8(b: ByteArray, i: Int): Int = b[i].toInt() and BYTE_MASK
    private fun u16(b: ByteArray, i: Int): Int = u8(b, i) or (u8(b, i + 1) shl BITS_PER_BYTE)
}
