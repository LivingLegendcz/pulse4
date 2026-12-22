package app.pulse4.android.ui

import app.pulse4.android.data.Settings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer

/**
 * Založení kruhu z dialogu „Nový kruh“ právě jednou (H2-12).
 *
 * Dialog přežívá otočení obrazovky i ukončení aplikace na pozadí, a to i s příznakem, že se kruh zakládá. Zakládání,
 * které tou dobou běželo, doběhne, ale původní obrazovka se o něm už nedozví; obnovený dialog proto zakládání spustí
 * znovu. Druhý pokus počká na první a dostane jeho kruh: nevznikne druhý kruh se stejným jménem a rodiči nejde druhá
 * žádost. Dřív každý další pokus zakládal nový kruh.
 *
 * Označení kruhu určuje ten, kdo ho zakládá (může být svázané s identitou zakladatele), ne dialog. Který kruh patří
 * ke kterému rozpracovanému dialogu, se proto zapisuje do nastavení telefonu ([KEY]): jen náhodné označení dialogu
 * a označení kruhu, pro několik posledních dialogů. Do zálohy se nepřenáší.
 *
 * @param load uložený zápis, pokud nějaký je
 * @param save uloží nový zápis
 */
internal class CircleDrafts(private val load: () -> String?, private val save: (String) -> Unit) {
    constructor(settings: Settings) : this({ settings.getRaw(KEY) }, { settings.put(KEY, it) })

    /**
     * @param draft označení rozpracovaného dialogu; je v jeho uloženém stavu, takže ho zná i obnovený dialog
     * @param find kruh s daným označením, pokud (ještě) existuje
     * @param create založí kruh a rozešle ho členům
     * @param idOf označení založeného kruhu
     * @param afterwards krok po založení, který se smí opakovat (žádost dítěte rodiči se pro stejný kruh nezdvojí)
     */
    fun <T : Any> once(draft: String, find: (String) -> T?, create: () -> T, idOf: (T) -> String, afterwards: (T) -> Unit = {}): T =
        synchronized(lock) {
            val circle = made()[draft]?.let(find) ?: create().also { remember(draft, idOf(it)) }
            circle.also(afterwards)
        }

    /** Označení dialogu -> označení kruhu, který pro něj už vznikl; od nejstaršího. Nečitelný zápis je prázdný. */
    private fun made(): Map<String, String> =
        load()?.let { stored -> runCatchingCancellable { Wire.json.decodeFromString(PAIRS, stored) }.getOrNull() }.orEmpty()

    private fun remember(draft: String, id: String) {
        val latest = (made() - draft).entries.map { it.key to it.value } + (draft to id)
        save(Wire.json.encodeToString(PAIRS, latest.takeLast(MAX_REMEMBERED).toMap()))
    }

    companion object {
        /** Nastavení telefonu se zápisem; neobsahuje žádné osobní údaje ani adresy lidí. */
        const val KEY = "circles.drafts"
        private const val MAX_REMEMBERED = 8
        private val PAIRS = MapSerializer(String.serializer(), String.serializer())

        /** Společný pro všechny instance: dva pokusy téhož procesu jdou vždy po sobě. */
        private val lock = Any()
    }
}
