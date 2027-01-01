@file:Suppress("MagicNumber") // čísla polí a druhů položek jsou daná protokolem (viz docs/garmin-ble-provenance.md)

package app.pulse4.garmin.ble

import java.time.LocalDate

/** Jedna obrazovka nastavení, kterou popisují samy hodinky: pulse4 ji jen kreslí a neví, co která volba dělá. */
data class WatchScreen(val id: Int, val title: String, val entries: List<WatchEntry>) {
    companion object {
        /** Úvodní obrazovka nastavení. */
        const val ROOT = 36352

        internal fun of(id: Int, definition: Proto, state: Proto): WatchScreen {
            val states = state.messages(4).associateBy { it.int(1) }
            val entries = definition.messages(5).mapNotNull { e -> WatchEntry.of(e, states[e.int(1)]) }
            // Nadpis skupiny, ve které nic nezbylo, by jen mátl.
            val shown = entries.filterIndexed { i, e -> e.kind != WatchEntry.Kind.Section || entries.getOrNull(i + 1)?.let { it.kind != WatchEntry.Kind.Section } == true }
            return WatchScreen(id, label(definition, 4).orEmpty(), shown)
        }

        /** Složení obrazovky bez popisků a hodnot: do záznamu provozu, aby šlo doplnit neznámé druhy. */
        internal fun shape(definition: Proto): String =
            definition.messages(5).joinToString(" ") { e -> "${e.int(1)}:${e.int(2)}" + e.message(9)?.let { "/${it.int(1)}" + (it.int(3)?.let { a -> ".$a" } ?: "") }.orEmpty() }
    }
}

/** Položka obrazovky. [summary] je hodnota slovy, jak ji zapsaly hodinky. */
data class WatchEntry(val id: Int, val title: String, val summary: String?, val enabled: Boolean, val kind: Kind) {
    sealed interface Kind {
        data object Notice : Kind
        data object Section : Kind
        data object Plain : Kind

        /** Volba, kterou umí nastavit jen hodinky nebo Garmin Connect (platby, hudba…). */
        data object Elsewhere : Kind
        data object Action : Kind
        data class Switch(val on: Boolean) : Kind
        data class Open(val screen: Int) : Kind
        data class Choice(val options: List<String>, val selected: Int?) : Kind
        data class Time(val minutes: Int) : Kind
        data class Number(val value: Int, val min: Int, val max: Int, val unit: String?) : Kind
        data class Height(val value: Int, val unit: Int) : Kind
        data class Date(val value: LocalDate?, val min: LocalDate?, val max: LocalDate?) : Kind
        data class Text(val maxLength: Int?) : Kind

        /** Seznam, ve kterém jde měnit pořadí a mazat. */
        data class Order(val items: List<Pair<Int, String>>) : Kind
    }

    companion object {
        private const val HIDDEN = 1
        private const val DISABLED = 2

        @Suppress("CyclomaticComplexMethod", "ReturnCount") // výčet míst, kde hodinky píšou popisek
        internal fun of(e: Proto, state: Proto?): WatchEntry? {
            if (state?.int(2) == HIDDEN) return null
            val summary = state?.message(4)
            val kind = e.message(9)?.let { target(it, summary) } ?: if (9 in e) null else plain(e, state)
            val title = label(e, 3).orEmpty()
            if (kind == null || title.isBlank() && kind !is Kind.Order) return null
            val text = summary?.let { s -> label(s, 1) ?: s.message(6)?.let { label(it, 2) } ?: s.message(8)?.let { label(it, 1) } ?: s.message(10)?.let { label(it, 1) } } ?: state?.message(3)?.let { label(it, 2) }
            return WatchEntry(e.int(1) ?: 0, title, text?.takeIf { it.isNotBlank() }, state?.int(2) != DISABLED && kind != Kind.Elsewhere, kind)
        }

        @Suppress("CyclomaticComplexMethod") // výčet druhů cíle podle protokolu
        private fun target(t: Proto, s: Proto?): Kind? = when (t.int(1) ?: 0) {
            0, 9 -> t.int(2)?.let(Kind::Open) ?: Kind.Elsewhere
            1 -> Kind.Choice(t.message(4)?.messages(1).orEmpty().map { label(it, 3).orEmpty() }, s?.message(2)?.let { it.int(1) ?: 0 })
            3 -> Kind.Time(((s?.message(4)?.int(1) ?: 0) / 60).coerceIn(0, 24 * 60 - 1))
            5 -> s?.message(6).let { n -> Kind.Number(n?.int(1) ?: 0, t.message(8)?.int(1) ?: 0, t.message(8)?.int(2) ?: Int.MAX_VALUE, n?.let { label(it, 4) }) }
            10 -> s?.message(8).let { d -> Kind.Date(date(d?.message(2)), date(d?.message(3)), date(d?.message(4))) }
            13 -> s?.message(10).let { h -> Kind.Height(h?.int(2) ?: 0, h?.int(3) ?: 0) }
            7, 12 -> null // skryté položky a obchod Connect IQ
            else -> Kind.Elsewhere
        }

        private fun plain(e: Proto, state: Proto?): Kind? = when (e.int(2) ?: 0) {
            0 -> Kind.Notice
            1 -> Kind.Section
            3 -> Kind.Switch(state?.message(3)?.int(1) == 1)
            4, 5 -> Kind.Plain
            7, 18 -> Kind.Action
            15 -> Kind.Order(e.message(12)?.messages(5).orEmpty().map { (it.int(1) ?: 0) to label(it, 2).orEmpty() })
            16 -> Kind.Text(e.message(13)?.message(1)?.int(1))
            2, 8, 9, 10, 11, 13, 24 -> null // mezera a odkazy na části aplikace Garmin Connect
            else -> Kind.Elsewhere
        }

        private fun date(d: Proto?): LocalDate? = try {
            d?.let { LocalDate.of(it.int(3) ?: 0, it.int(1) ?: 0, it.int(2) ?: 0) }
        } catch (_: java.time.DateTimeException) {
            null
        }
    }
}

/** Nová hodnota položky; [field] je její místo v žádosti o změnu. */
sealed class WatchChange(internal val field: Pair<Int, ByteArray?>) {
    data class Switch(val on: Boolean) : WatchChange(3 to Proto.build(1 to on))
    data class Option(val index: Int) : WatchChange(4 to Proto.build(1 to index))
    data class Time(val minutes: Int) : WatchChange(6 to Proto.build(1 to minutes * 60))
    data class Number(val value: Int) : WatchChange(8 to Proto.build(1 to value))
    data class Move(val to: Int) : WatchChange(11 to Proto.build(1 to to))
    data object Delete : WatchChange(11 to Proto.build(2 to true))
    data class Date(val day: LocalDate) : WatchChange(12 to Proto.build(1 to Proto.build(1 to day.monthValue, 2 to day.dayOfMonth, 3 to day.year)))
    data class Text(val value: String) : WatchChange(14 to Proto.build(1 to value))
    data class Height(val value: Int, val unit: Int) : WatchChange(15 to Proto.build(1 to value, 2 to unit))

    /** Položka, která po klepnutí něco rovnou udělá; hodnotu nemá. */
    data object Tap : WatchChange(0 to null)
}

/** Popisek `id, text`. */
private fun label(p: Proto, field: Int): String? = p.message(field)?.text(2)
