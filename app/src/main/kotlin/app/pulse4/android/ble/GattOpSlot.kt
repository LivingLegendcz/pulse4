package app.pulse4.android.ble

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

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
 *
 * Druh a charakteristika nestačí u operací jdoucích po sobě na stejnou charakteristiku (všechny zápisy GFDI): callback
 * operace, na kterou volající přestal čekat, by dokončil tu další. Taková operace se proto pamatuje jako opuštěná
 * ([end] s `callbackOwed`), její callback se zahodí a další operace na něj nejdřív počká ([owed]).
 */
internal class GattOpSlot {
    private class Waiting(val kind: GattOpKind, val target: UUID?, val result: CompletableDeferred<Any?>) {
        fun answers(kind: GattOpKind, target: UUID?) = this.kind == kind && (this.target == null || this.target == target)
    }

    private var waiting: Waiting? = null
    private var abandoned: Waiting? = null

    /** Začátek operace: od teď ji dokončí jen callback druhu [kind] pro charakteristiku [target]. */
    @Synchronized
    fun begin(kind: GattOpKind, target: UUID? = null): CompletableDeferred<Any?> {
        val result = CompletableDeferred<Any?>()
        waiting = Waiting(kind, target, result)
        return result
    }

    /**
     * Konec operace (výsledek, chyba nebo vypršení): pozdní callback už nic nedokončí.
     *
     * @param callbackOwed Android operaci přijal, takže její callback přijde, i když na něj volající už nečeká.
     */
    @Synchronized
    fun end(result: CompletableDeferred<Any?>, callbackOwed: Boolean = false) {
        val ended = waiting?.takeIf { it.result === result } ?: return
        waiting = null
        if (callbackOwed && !result.isCompleted) abandoned = ended
    }

    /** Callback opuštěné operace, který ještě nepřišel; další operace na něj musí počkat. `null` = nic nechybí. */
    @Synchronized
    fun owed(): CompletableDeferred<Any?>? = abandoned?.result

    /** Na callback opuštěné operace se už nečeká (spojení se ukončuje). */
    @Synchronized
    fun forgetOwed() {
        abandoned = null
    }

    /** @return `true`, když callback dokončil čekající operaci; `false` = nevyžádaný, pozdní nebo opuštěné operace. */
    @Synchronized
    fun complete(kind: GattOpKind, target: UUID?, value: Any?): Boolean {
        val orphan = abandoned?.takeIf { it.answers(kind, target) }
        if (orphan != null) {
            abandoned = null
            orphan.result.complete(value)
            return false
        }
        return waiting?.takeIf { it.answers(kind, target) }?.result?.complete(value) == true
    }

    /** Odpojení: čekající operace skončí chybou. */
    @Synchronized
    fun fail(error: Throwable) {
        waiting?.result?.completeExceptionally(error)
        abandoned?.result?.completeExceptionally(error)
        abandoned = null
    }
}

/**
 * Pouští GATT operace jednu po druhé a každou spojí s jejím callbackem ([GattOpSlot]).
 *
 * - Operace bez callbacku do [timeoutMs] znamená, že spojení přestalo odpovídat: ohlásí se [onStuck] (klient spojení
 *   ukončí) a nic dalšího se po něm nepošle. Kdyby se pokračovalo, opožděný callback by se nedal odlišit od odpovědi
 *   na další operaci stejného druhu. Výjimka je žádost o MTU: odmítnutí ani mlčení není chyba a další žádost o MTU
 *   po ní nepřijde.
 * - Operace, kterou volající zrušil uprostřed (zrušená korutina, časový limit o úroveň výš), svůj callback ještě
 *   dostane; další operace na něj počká, stejně jako by Android další operaci do té doby odmítl.
 */
internal class GattOpRunner(
    private val timeoutMs: Long,
    private val isClosed: () -> Boolean,
    private val onStuck: (BleException) -> Unit,
) {
    val slot = GattOpSlot()
    private val mutex = Mutex()

    /** @param start zahájí operaci v Androidu; `false` = systém ji odmítl a žádný callback nepřijde. */
    suspend fun run(kind: GattOpKind, target: UUID? = null, start: () -> Boolean): Any? = mutex.withLock {
        settleAbandoned()
        val d = slot.begin(kind, target)
        var accepted = false
        try {
            // Po odpojení by operace jen čekala na vypršení; odpojení během čekání ji ukončí přes slot.fail().
            if (isClosed()) throw BleException(CLOSED)
            if (!start()) throw BleException(tr("Bluetooth operaci odmítl systém", "The system refused the Bluetooth operation"))
            accepted = true
            // Vypršení je chyba spojení, ne zrušení korutiny: jinak by synchronizace skončila mlčky bez hlášení.
            val done = withTimeoutOrNull(timeoutMs) { listOf(d.await()) } ?: throw stuck(kind != GattOpKind.REQUEST_MTU)
            done.single()
        } finally {
            slot.end(d, callbackOwed = accepted && kind != GattOpKind.REQUEST_MTU)
        }
    }

    private suspend fun settleAbandoned() {
        val owed = slot.owed() ?: return
        val came = withTimeoutOrNull(timeoutMs) { runCatchingCancellable { owed.await() } } != null
        if (!came) {
            slot.forgetOwed()
            stuck(endConnection = true)
        }
    }

    private fun stuck(endConnection: Boolean): BleException {
        val error = BleException(tr(
            "Zařízení neodpovědělo na Bluetooth operaci (${timeoutMs / MS_PER_S} s)",
            "The device did not answer the Bluetooth operation (${timeoutMs / MS_PER_S} s)",
        ))
        if (endConnection) onStuck(error)
        return error
    }

    private companion object {
        val CLOSED get() = tr("Spojení ukončeno", "Connection ended")
        const val MS_PER_S = 1000
    }
}
