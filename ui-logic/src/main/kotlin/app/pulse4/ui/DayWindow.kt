package app.pulse4.ui

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

/**
 * Společná pravidla pro dny v UI (H1-12, H1-13).
 *
 * - Okno „N dní“ znamená posledních N kalendářních dnů včetně dneška (dnes je 1. den), na Metrikách i v Aktivitách.
 * - Den položky určuje její vlastní uložený den: měření nese `localDate` z importu, aktivita den svého startu v pásmu,
 *   ve kterém byla zaznamenána (`zoneId` aktivity). Pásmo z Nastavení se použije jen tam, kde položka pásmo nemá.
 *   „Dnes“ obrazovky je den v pásmu z Nastavení (`rememberToday`).
 */
object DayWindow {
    /** ISO datum („2026-03-18“); prázdné nebo nečitelné = `null`. */
    fun parse(iso: String?): LocalDate? {
        if (iso.isNullOrBlank()) return null
        return try {
            LocalDate.parse(iso)
        } catch (_: DateTimeParseException) {
            null
        }
    }

    /** Zda [date] leží v posledních [days] kalendářních dnech končících dneškem [today] (včetně obou konců). */
    fun containsLastDays(date: LocalDate?, today: LocalDate, days: Int): Boolean {
        if (date == null) return false
        val from = today.minusDays((days.coerceAtLeast(1) - 1).toLong())
        return !date.isBefore(from) && !date.isAfter(today)
    }

    /**
     * Zda [date] není starší než posledních [days] kalendářních dnů končících dneškem [today]. Na rozdíl od
     * [containsLastDays] sem patří i den po dnešku: aktivita z pásma, kde už je zítra (sdílená od kontaktu,
     * vlastní z cesty), je nejnovější položka seznamu a filtr „7 dní“ ji nesmí schovat až do půlnoci.
     */
    fun notOlderThanLastDays(date: LocalDate?, today: LocalDate, days: Int): Boolean {
        if (date == null) return false
        return !date.isBefore(today.minusDays((days.coerceAtLeast(1) - 1).toLong()))
    }

    /** Den aktivity: start v jejím vlastním pásmu [zoneId]; bez pásma (nebo s neplatným) v [fallback]. */
    fun activityDay(startUtcMs: Long, zoneId: String?, fallback: ZoneId): LocalDate {
        val zone = zoneId?.takeIf { it.isNotBlank() }?.let {
            try {
                ZoneId.of(it)
            } catch (_: DateTimeException) {
                null
            }
        } ?: fallback
        return Instant.ofEpochMilli(startUtcMs).atZone(zone).toLocalDate()
    }
}
