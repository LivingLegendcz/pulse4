package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/**
 * Starší dny, které uložení sdílení jednomu příjemci hned zpřístupní ([from] až [to] včetně, vše před dneškem).
 * [untilYesterday] říká, že rozsah končí včerejškem toho „dnes“, ze kterého byl spočítán; text potvrzení se tak
 * nemusí ptát hodin znovu (a jinak, než jak se ptal výpočet).
 */
data class RevealedHistory(val recipient: String, val from: LocalDate, val to: LocalDate, val untilYesterday: Boolean) {
    val days: Long get() = ChronoUnit.DAYS.between(from, to) + 1
}

/**
 * Rozsah historie určuje grant (jeho začátek), ne okamžik, kdy do něj příjemce přibyl. Kdo je přidán později, dostane
 * vše od začátku grantu. Potvrzovací dialogy to proto musí ukázat u každého příjemce, který nově něco uvidí.
 */
object HistoryDisclosure {
    fun revealed(scope: TimeScope?, recipients: Collection<String>, today: LocalDate): List<RevealedHistory> {
        val from = scope?.from?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
        val yesterday = today.minusDays(1)
        val end = scope?.to?.takeIf { scope.kind == TimeScope.Kind.ONCE }
            ?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
        val to = if (end != null && end.isBefore(yesterday)) end else yesterday
        return if (from == null || from.isAfter(to)) emptyList() else recipients.sorted().map { RevealedHistory(it, from, to, untilYesterday = to == yesterday) }
    }
}
