package app.pulse4.garmin.ble

/** Proč se režim telefonu na hodinky nepřenáší. */
enum class PhoneModeProblem { NOT_OFFERED, REFUSED }

/** @param ready volba se v hodinkách našla; [byPhone] = na hodinkách ji zapnul telefon */
data class PhoneModeState(val enabled: Boolean, val ready: Boolean, val byPhone: Boolean, val problem: PhoneModeProblem?)

/**
 * Co se má na hodinkách stát. Vypíná se jen to, co telefon sám zapnul: Nerušit, které si uživatel zapnul na hodinkách,
 * zůstane. Hodinky jiné značky použijí jen [settle] a vlastní [prefix] klíčů. Každá změna režimu telefonu se vyřídí jednou, takže ruční vypnutí na hodinkách nikdo nevrací.
 */
class PhoneModeMirror(private val prefix: String, private val load: (String) -> String?, private val save: (String, String) -> Unit) {
    private fun get(key: String) = load("$prefix.$key")
    private fun put(key: String, value: String) = save("$prefix.$key", value)
    private fun flag(key: String) = get(key) == "1"
    private fun flag(key: String, on: Boolean) = put(key, if (on) "1" else "0")

    var enabled: Boolean
        get() = flag(K_ENABLED)
        set(v) {
            flag(K_ENABLED, v)
            problem = null
        }

    /** Stav telefonu, který už hodinky mají za sebou. */
    private var handled: Boolean
        get() = flag(K_HANDLED)
        set(v) = flag(K_HANDLED, v)

    private var byPhone: Boolean
        get() = flag(K_BY_PHONE)
        set(v) = flag(K_BY_PHONE, v)

    private var ready: Boolean
        get() = flag(K_READY)
        set(v) = flag(K_READY, v)

    private var problem: PhoneModeProblem?
        get() = PhoneModeProblem.entries.firstOrNull { it.name == get(K_PROBLEM) }
        set(v) = put(K_PROBLEM, v?.name.orEmpty())

    private var spot: WatchQuiet.Spot?
        get() = get(K_SPOT)?.split('/')?.mapNotNull(String::toIntOrNull)?.takeIf { it.size == 2 }?.let { (screen, entry) -> WatchQuiet.Spot(screen, entry) }
        set(v) = put(K_SPOT, v?.let { "${it.screen}/${it.entry}" }.orEmpty())

    fun state() = PhoneModeState(enabled, ready, byPhone, problem)

    fun forget() = listOf(K_ENABLED, K_HANDLED, K_BY_PHONE, K_PROBLEM, K_READY, K_SPOT).forEach { put(it, "") }

    private fun wanted(phoneQuiet: Boolean) = enabled && phoneQuiet

    /** Je kvůli čemu se k hodinkám připojit? */
    fun due(phoneQuiet: Boolean): Boolean {
        val wanted = wanted(phoneQuiet)
        if (!wanted && !byPhone) handled = false
        return wanted != handled && problem != PhoneModeProblem.NOT_OFFERED
    }

    /** Najde volbu v hodinkách a srovná ji s telefonem. Chybu spojení nechá projít: zkusí se to znovu. */
    suspend fun apply(control: WatchControl, phoneQuiet: () -> Boolean) {
        var at = spot
        var now = at?.let { WatchQuiet.read(control, it) }
        if (at == null || now == null) {
            at = WatchQuiet.find(control)
            spot = at
            now = at?.let { WatchQuiet.read(control, it) }
        }
        settle(now, phoneQuiet) { on -> at?.let { WatchQuiet.set(control, it, on) } }
    }

    /**
     * Srovná hodinky s telefonem. [now] = je na hodinkách ticho, `null` = nejde zjistit ani přepnout. [set] ho přepne,
     * odmítnutí ohlásí [WatchDeclinedException].
     */
    suspend fun settle(now: Boolean?, phoneQuiet: () -> Boolean, set: suspend (Boolean) -> Unit) {
        val quiet = phoneQuiet()
        ready = now != null
        if (now == null) {
            problem = PhoneModeProblem.NOT_OFFERED
            byPhone = false
            return
        }
        problem = null
        if (!due(quiet)) return
        val wanted = wanted(quiet)
        try {
            if (wanted && !now) {
                byPhone = true // předem: kdyby spojení spadlo po zápisu, musí jít Nerušit zase vypnout
                set(true)
            }
            if (!wanted) {
                if (now) set(false)
                byPhone = false
            }
            handled = wanted
        } catch (_: WatchDeclinedException) {
            problem = PhoneModeProblem.REFUSED
            // Zapnutí se znovu nevnucuje. Vypnutí ano, jinak by hodinky zůstaly potichu napořád.
            if (wanted) handled = true
        }
    }

    private companion object {
        const val K_ENABLED = "on"
        const val K_HANDLED = "handled"
        const val K_BY_PHONE = "byPhone"
        const val K_PROBLEM = "problem"
        const val K_READY = "ready"
        const val K_SPOT = "spot"
    }
}
