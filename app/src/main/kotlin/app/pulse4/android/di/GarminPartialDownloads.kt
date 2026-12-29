package app.pulse4.android.di

import app.pulse4.domain.runCatchingLogged
import app.pulse4.domain.tr
import app.pulse4.garmin.ble.PartialDownload
import app.pulse4.garmin.ble.PartialDownloadStore
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File

/**
 * Rozpracovaná stažení z hodinek (ověřený začátek souboru a jeho CRC), zapečetěná stejně jako ostatní data z hodinek
 * ([seal] / [open] = `SealedFiles`). Po přerušení (konec okna workeru, ztráta spojení) další synchronizace pokračuje
 * od posledního potvrzeného místa. Složka patří ke zdravotním datům a maže se s nimi ([DataErasure.healthDataDirs]).
 *
 * Jméno souboru je klíč souboru z hodinek v šestnáctkovém zápisu, takže [keys] nemusí nic rozšifrovat.
 */
internal class GarminPartialDownloads(
    private val dir: File,
    private val seal: (ByteArray) -> ByteArray,
    private val open: (ByteArray) -> ByteArray,
) : PartialDownloadStore {

    override fun keys(): Set<String> =
        dir.list().orEmpty().filter { it.endsWith(SUFFIX) }.mapNotNull { decodeName(it.removeSuffix(SUFFIX)) }.toSet()

    override fun load(key: String): PartialDownload? {
        val f = fileFor(key)
        if (!f.exists()) return null
        // Nečitelný záznam (jiný klíč souborů po obnově, poškozený zápis) = stažení od začátku.
        return runCatchingLogged(TAG, "read partial download") { decode(open(f.readBytes())) }.getOrNull()
            ?: null.also { f.delete() }
    }

    override fun save(key: String, partial: PartialDownload) {
        runCatchingLogged(TAG, "save partial download") {
            dir.mkdirs()
            val tmp = File(dir, encodeName(key) + ".tmp")
            tmp.writeBytes(seal(encode(partial)))
            check(tmp.renameTo(fileFor(key))) { tr("Uložení rozpracovaného stažení selhalo", "Saving the unfinished download failed") }
        }
    }

    override fun clear(key: String) {
        fileFor(key).delete()
    }

    private fun fileFor(key: String) = File(dir, encodeName(key) + SUFFIX)

    internal companion object {
        const val DIR_NAME = "partial"
        private const val TAG = "GarminPartial"
        private const val SUFFIX = ".part.enc"
        // Verze 2 přidala počet pokusů o pokračování bez nových dat; starší záznam se zahodí (stažení od začátku).
        private const val FORMAT_VERSION = 2

        fun encodeName(key: String): String = key.toByteArray(Charsets.UTF_8).joinToString("") { "%02x".format(it) }

        fun decodeName(name: String): String? {
            if (name.isEmpty() || name.length % 2 != 0 || name.any { Character.digit(it, HEX_RADIX) < 0 }) return null
            return String(ByteArray(name.length / 2) { i -> name.substring(2 * i, 2 * i + 2).toInt(HEX_RADIX).toByte() }, Charsets.UTF_8)
        }

        fun encode(p: PartialDownload): ByteArray = ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { out ->
                out.writeByte(FORMAT_VERSION)
                out.writeLong(p.fileSize)
                out.writeInt(p.crc)
                out.writeByte(p.stalledResumes.coerceIn(0, Byte.MAX_VALUE.toInt()))
                out.writeInt(p.bytes.size)
                out.write(p.bytes)
            }
        }.toByteArray()

        fun decode(raw: ByteArray): PartialDownload = DataInputStream(ByteArrayInputStream(raw)).use { input ->
            check(input.readUnsignedByte() == FORMAT_VERSION) { tr("Neznámý formát rozpracovaného stažení", "Unknown format of the unfinished download") }
            val fileSize = input.readLong()
            val crc = input.readInt()
            val stalledResumes = input.readUnsignedByte()
            val length = input.readInt()
            check(length in 0 until fileSize) { tr("Neplatná délka rozpracovaného stažení", "Invalid length of the unfinished download") }
            PartialDownload(fileSize, crc, ByteArray(length).also(input::readFully), stalledResumes)
        }

        private const val HEX_RADIX = 16
    }
}
