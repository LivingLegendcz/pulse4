package app.pulse4.ui

import app.pulse4.domain.MetricType
import app.pulse4.domain.AppLanguage
import app.pulse4.domain.tr
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.Locale

/** Formát data v jazyce aplikace: „19. 3. 2025“, anglicky „19 Mar 2025“ (číselný zápis by se pletl s měsícem na prvním místě). */
fun dates(cs: String, en: String): DateTimeFormatter = DateTimeFormatter.ofPattern(tr(cs, en), AppLanguage.locale)

enum class UnitSystem { METRIC, IMPERIAL }

/**
 * Formátování pro české UI. Pásmo, jazyk, soustava jednotek a hodiny (kvůli „letos“ u dat) jsou parametry, aby bylo
 * chování deterministické a testovatelné.
 */
class Fmt(
    private val zone: ZoneId = ZoneId.systemDefault(),
    private val locale: Locale = AppLanguage.locale,
    val units: UnitSystem = UnitSystem.METRIC,
    private val clock: Clock = Clock.systemUTC(),
) {
    private val dt = dates("d. M. HH:mm", "d MMM HH:mm")
    private val dtYear = dates("d. M. yyyy HH:mm", "d MMM yyyy HH:mm")
    private val dm = dates("d. M.", "d MMM")
    private val dmYear = dates("d. M. yyyy", "d MMM yyyy")
    private val hm = DateTimeFormatter.ofPattern("HH:mm")

    val isImperial: Boolean get() = units == UnitSystem.IMPERIAL

    /** Datum a čas v pásmu formátovače; rok se přidá, jen když to není letošek („19. 3. 2025 17:00“). */
    fun time(ms: Long?): String = time(ms, null)

    /**
     * Datum a čas položky v jejím vlastním pásmu [zoneId] (H1-V09): noc nebo aktivita z cesty se ukáže v místním čase,
     * kdy proběhla, ne posunutá do dnešního pásma. Neznámé nebo chybějící pásmo = pásmo formátovače.
     */
    fun time(ms: Long?, zoneId: String?): String {
        if (ms == null) return "—"
        val at = Instant.ofEpochMilli(ms).atZone(zoneOf(zoneId))
        return if (at.year == currentYear()) dt.format(at) else dtYear.format(at)
    }

    /**
     * Čas položky v jejím pásmu; když přesný čas chybí (sdílená aktivita bez přesného času), aspoň její den
     * („19. 3.“), nikdy surové ISO datum.
     */
    fun timeOrDate(ms: Long?, zoneId: String?, localDate: String?): String =
        if (ms != null) time(ms, zoneId) else date(localDate)

    /** Jen hodiny a minuty („23:10“) v pásmu položky [zoneId]. */
    fun hourMinute(ms: Long?, zoneId: String? = null): String =
        ms?.let { hm.format(Instant.ofEpochMilli(it).atZone(zoneOf(zoneId))) } ?: "—"

    /** Datum bez času („19. 3.“, z jiného roku „19. 3. 2025“) – pro denní hodnoty a položky bez přesného času. */
    fun date(date: LocalDate): String = if (date.year == currentYear()) dm.format(date) else dmYear.format(date)

    /** Den okamžiku [ms] v pásmu položky [zoneId] jako [date]. */
    fun dateOf(ms: Long?, zoneId: String? = null): String =
        ms?.let { date(Instant.ofEpochMilli(it).atZone(zoneOf(zoneId)).toLocalDate()) } ?: "—"

    /** [date] z ISO řetězce; `null` je pomlčka, nečitelný řetězec se vrátí beze změny. */
    fun date(iso: String?): String {
        if (iso == null) return "—"
        return try {
            date(LocalDate.parse(iso))
        } catch (_: DateTimeParseException) {
            iso
        }
    }

    private fun currentYear(): Int = ZonedDateTime.now(clock.withZone(zone)).year

    private fun zoneOf(id: String?): ZoneId {
        if (id.isNullOrBlank()) return zone
        return try {
            ZoneId.of(id)
        } catch (_: DateTimeException) {
            zone
        }
    }

    /** Den a měsíc („12. 3.“) z data nebo z ISO řetězce; nečitelný řetězec se vrátí beze změny. */
    fun dayMonth(date: LocalDate): String = dm.format(date)

    fun dayMonth(iso: String?): String {
        if (iso == null) return "—"
        return try {
            dayMonth(LocalDate.parse(iso))
        } catch (_: DateTimeParseException) {
            iso
        }
    }

    fun duration(s: Double): String { val t = s.toLong().coerceAtLeast(0); return String.format(locale, "%d:%02d:%02d", t / 3600, t % 3600 / 60, t % 60) }

    fun sleep(s: Double): String { val m = (s / 60).toLong().coerceAtLeast(0); return "${m / 60} h ${m % 60} min" }

    fun pace(secPerKm: Double?): String =
        secPerKm?.takeIf { it.isFinite() && it > 0 }?.let {
            val sec = paceSeconds(it)
            String.format(locale, "%d:%02d /%s", sec / 60, sec % 60, distanceUnit())
        } ?: "—"

    /** Tempo v celých sekundách na jednotku vzdálenosti uživatele; z téhož čísla se píše tempo i rozdíl temp. */
    private fun paceSeconds(secPerKm: Double): Int = kotlin.math.round(if (isImperial) secPerKm * MI_KM else secPerKm).toInt()

    /** [estimated] = vzdálenost nikdo nezměřil, je dopočítaná: „≈ 6,2 km“, dvě místa by slibovala přesnost, kterou nemá. */
    fun km(m: Double?, estimated: Boolean): String = if (estimated && m != null) "≈ ${number(convertDistanceKm(m), 1)} ${distanceUnit()}" else km(m)

    fun km(m: Double?): String = m?.takeIf { it.isFinite() && it >= 0 }?.let {
        if (isImperial) String.format(locale, "%.2f mi", it / 1609.344)
        else String.format(locale, "%.2f km", it / 1000)
    } ?: "—"

    fun elevation(m: Double?): String = m?.takeIf { it.isFinite() }?.let {
        if (isImperial) "${number(it * 3.28084, 0)} ft"
        else "${number(it, 0)} m"
    } ?: "—"

    fun weight(kg: Double?, decimals: Int = 2): String = kg?.takeIf { it.isFinite() && it > 0 }?.let {
        if (isImperial) "${number(it * 2.20462, decimals)} lb"
        else "${number(it, decimals)} kg"
    } ?: "—"

    /** Rychlost z m/s v jednotkách uživatele: „28,4 km/h“ nebo „17,6 mph“ (H1-14). */
    fun speed(mps: Double?, decimals: Int = 1): String = mps?.takeIf { it.isFinite() && it >= 0 }?.let {
        "${number(convertSpeed(it), decimals)} ${speedUnit()}"
    } ?: "—"

    /** Délka kroku: „1,12 m“ nebo „3,67 ft“. */
    fun stride(m: Double?): String = m?.takeIf { it.isFinite() && it >= 0 }?.let {
        "${number(convertStride(it), 2)} ${strideUnit()}"
    } ?: "—"

    /** Rozdíl tempa se znaménkem („-12 s/km“, „+19 s/mi“); záporný = rychlejší. */
    fun paceDelta(secPerKm: Double): String = signedPace(paceSeconds(secPerKm))

    /**
     * Rozdíl dvou temp, která stojí vedle sebe (skutečné a přepočtené na rovinu). Počítá se ze zaokrouhlených temp
     * v jednotkách uživatele: z „5:00 /km“ a „4:49 /km“ je „-11 s/km“, ne „-12 s/km“ ze surových hodnot.
     */
    fun paceDelta(fromSecPerKm: Double, toSecPerKm: Double): String = signedPace(paceSeconds(toSecPerKm) - paceSeconds(fromSecPerKm))

    private fun signedPace(seconds: Int): String {
        val sign = when {
            seconds < 0 -> "-"
            seconds > 0 -> "+"
            else -> "±"
        }
        return "$sign${kotlin.math.abs(seconds)} s/${distanceUnit()}"
    }

    fun weightUnit(): String = if (isImperial) "lb" else "kg"
    fun distanceUnit(): String = if (isImperial) "mi" else "km"
    fun elevationUnit(): String = if (isImperial) "ft" else "m"
    fun speedUnit(): String = if (isImperial) "mph" else "km/h"
    fun strideUnit(): String = if (isImperial) "ft" else "m"

    /**
     * Čím vynásobit uloženou hodnotu metriky, aby byla v jednotkách uživatele: vzdálenost je uložená v metrech a píše se
     * v km (mi), výšky v metrech (ft). Ostatní metriky mají 1. Hmotnost má vlastní [convertWeight].
     */
    fun lengthScale(type: MetricType): Double = when (type) {
        MetricType.DISTANCE -> 1 / (if (isImperial) MI_KM * M_PER_KM else M_PER_KM)
        MetricType.ASCENT, MetricType.ALTITUDE -> convertElevation(1.0)
        else -> 1.0
    }

    fun convertWeight(kg: Double): Double = if (isImperial) kg * 2.20462 else kg
    fun convertElevation(m: Double): Double = if (isImperial) m * 3.28084 else m
    fun convertDistanceKm(m: Double): Double = if (isImperial) m / 1609.344 else m / 1000.0
    fun convertSpeed(mps: Double): Double = if (isImperial) mps * MPS_TO_MPH else mps * MPS_TO_KMH
    fun convertStride(m: Double): Double = if (isImperial) m * 3.28084 else m

    /** Hmotnost zadaná v jednotkách uživatele převedená zpět na kg (ruční zápis, H1-11). */
    fun weightToKg(displayValue: Double): Double = if (isImperial) displayValue / 2.20462 else displayValue

    fun number(v: Double, decimals: Int = 0): String = String.format(locale, "%.${decimals}f", v)

    /** Celé číslo s oddělenými tisíci („21 300“, anglicky „21,300“). */
    fun grouped(v: Long): String = String.format(locale, "%,d", v)

    /** „Před 5 min“ – stáří dat bez hrubého zaokrouhlování na „dnes“. */
    fun age(nowMs: Long, thenMs: Long?): String {
        if (thenMs == null) return "—"
        val d = (nowMs - thenMs) / 1000
        return when {
            d < 0 -> tr("v budoucnu (špatné hodiny?)", "in the future (wrong clock?)")
            d < 60 -> tr("právě teď", "just now")
            d < 3600 -> tr("před ${d / 60} min", "${d / 60} min ago")
            d < 86_400 -> tr("před ${d / 3600} h", "${d / 3600} h ago")
            else -> tr("před ${d / 86_400} d", "${d / 86_400} d ago")
        }
    }

    companion object {
        val default: Fmt get() = Fmt()
        private const val MI_KM = 1.609344
        private const val M_PER_KM = 1000.0
        private const val MPS_TO_KMH = 3.6
        private const val MPS_TO_MPH = 3600.0 / 1609.344
    }
}
