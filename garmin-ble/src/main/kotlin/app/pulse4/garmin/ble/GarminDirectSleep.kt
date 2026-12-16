package app.pulse4.garmin.ble

import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.fit.FitHealth
import app.pulse4.fit.NapEvent
import app.pulse4.fit.SleepSegment
import app.pulse4.fit.SleepStage
import java.time.LocalTime

/**
 * Spánek z hodinek. Tři zdroje, podle toho, co soubor nese:
 * - fáze spánku spočítané hodinkami (`sleep_level`): okno od prvního usnutí do posledního probuzení, kvalita OK,
 * - jen surové vzorky bez fází (hodinky, které fáze nepočítají): pouze délka spánku jako odhad (ESTIMATED),
 * - zdřímnutí zapsaná hodinkami (`nap_event`): denní součet do [MetricType.SLEEP_NAP].
 *
 * Krátké okno spánku celé v denních hodinách je zdřímnutí, ne noc: jinak by si s nocí téhož dne konkurovalo o stejný
 * klíč. Kterou ze dvou nocí téhož dne ponechat, rozhoduje [GarminDirectMerge].
 */
internal object GarminDirectSleep {
    private const val NAP_MAX_MS = 3 * 3_600_000L
    private val NAP_EARLIEST: LocalTime = LocalTime.of(9, 0)
    private val NAP_LATEST: LocalTime = LocalTime.of(20, 0)

    fun map(health: FitHealth, rows: GarminDirectRows) {
        mapNapEvents(health.naps, rows)
        val segments = health.sleep.filter { it.stage != SleepStage.UNMEASURABLE }
        val unstaged = health.unstagedSleep
        if (segments.any { it.stage.asleep }) {
            mapStaged(health, segments, rows)
        } else if (unstaged != null) {
            // Jako Gadgetbridge: celé okno surových vzorků se počítá jako spánek, fáze ani probuzení neznáme.
            store(rows, Window(unstaged.startMs, unstaged.endMs), unstaged.durationS.toDouble(), Quality.ESTIMATED)
        }
    }

    private class Window(val start: Long, val end: Long)

    private fun mapStaged(health: FitHealth, segments: List<SleepSegment>, rows: GarminDirectRows) {
        val asleep = segments.filter { it.stage.asleep }
        // Okno spánku: od prvního usnutí do posledního probuzení; probdělé úseky před a po se nepočítají.
        val window = Window(asleep.minOf { it.startMs }, asleep.maxOf { it.endMs })
        val inWindow = segments.filter { it.startMs >= window.start && it.endMs <= window.end }
        fun sum(stage: SleepStage) = inWindow.filter { it.stage == stage }.sumOf { it.durationS }.toDouble()
        val deep = sum(SleepStage.DEEP)
        val light = sum(SleepStage.LIGHT)
        val rem = sum(SleepStage.REM)
        // Zdřímnutí nese jen délku; fáze, probuzení a skóre patří k noci.
        val date = store(rows, window, deep + light + rem, Quality.OK) ?: return
        fun row(type: MetricType, value: Double, quality: Quality = Quality.OK) = rows.add(type, window.start, window.end, value, date, quality)
        row(MetricType.SLEEP_DEEP, deep)
        row(MetricType.SLEEP_LIGHT, light)
        row(MetricType.SLEEP_REM, rem)
        row(MetricType.SLEEP_AWAKE, sum(SleepStage.AWAKE))
        val counted = health.sleepAssessment?.awakeningsCount
        val awakenings = counted ?: inWindow.zipWithNext().count { (a, b) -> a.stage.asleep && b.stage == SleepStage.AWAKE }
        row(MetricType.SLEEP_AWAKE_COUNT, awakenings.toDouble(), if (counted != null) Quality.OK else Quality.ESTIMATED)
        health.sleepAssessment?.overallScore?.let { row(MetricType.SLEEP_SCORE, it.toDouble()) }
    }

    /** Uloží délku spánku okna: jako zdřímnutí (vrací `null`), nebo jako noc (vrací její den pro podrobné řádky). */
    private fun store(rows: GarminDirectRows, window: Window, asleepS: Double, quality: Quality): String? {
        if (isNap(rows, window)) {
            rows.add(MetricType.SLEEP_NAP, window.start, window.end, asleepS, rows.day(window.end), quality)
            return null
        }
        val date = rows.nightDate(window.start, window.end).toString()
        rows.add(MetricType.SLEEP_DURATION, window.start, window.end, asleepS, date, quality)
        return date
    }

    /** Zdřímnutí: kratší než tři hodiny a celé mezi 9. a 20. hodinou téhož místního dne. */
    private fun isNap(rows: GarminDirectRows, window: Window): Boolean {
        val start = rows.local(window.start)
        val end = rows.local(window.end)
        val daytime = start.toLocalDate() == end.toLocalDate() && start.toLocalTime() >= NAP_EARLIEST && end.toLocalTime() <= NAP_LATEST
        return daytime && window.end - window.start < NAP_MAX_MS
    }

    /** Zdřímnutí z `nap_event`: jeden řádek na den se součtem; den, kde hodinky všechna zdřímnutí smazaly, se smaže. */
    private fun mapNapEvents(naps: List<NapEvent>, rows: GarminDirectRows) {
        naps.groupBy { rows.day(it.endMs) }.forEach { (date, ofDay) ->
            val kept = ofDay.filterNot { it.deleted }
            val shown = kept.ifEmpty { ofDay }
            rows.add(
                MetricType.SLEEP_NAP,
                shown.minOf { it.startMs },
                shown.maxOf { it.endMs },
                kept.sumOf { it.durationS }.toDouble(),
                date,
                deleted = kept.isEmpty(),
            )
        }
    }
}
