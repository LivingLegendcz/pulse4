package app.pulse4.garmin.ble.tools

import app.pulse4.domain.MetricType
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.fit.FitHealth
import app.pulse4.fit.FitHealthImporter
import app.pulse4.fit.FitHealthResult
import app.pulse4.fit.FitInspector
import app.pulse4.fit.TimedValue
import app.pulse4.garmin.ble.FitFileTypes
import app.pulse4.garmin.ble.LeReader
import app.pulse4.garmin.ble.LiveValueReader
import app.pulse4.garmin.ble.MlMgmt
import app.pulse4.garmin.ble.MlService
import app.pulse4.garmin.ble.MultiLink
import app.pulse4.garmin.ble.toHex
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * Zachycená data čitelně, řádek po řádku, pro prohlížení v aplikaci: [read] = co z nich pulse4 přečetl,
 * [raw] = zprávy tak, jak je hodinky poslaly, [bytes] = samotné bajty.
 */
data class CaptureReadout(val title: String, val read: List<String>, val raw: List<String>, val bytes: List<String>) {
    companion object {
        /** Nejvíc řádků jednoho pohledu. */
        const val MAX_LINES = 5_000
        private const val BYTES_PER_LINE = 16
        private val NOTHING get() = tr("Nic, co by Pulse4 uměl přečíst.", "Nothing Pulse4 could read.")

        fun fitTitle(bytes: ByteArray): String = title((FitHealthImporter.parse(bytes) as? FitHealthResult.Ok)?.health)

        /** FIT soubor z hodinek. Hodnoty jsou jednotlivá měření ze souboru, ne průměry uložené v databázi. */
        fun ofFit(bytes: ByteArray, zone: ZoneId): CaptureReadout {
            val f = Times(zone)
            val parsed = FitHealthImporter.parse(bytes)
            val health = (parsed as? FitHealthResult.Ok)?.health
            val read = when (parsed) {
                is FitHealthResult.Invalid -> listOf(tr("Soubor nejde přečíst: ${parsed.reason}", "The file cannot be read: ${parsed.reason}"))
                is FitHealthResult.Ok -> readLines(parsed.health, f).ifEmpty { listOf(NOTHING) }
            }
            return CaptureReadout(title(health), read.limited(), FitInspector.dump(bytes, MAX_LINES, f::dateTime), hex(bytes))
        }

        /** Záznam Bluetooth provozu (`.gfdilog`). */
        fun ofTraffic(log: ByteArray, zone: ZoneId): CaptureReadout {
            val f = Times(zone)
            val text = String(log, Charsets.UTF_8)
            val packets = GfdiLogRecorder.parse(text)
            val decoded = StringBuilder()
            runCatchingCancellable { CaptureDecoder.decode(packets, decoded) }
                .onFailure { decoded.append(tr("Rozbor selhal: ${it.javaClass.simpleName}\n", "Decoding failed: ${it.javaClass.simpleName}\n")) }
            val lines = text.lineSequence().filter { it.isNotBlank() && !it.startsWith("#") }.map { l ->
                l.substringBefore(' ').toLongOrNull()?.let { "${f.exact(it)} ${l.substringAfter(' ')}" } ?: l
            }
            return CaptureReadout(
                title = tr("Bluetooth provoz", "Bluetooth traffic"),
                read = liveLines(packets, f).ifEmpty { listOf(tr(
                    "Žádné živé hodnoty. Obsah zachycených souborů je u jednotlivých souborů.",
                    "No live values. The content of captured files is shown with each file.",
                )) }.limited(),
                raw = decoded.lines().filter { it.isNotBlank() }.limited(),
                bytes = lines.toList().limited(),
            )
        }

        private fun title(health: FitHealth?): String = when (health?.info?.type?.let(FitFileTypes::kindOfType)) {
            FitFileTypes.Kind.ACTIVITY -> tr("Aktivita", "Activity")
            FitFileTypes.Kind.MONITORING -> tr("Celodenní měření", "All-day measurements")
            FitFileTypes.Kind.SLEEP -> tr("Spánek", "Sleep")
            FitFileTypes.Kind.HRV_STATUS -> "HRV"
            FitFileTypes.Kind.METRICS -> tr("Výkonnostní údaje", "Performance data")
            FitFileTypes.Kind.CONFIG -> tr("Nastavení hodinek", "Watch settings")
            FitFileTypes.Kind.OTHER, null -> tr("Soubor z hodinek", "File from the watch")
        }

        private fun readLines(h: FitHealth, f: Times): List<String> = buildList {
            series("Body Battery", h.bodyBattery, f)
            series(tr("Stres", "Stress"), h.stress, f)
            series("SpO2 (%)", h.spo2, f)
            series(tr("Nadmořská výška (m)", "Elevation (m)"), h.altitude, f)
            series(tr("Dech (d/min)", "Breathing (br/min)"), h.respiration, f)
            series(tr("Klidový tep", "Resting heart rate"), h.restingHeartRate, f)
            series(tr("Tep", "Heart rate"), h.heartRate, f)
            h.stepSamples.groupBy { it.activityType }.forEach { (type, s) ->
                series(tr("Kroky od půlnoci, druh pohybu $type", "Steps since midnight, movement type $type"), s.map { TimedValue(it.tMs, it.cumulativeSteps.toDouble()) }, f)
            }
            h.dayTotals.groupBy { it.type }.forEach { (type, s) -> series(TOTAL_NAMES[type] ?: type.name, s.map { TimedValue(it.tMs, it.value) }, f) }
            series("HRV (ms)", h.hrvSamples, f)
            h.hrvSummary?.lastNightAvgMs?.let { add(tr("HRV, průměr noci: ${number(it)} ms", "HRV, night average: ${number(it)} ms")) }
            h.sleepAssessment?.overallScore?.let { add(tr("Skóre spánku: $it", "Sleep score: $it")) }
            if (h.sleep.isNotEmpty()) add(tr("Fáze spánku: ${h.sleep.size}", "Sleep stages: ${h.sleep.size}"))
            h.sleep.forEach { add(tr("  ${f.time(it.startMs)} až ${f.time(it.endMs)}  ${it.stage}", "  ${f.time(it.startMs)} to ${f.time(it.endMs)}  ${it.stage}")) }
            h.unstagedSleep?.let { add(tr(
                "Spánek bez fází: ${f.dateTime(it.startMs)} až ${f.time(it.endMs)}",
                "Sleep without stages: ${f.dateTime(it.startMs)} to ${f.time(it.endMs)}",
            )) }
        }

        /** Nadpis se souhrnem a pod ním jednotlivá měření, nejnovější první. */
        private fun MutableList<String>.series(label: String, samples: List<TimedValue>, f: Times) {
            if (samples.isEmpty()) return
            val sorted = samples.sortedByDescending { it.tMs }
            add(
                tr(
                    "$label: měření ${samples.size}, ${f.dateTime(sorted.last().tMs)} až ${f.dateTime(sorted.first().tMs)}, ",
                    "$label: ${samples.size} measurements, ${f.dateTime(sorted.last().tMs)} to ${f.dateTime(sorted.first().tMs)}, ",
                ) +
                    tr(
                        "nejméně ${number(samples.minOf { it.value })}, nejvíc ${number(samples.maxOf { it.value })}, poslední ${number(sorted.first().value)}",
                        "lowest ${number(samples.minOf { it.value })}, highest ${number(samples.maxOf { it.value })}, last ${number(sorted.first().value)}",
                    ),
            )
            sorted.forEach { add("  ${f.time(it.tMs)}  ${number(it.value)}") }
        }

        /** Hodnoty z vlastních kanálů pulse4: kanál patří službě, kterou hodinky potvrdily v odpovědi na registraci. */
        private fun liveLines(packets: List<CapturedPacket>, f: Times): List<String> {
            val channels = HashMap<Int, MlService>()
            return packets.filter { it.dir == Dir.RX && it.value.isNotEmpty() }.mapNotNull { p ->
                val handle = p.value[0].toInt() and 0xFF
                runCatchingCancellable {
                    if (handle == MultiLink.MGMT_HANDLE) {
                        val answer = MultiLink.decodeMgmt(p.value) as? MlMgmt.RegisterResponse
                        if (answer != null && answer.ok) {
                            // Číslo kanálu mohlo dřív patřit jiné službě.
                            channels.remove(answer.handle)
                            LiveValueReader.READABLE.firstOrNull { it.code == answer.service }?.let { channels[answer.handle] = it }
                        }
                        null
                    } else {
                        channels[handle]?.let { s -> LiveValueReader.parse(s, LeReader(p.value, start = 1))?.let { "${f.exact(p.tMs)}  ${name(s)}: $it" } }
                    }
                }.getOrNull()
            }
        }

        private fun name(service: MlService): String = when (service) {
            MlService.REALTIME_HR -> tr("Tep", "Heart rate")
            MlService.REALTIME_HRV -> tr("Čas mezi údery (ms)", "Time between beats (ms)")
            MlService.REALTIME_STEPS -> tr("Kroky", "Steps")
            MlService.REALTIME_BODY_BATTERY -> "Body Battery"
            MlService.REALTIME_RESPIRATION -> tr("Dech", "Breathing")
            else -> TOTAL_NAMES[LiveValueReader.TOTALS[service]] ?: service.name
        }

        private val TOTAL_NAMES get() = mapOf(
            MetricType.CALORIES to tr("Kalorie od půlnoci (kcal)", "Calories since midnight (kcal)"),
            MetricType.ACTIVE_CALORIES to tr("Aktivní kalorie od půlnoci (kcal)", "Active calories since midnight (kcal)"),
            MetricType.DISTANCE to tr("Vzdálenost od půlnoci (m)", "Distance since midnight (m)"),
            MetricType.FLOORS to tr("Vystoupaná patra od půlnoci", "Floors climbed since midnight"),
            MetricType.ASCENT to tr("Nastoupané metry od půlnoci", "Metres climbed since midnight"),
            MetricType.INTENSITY_MINUTES to tr("Minuty intenzity tento týden", "Intensity minutes this week"),
        )

        private fun number(v: Double): String = if (v % 1.0 == 0.0) v.toLong().toString() else "%.1f".format(app.pulse4.domain.AppLanguage.locale, v)

        private fun hex(bytes: ByteArray): List<String> = bytes.asSequence().chunked(BYTES_PER_LINE).take(MAX_LINES)
            .mapIndexed { i, row -> "%06x  %s".format(i * BYTES_PER_LINE, row.toByteArray().toHex().chunked(2).joinToString(" ")) }
            .toList().let { if (bytes.size > MAX_LINES * BYTES_PER_LINE) it + SHORTENED else it }

        private val SHORTENED get() = tr("… výpis je zkrácený", "… the list is shortened")

        private fun List<String>.limited(): List<String> = if (size > MAX_LINES) take(MAX_LINES) + SHORTENED else this
    }

    private class Times(private val zone: ZoneId) {
        private val hm = DateTimeFormatter.ofPattern("HH:mm:ss")
        private val dt = DateTimeFormatter.ofPattern("d. M. HH:mm:ss")
        private val ms = DateTimeFormatter.ofPattern("HH:mm:ss.SSS")
        private fun at(t: Long) = Instant.ofEpochMilli(t).atZone(zone)
        fun time(t: Long): String = hm.format(at(t))
        fun dateTime(t: Long): String = dt.format(at(t))
        fun exact(t: Long): String = ms.format(at(t))
    }
}
