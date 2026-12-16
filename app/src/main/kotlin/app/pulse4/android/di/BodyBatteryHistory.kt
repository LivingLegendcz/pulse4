package app.pulse4.android.di

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.provider.AreaStateStore
import app.pulse4.provider.SyncArea

/**
 * Jednorázové znovustažení historie Body Battery z Garmin Connect. Denní hodnotou je nově denní maximum (`maxValue`,
 * obvykle nabití po spánku); dříve se ukládal `latestValue`, tedy u hotových dnů zbytek před usnutím. Aby grafy,
 * obvyklé pásmo a skóre připravenosti nemíchaly oba významy, vrátí se kurzor oblasti o [REFRESH_DAYS] dní a nejbližší
 * synchronizace řádky přepíše (stejné ID dne). Starší dny zůstávají s původním významem.
 */
internal object BodyBatteryHistory {
    const val REFRESH_FLAG = "migration.body_battery_day_peak_v1"

    /** Nejdelší okno grafů (90 dní) s rezervou; endpoint vrací 27 dní na požadavek, jde tedy o čtyři požadavky. */
    const val REFRESH_DAYS = 92

    private const val DAY_MS = 24L * 3600 * 1000

    /**
     * Příznak se nastaví až po úspěšném zápisu kurzoru; po chybě se zkusí znovu. Bez kurzoru (oblast se ještě
     * nesynchronizovala) není co přepisovat a první import stáhne nové hodnoty sám.
     */
    fun refreshOnce(
        states: AreaStateStore,
        getFlag: (String) -> String?,
        setFlag: (String, String) -> Unit,
        nowMs: Long,
    ): Boolean {
        if (getFlag(REFRESH_FLAG) == "true") return false
        return runCatchingCancellable {
            val prev = states.get(SyncArea.BODY_BATTERY)
            val cursor = prev.cursorMs
            if (cursor != null) {
                val back = minOf(cursor, nowMs - REFRESH_DAYS * DAY_MS)
                states.put(SyncArea.BODY_BATTERY, prev.copy(cursorMs = back, lastError = null, retryNotBeforeMs = null))
            }
            setFlag(REFRESH_FLAG, "true")
            true
        }.getOrDefault(false)
    }
}
