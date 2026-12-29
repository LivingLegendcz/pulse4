package app.pulse4.garmin.ble.tools

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.fit.FitInspector
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * Balíček diagnostiky (ZIP) pro ladění na skutečných hodinkách: záznamy BLE provozu (surové i dekódované),
 * FIT soubory, log aplikace a údaje o telefonu a hodinkách. Obsah zpráv a sériové číslo hodinek se vynechají
 * ([BundlePrivacy]). Balíček se jen vytvoří; kam ho uživatel uloží nebo komu ho pošle, rozhoduje on sám.
 * Nic se neodesílá automaticky.
 */
object DiagnosticBundle {
    /** Jedna položka balíčku. [bytes] se čte líně, aby velké FIT soubory nebyly v paměti všechny naráz. */
    class Entry(val path: String, val bytes: () -> ByteArray)

    data class Summary(val files: Int, val bytes: Long, val skipped: List<String>)

    const val README = "README.txt"

    /**
     * Zapíše ZIP. Záznamy `.gfdilog` dostanou vedle sebe dekódovaný výpis `*.decoded.txt`. Položky nad
     * [maxTotalBytes] se vynechají (a uvedou v README), aby balíček šel poslat e-mailem nebo zprávou.
     */
    fun write(out: OutputStream, readmeHeader: String, entries: List<Entry>, maxTotalBytes: Long = DEFAULT_MAX_BYTES): Summary {
        var total = 0L
        var count = 0
        val skipped = ArrayList<String>()
        val used = HashSet<String>()
        val zip = ZipOutputStream(out)
        fun put(path: String, data: ByteArray) {
            var name = path.trimStart('/').replace("..", "_")
            var i = 1
            while (!used.add(name)) name = "${path.substringBeforeLast('.')}-${i++}.${path.substringAfterLast('.', "bin")}"
            zip.putNextEntry(ZipEntry(name))
            zip.write(data)
            zip.closeEntry()
            total += data.size
            count++
        }
        val fitInspection = StringBuilder()
        for (e in entries) {
            val read = runCatchingCancellable { shareable(e) }
            val content = read.getOrNull()
            when {
                content == null -> skipped += "${e.path} (nelze přečíst: ${read.exceptionOrNull()?.javaClass?.simpleName})"
                total + content.data.size > maxTotalBytes -> skipped += "${e.path} (${content.data.size / KB} kB, překročen limit balíčku)"
                else -> {
                    put(e.path, content.data)
                    if (content.decoded != null) put(e.path.removeSuffix(".gfdilog") + ".decoded.txt", content.decoded)
                    if (e.path.endsWith(".fit") && fitInspection.length < MAX_INSPECTION_CHARS) {
                        FitInspector.inspect(content.data)?.let { rep ->
                            fitInspection.append("=== ").append(e.path).append(" ===\n").append(rep.format()).append('\n')
                        }
                    }
                }
            }
        }
        if (fitInspection.isNotEmpty()) put("fit/inspekce.txt", fitInspection.toString().toByteArray())
        val readme = buildString {
            append(readmeHeader.trimEnd()).append("\n\n")
            append("Souborů: $count, velikost dat: ${total / KB} kB\n")
            if (skipped.isNotEmpty()) {
                append("\nVynecháno:\n")
                skipped.forEach { append(" - ").append(it).append('\n') }
            }
        }
        put(README, readme.toByteArray())
        zip.finish()
        return Summary(count, total, skipped)
    }

    /** Obsah do balíčku; [decoded] = výpis druhů zpráv, sestavený z celého záznamu provozu. */
    private class Content(val data: ByteArray, val decoded: ByteArray? = null)

    /** Poloha a sériové číslo hodinek do balíčku nejdou (viz [BundlePrivacy]). */
    private fun shareable(e: Entry): Content = e.bytes().let { data ->
        when {
            e.path.endsWith(".gfdilog") -> Content(BundlePrivacy.traffic(String(data, Charsets.UTF_8)).toByteArray(), decodeLog(data))
            e.path.endsWith(".fit") -> Content(BundlePrivacy.fit(data))
            else -> Content(data)
        }
    }

    private fun decodeLog(data: ByteArray): ByteArray {
        val decoded = StringBuilder()
        runCatchingCancellable { CaptureDecoder.decode(GfdiLogRecorder.parse(String(data, Charsets.UTF_8)), decoded, contents = false) }
            .onFailure { decoded.append(tr("Rozbor selhal: ${it.javaClass.simpleName}\n", "Decoding failed: ${it.javaClass.simpleName}\n")) }
        return decoded.toString().toByteArray()
    }

    const val DEFAULT_MAX_BYTES = 40L shl 20
    private const val MAX_INSPECTION_CHARS = 512 * 1024
    private const val KB = 1024
}
