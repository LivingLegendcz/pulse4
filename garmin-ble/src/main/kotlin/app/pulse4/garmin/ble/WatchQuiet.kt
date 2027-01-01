package app.pulse4.garmin.ble

import java.text.Normalizer
import kotlinx.coroutines.delay

/**
 * Volba Nerušit v nastavení, které popisují samy hodinky. Její místo protokol neurčuje a podle modelu se liší, proto se
 * hledá podle názvu. Režimu spánku hodinek se hledání vyhýbá: „Nerušit“ uvnitř něj je jen předvolba na noc.
 */
object WatchQuiet {
    /** Kde volba je. */
    data class Spot(val screen: Int, val entry: Int)

    /** @param place pořadí: [INSIDE] = vlastní obrazovka Nerušit, výš čísla míst, kde volba spíš není */
    private data class Step(val screen: Int, val place: Int, val depth: Int)

    /** Názvy v jazyce žádosti (angličtina); hodinky bez něj odpovídají vlastním jazykem. Bez diakritiky, viz [plain]. */
    private val NAMES = listOf("do not disturb", "nerusit", "nevyrusovat", "nicht stören", "ne pas deranger", "no molestar", "non disturbare", "nie przeszkadzać")

    /** Jak se na vlastní obrazovce Nerušit může jmenovat hlavní vypínač. */
    private val MASTER = setOf("status", "state", "enable", "enabled", "on", "turn on", "stav", "zapnout", "zapnuto")
    private val OFF = setOf("off", "vypnuto")
    private val ON = setOf("on", "zapnuto")
    private val LIKELY = listOf("system", "focus", "sound", "zvuk", "notification", "upozorneni")
    private val SKIPPED = listOf("sleep", "span", "activit", "aktivit")

    private val MARKS = Regex("\\p{Mn}+")

    const val LANGUAGE = "en_US"
    private const val INSIDE = 1
    private const val MAX_SCREENS = 24
    private const val MAX_DEPTH = 3
    private const val LATER_MS = 1_000L

    /** @return `null` = hodinky volbu do telefonu nenabízejí. */
    suspend fun find(control: WatchControl): Spot? {
        var queue = listOf(Step(WatchScreen.ROOT, place = 0, depth = 0))
        val seen = HashSet<Int>()
        while (queue.isNotEmpty() && seen.size < MAX_SCREENS) {
            val at = queue.first()
            seen += at.screen
            val entries = screen(control, at.screen) ?: if (at.depth == 0) throw control.declined() else emptyList()
            val inside = at.place == INSIDE
            entries.firstOrNull { (named(it) || inside && isMaster(it)) && isOn(it) != null }?.let { return Spot(at.screen, it.id) }
            val deeper = if (at.depth < MAX_DEPTH) entries.mapNotNull { step(it, at.depth + 1) } else emptyList()
            // Nejdřív místa, kde volba obvykle bývá, ať se neprochází celé nastavení.
            queue = (queue + deeper).filter { it.screen !in seen }.sortedBy { it.place }
        }
        return null
    }

    private fun step(e: WatchEntry, depth: Int): Step? {
        val to = (e.kind as? WatchEntry.Kind.Open)?.screen ?: return null
        val title = plain(e)
        val place = when {
            named(e) -> INSIDE
            SKIPPED.any { it in title } -> return null
            LIKELY.any { it in title } -> INSIDE + 1
            else -> INSIDE + 2
        }
        return Step(to, place, depth)
    }

    /** `null` = takovou obrazovku hodinky nemají. */
    private suspend fun screen(control: WatchControl, id: Int): List<WatchEntry>? = try {
        control.screen(id, LANGUAGE).entries
    } catch (_: WatchDeclinedException) {
        null
    }

    /** Je Nerušit zapnuté? `null` = na tomhle místě už volba není (třeba po aktualizaci hodinek). */
    suspend fun read(control: WatchControl, spot: Spot): Boolean? = entry(control, spot)?.let(::isOn)

    /** Přepne volbu a ověří, že ji hodinky opravdu přepnuly. */
    suspend fun set(control: WatchControl, spot: Spot, on: Boolean) {
        val kind = entry(control, spot)?.kind
        val change = if (kind is WatchEntry.Kind.Choice) WatchChange.Option(kind.index(if (on) ON else OFF)) else WatchChange.Switch(on)
        control.change(spot.screen, spot.entry, change)
        if (read(control, spot) == on) return
        delay(LATER_MS) // nový stav nemusí být v odpovědi hned
        if (read(control, spot) != on) throw control.declined()
    }

    private suspend fun entry(control: WatchControl, spot: Spot): WatchEntry? =
        screen(control, spot.screen)?.firstOrNull { it.id == spot.entry && (named(it) || isMaster(it)) }

    /** Název malými písmeny a bez diakritiky. */
    private fun plain(e: WatchEntry) = Normalizer.normalize(e.title, Normalizer.Form.NFD).replace(MARKS, "").trim().lowercase()
    private fun named(e: WatchEntry) = plain(e).let { t -> NAMES.any { it in t } }
    private fun isMaster(e: WatchEntry) = plain(e) in MASTER
    private fun WatchEntry.Kind.Choice.index(names: Set<String>) = options.indexOfFirst { it.trim().lowercase() in names }

    /** `null` = tahle položka se zapnout a vypnout nedá. */
    private fun isOn(e: WatchEntry): Boolean? = when (val kind = e.kind) {
        is WatchEntry.Kind.Switch -> kind.on
        is WatchEntry.Kind.Choice -> kind.selected?.takeIf { kind.index(ON) >= 0 && kind.index(OFF) >= 0 }?.let { it != kind.index(OFF) }
        else -> null
    }
}
