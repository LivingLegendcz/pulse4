@file:Suppress("MagicNumber") // typy souborů jsou dané FIT profilem a protokolem

package app.pulse4.garmin.ble

import app.pulse4.domain.tr

/**
 * Položka adresáře souborů v hodinkách (soubor s indexem 0). 16 B na položku:
 * `index u16 | datový typ u8 | podtyp u8 | číslo souboru u16 | specifické příznaky u8 | příznaky u8 | velikost u32 | datum u32`.
 */
data class DirectoryEntry(
    val fileIndex: Int,
    val dataType: Int,
    val subType: Int,
    val fileNumber: Int,
    val specificFlags: Int,
    val fileFlags: Int,
    val fileSize: Long,
    val garminDate: Long,
) {
    val isFit: Boolean get() = dataType == FitFileTypes.FIT_DATA_TYPE
    val dateEpochMs: Long? get() = garminDate.takeIf { it in 1..0xFFFF_FFFEL }?.let(GarminTime::toEpochMs)
    val kind: FitFileTypes.Kind get() = FitFileTypes.kindOf(this)

    /** Stabilní klíč souboru pro evidenci stažených: index se v hodinkách po smazání může znovu použít, datum a velikost ne. */
    val ledgerKey: String get() = "$dataType/$subType/$fileNumber/$garminDate/$fileSize"

    fun encode(): ByteArray = LeWriter().u16(fileIndex).u8(dataType).u8(subType).u16(fileNumber).u8(specificFlags)
        .u8(fileFlags).u32(fileSize).u32(garminDate).toByteArray()

    companion object {
        const val SIZE = 16

        fun parseAll(bytes: ByteArray): List<DirectoryEntry> {
            if (bytes.size % SIZE != 0) throw GarminProtocolException(tr(
                "Adresář nemá délku násobku $SIZE B (${bytes.size} B)",
                "The directory length is not a multiple of $SIZE B (${bytes.size} B)",
            ))
            val r = LeReader(bytes)
            return List(bytes.size / SIZE) {
                DirectoryEntry(r.u16(), r.u8(), r.u8(), r.u16(), r.u8(), r.u8(), r.u32(), r.u32())
            }
        }

        fun encodeAll(entries: List<DirectoryEntry>): ByteArray = entries.fold(LeWriter()) { w, e -> w.bytes(e.encode()) }.toByteArray()
    }
}

/**
 * Druhy souborů. Podtypy 1–40 odpovídají veřejnému výčtu `File` z FIT SDK; vyšší jsou výrobcem specifické
 * a jejich význam je hypotéza do ověření záznamem z hodinek. Synchronizace proto nezávisí na číslech podtypů:
 * stahuje všechny FIT soubory kromě zjevně nezajímavých a obsah rozpozná až parser podle zpráv uvnitř.
 */
object FitFileTypes {
    const val FIT_DATA_TYPE = 128

    enum class Kind { ACTIVITY, MONITORING, SLEEP, HRV_STATUS, METRICS, CONFIG, OTHER }

    private val known = mapOf(
        1 to Kind.CONFIG, // device
        2 to Kind.CONFIG, // settings
        3 to Kind.CONFIG, // sport
        4 to Kind.ACTIVITY,
        5 to Kind.CONFIG, // workout
        6 to Kind.CONFIG, // course
        7 to Kind.CONFIG, // schedules
        9 to Kind.METRICS, // weight
        10 to Kind.CONFIG, // totals
        11 to Kind.CONFIG, // goals
        14 to Kind.METRICS, // blood pressure
        15 to Kind.MONITORING, // monitoring_a
        20 to Kind.ACTIVITY, // activity_summary
        28 to Kind.MONITORING, // monitoring_daily
        32 to Kind.MONITORING, // monitoring_b
        34 to Kind.CONFIG, // segment
        35 to Kind.CONFIG, // segment_list
        40 to Kind.CONFIG, // exd_configuration
        // Výrobcem specifické (hypotéza):
        41 to Kind.METRICS,
        44 to Kind.METRICS,
        49 to Kind.SLEEP,
        68 to Kind.HRV_STATUS,
    )

    fun kindOf(e: DirectoryEntry): Kind = if (!e.isFit) Kind.OTHER else kindOfType(e.subType)

    /** Druh podle čísla typu souboru (`file_id.type`, v adresáři hodinek `subType`). */
    fun kindOfType(type: Int): Kind = known[type] ?: Kind.OTHER
}
