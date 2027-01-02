package app.pulse4.android.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.physio.MorningHrvOutcome
import app.pulse4.physio.MorningHrvPhase
import app.pulse4.physio.MorningHrvSnapshot
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Výsledek ranního měření HRV (H2-V02). Přijatý výsledek se uloží hned po vyhodnocení, ne až tlačítkem „Uložit“:
 * odchod z obrazovky (zpět, záložka, zavření aplikace) ho tak nezahodí. Uživatel ho může „Smazat“ a pak případně
 * „Uložit znovu“. Stav drží ViewModel obrazovky, takže přežije i otočení displeje.
 *
 * Stejně se ukládají i další měření z úderů srdce; [T] je jejich přijatý výsledek.
 *
 * Nezávisí na Androidu: ukládání a mazání dostane jako funkce, takže je celý průběh testovatelný v JVM.
 */
class MorningHrvResultKeeper<T : Any>(
    private val record: (T) -> MetricObservation,
    private val save: suspend (MetricObservation) -> Unit,
    private val delete: suspend (String) -> Unit,
) {
    enum class Status { NONE, SAVING, SAVED, FAILED, DELETED }

    data class State(val status: Status = Status.NONE, val savedId: String? = null)

    private val lock = Mutex()
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    /** Výsledek, ke kterému patří [state]; stejný výsledek se podruhé neukládá. */
    private var current: T? = null

    /** Volá se s každým snímkem měření; `null` (nový běh, zrušení nebo nevyhodnotitelné měření) stav vynuluje. */
    suspend fun onResult(accepted: T?) = lock.withLock {
        when {
            accepted == null -> {
                current = null
                _state.value = State()
            }
            accepted == current -> Unit
            else -> {
                current = accepted
                persist(accepted)
            }
        }
    }

    /** „Smazat“: uložené měření se označí jako smazané a pro tento výsledek se už samo neuloží. */
    suspend fun deleteSaved() = lock.withLock {
        val id = _state.value.savedId ?: return@withLock
        if (runCatchingCancellable { delete(id) }.isSuccess) _state.value = State(Status.DELETED)
    }

    /** „Uložit znovu“ po smazání nebo po chybě zápisu. */
    suspend fun saveAgain() = lock.withLock {
        current?.let { persist(it) }
    }

    /**
     * Zápis se nedá zrušit: kdo odejde z obrazovky ve chvíli, kdy měření právě skončilo, zruší obor ViewModelu
     * dřív, než zápis doběhne (nebo než vůbec začne), a tři minuty měření by byly pryč.
     */
    private suspend fun persist(accepted: T) {
        _state.value = State(Status.SAVING)
        val obs = record(accepted)
        val saved = withContext(NonCancellable) { runCatchingCancellable { save(obs) }.isSuccess }
        _state.value = if (saved) State(Status.SAVED, obs.id) else State(Status.FAILED)
    }
}

suspend fun MorningHrvResultKeeper<MorningHrvOutcome.Accepted>.onSnapshot(snap: MorningHrvSnapshot?) =
    onResult((snap?.outcome as? MorningHrvOutcome.Accepted)?.takeIf { snap.phase == MorningHrvPhase.FINISHED })
