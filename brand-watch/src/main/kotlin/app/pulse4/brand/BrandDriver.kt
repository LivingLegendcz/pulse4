package app.pulse4.brand

import app.pulse4.domain.Provider
import java.time.LocalDate
import kotlinx.serialization.Serializable

/** Značky hodinek, které používají společnou část. Předpona ID aktivit je v [app.pulse4.domain.ActivityCopies]. */
enum class SourceBrand(val provider: Provider, val title: String) {
    POLAR(Provider.POLAR_DIRECT, "Polar"),
    COROS(Provider.COROS, "Coros"),
    SUUNTO(Provider.SUUNTO_DIRECT, "Suunto"),
}

/** Přes co se značka čte. Podle toho se žádá o oprávnění a plánuje čtení na pozadí. */
enum class BrandLink { BLUETOOTH, ACCOUNT }

/** Přidané hodinky nebo účet. [id] stačí k novému spojení, [name] uvidí uživatel. */
@Serializable
data class BrandSource(val id: String, val name: String)

enum class BrandProblem {
    /** Hodinky se neozvaly. Na pozadí se nehlásí, mimo dosah jsou běžně. */
    NOT_FOUND,

    /** Párování nebo přihlášení chybí či přestalo platit a musí ho obnovit uživatel. */
    SIGN_IN,

    /** Hodinky teď data nevydají, typicky při tréninku. */
    BUSY,

    /** Tento model čtení neumí. */
    UNSUPPORTED,
    FAILED,
}

/** Očekávané selhání. [message] jde jen do diagnostiky a nesmí nést klíč, sériové číslo ani naměřené hodnoty. */
class BrandException(val problem: BrandProblem, message: String, cause: Throwable? = null) : Exception(message, cause)

/** Vlastní stav ovladače mezi čteními, v telefonu zašifrovaný. Odebráním zdroje zmizí. */
interface BrandMemory {
    fun get(name: String): ByteArray?
    fun put(name: String, value: ByteArray?)
}

/** První přidání na přání uživatele. */
class BrandConnect(
    val memory: BrandMemory,
    /** Nabídne nalezené hodinky. Jediné vrátí rovnou, `null` = uživatel nevybral. */
    val choose: suspend (List<BrandSource>) -> BrandSource?,
)

class BrandRead(
    /** Uživatel čeká u obrazovky; jen tehdy se smí párovat nebo přihlašovat. */
    val interactive: Boolean,
    val zone: String,
    val today: LocalDate,
    /** První den, který se má číst; při prvním čtení o [BrandDriver.firstDays] zpět, potom s krátkým přesahem. */
    val fromDay: LocalDate,
    val memory: BrandMemory,
    /** Trénink s tímto `externalId` už aplikace má, uživatel ho smazal nebo ho přinesl lepší zdroj: nestahovat. */
    val known: (externalId: String) -> Boolean,
    val progress: (BrandProgress) -> Unit,
    /** Uloží hotovou část hned, aby ji přerušené spojení nevzalo. Volat postupně, jak data přicházejí. */
    val store: suspend (BrandWatchData) -> Unit,
)

/** Postup stahování tréninků. */
data class BrandProgress(val done: Int, val total: Int)

/** Čtení jedné značky. Volání se nikdy nepřekrývají. */
interface BrandDriver {
    val brand: SourceBrand
    val link: BrandLink
    val firstDays: Int get() = DEFAULT_FIRST_DAYS

    /** Nejmenší odstup samovolných čtení. */
    val spacingMs: Long get() = DEFAULT_SPACING_MS

    /** Najde hodinky nebo přihlásí účet. Vrací `null`, když to uživatel zrušil. */
    suspend fun connect(how: BrandConnect): BrandSource?

    /** Přečte nová data. Návrat bez výjimky znamená, že dny od [BrandRead.fromDay] jsou načtené. */
    suspend fun read(source: BrandSource, how: BrandRead)

    /** Zneplatní přístup u výrobce, pokud to jde. Zdroj se odebere i po chybě. */
    suspend fun disconnect(source: BrandSource, memory: BrandMemory) = Unit

    companion object {
        const val DEFAULT_FIRST_DAYS = 14
        const val DEFAULT_SPACING_MS = 15 * 60_000L
    }
}
