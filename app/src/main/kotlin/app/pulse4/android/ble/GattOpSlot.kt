package app.pulse4.android.ble

import java.util.UUID
import kotlinx.coroutines.CompletableDeferred

/** Callback, kterým Android hlásí výsledek jedné GATT operace. */
internal enum class GattOpKind { DISCOVER_SERVICES, REQUEST_MTU, WRITE_DESCRIPTOR, WRITE_CHARACTERISTIC, READ_CHARACTERISTIC }

/**
 * Čekající GATT operace. Android hlásí výsledek callbackem bez vazby na konkrétní volání; dřív jeden společný slot
 * dokončil jakýkoli callback. Nevyžádaný `onMtuChanged` (Android 14+ si MTU po připojení vyjedná sám) tak ukončil
 * právě běžící průzkum služeb s prázdným seznamem a pozdní callback operace, která už vypršela, „dokončil“ další
 * operaci cizím výsledkem.
 *
 * Výsledek se teď přiřadí jen operaci, na kterou callback odpovídá: stejný druh a stejná charakteristika (u zápisu
 * deskriptoru charakteristika, ke které deskriptor patří). Ostatní callbacky se zahodí; operace se dál serializují
 * zámkem volajícího, takže čeká vždy nejvýš jedna.
 */
internal class GattOpSlot {
    private class Waiting(val kind: GattOpKind, val target: UUID?, val result: CompletableDeferred<Any?>)

    @Volatile
    private var waiting: Waiting? = null

    /** Začátek operace: od teď ji dokončí jen callback druhu [kind] pro charakteristiku [target]. */
    fun begin(kind: GattOpKind, target: UUID? = null): CompletableDeferred<Any?> {
        val result = CompletableDeferred<Any?>()
        waiting = Waiting(kind, target, result)
        return result
    }

    /** Konec operace (výsledek, chyba nebo vypršení): pozdní callback už nic nedokončí. */
    fun end(result: CompletableDeferred<Any?>) {
        if (waiting?.result === result) waiting = null
    }

    /** @return `true`, když callback dokončil čekající operaci; `false` = nevyžádaný nebo pozdní callback. */
    fun complete(kind: GattOpKind, target: UUID?, value: Any?): Boolean {
        val w = waiting ?: return false
        if (w.kind != kind) return false
        if (w.target != null && w.target != target) return false
        return w.result.complete(value)
    }

    /** Odpojení: čekající operace skončí chybou. */
    fun fail(error: Throwable) {
        waiting?.result?.completeExceptionally(error)
    }
}
