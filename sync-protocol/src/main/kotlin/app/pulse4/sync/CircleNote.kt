package app.pulse4.sync

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.Category
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/**
 * Zadání, které správce kruhu rozesílá členům: společný cíl ([CircleGoal]) a co se má v kruhu sdílet
 * ([CircleSharing]). Nenese naměřené hodnoty ani volný text, takže se přes něj nedá nikomu (třeba dítěti) nic napsat.
 */
interface CircleNote {
    val circleId: String

    /** Pořadí změn zadání v kruhu; vyšší vyhrává ([supersedes]). */
    val rev: Long

    val isValid: Boolean get() = circleId.isNotBlank() && circleId.length <= MAX_ID && rev > 0

    fun encode(): String

    /**
     * Nahradí toto zadání dosavadní [other]? Dva správci ho můžou změnit současně se stejným pořadím; pak rozhodne
     * obsah, aby všechny telefony skončily u téhož.
     */
    fun supersedes(other: CircleNote?): Boolean =
        other == null || rev > other.rev || (rev == other.rev && Wire.hashOf(encode()) > Wire.hashOf(other.encode()))

    /**
     * Pořadí smí být nejvýš den napřed proti hodinám telefonu, nebo o málo vyšší než dosavadní. Bez toho by jediná
     * zpráva s obrovským číslem znemožnila zadání v kruhu kdykoli změnit.
     */
    fun plausibleAfter(other: CircleNote?, nowMs: Long): Boolean =
        rev <= nowMs + MAX_AHEAD_MS || (other != null && rev - other.rev in 0..MAX_STEP)

    companion object {
        const val MAX_AHEAD_MS: Long = 24L * 3600 * 1000
        private const val MAX_STEP = 1_000L
        private const val MAX_ID = 128

        /** Pořadí pro změnu zadání [current]: čas, ale vždy vyšší než dosavadní (i po posunu hodin zpět nebo obnově ze zálohy). */
        fun nextRev(current: CircleNote?, nowMs: Long): Long = maxOf(nowMs, (current?.rev ?: 0L) + 1)
    }
}

/**
 * O která data správce členy kruhu žádá, obsah zprávy [Kinds.CIRCLE_SHARING]. Je to jen žádost: sama nic nezapne ani
 * nerozšíří, každý člen vybírá sám a může něco vynechat. Podrobnosti, které prozradí polohu nebo přesný čas, se
 * žádat nedají. Prázdný výběr žádost ruší.
 *
 * @property names druhy dat jménem: druh, který přidala novější verze, starší přeskočí a zbytek žádosti jí platí
 */
@Serializable
data class CircleSharing(override val circleId: String, override val rev: Long, @SerialName("categories") val names: Set<String>) : CircleNote {
    override val isValid: Boolean get() = super.isValid && names.size <= MAX_NAMES && names.all { it.length <= MAX_NAMES }

    val categories: Set<Category> get() = Category.entries.filterTo(LinkedHashSet()) { it.name in names }

    override fun encode(): String = Wire.json.encodeToString(this)

    companion object {
        const val OBJECT_TYPE = "circle_sharing"
        private const val MAX_NAMES = 64

        fun of(circleId: String, rev: Long, categories: Set<Category>) = CircleSharing(circleId, rev, categories.mapTo(sortedSetOf()) { it.name })

        /** `null`, když zpráva nemá platný tvar. */
        fun parse(payload: String): CircleSharing? =
            runCatchingCancellable { Wire.json.decodeFromString<CircleSharing>(payload) }.getOrNull()?.takeIf { it.isValid }
    }
}
