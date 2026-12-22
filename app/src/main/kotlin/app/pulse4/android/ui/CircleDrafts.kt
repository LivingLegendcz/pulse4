package app.pulse4.android.ui

/**
 * Založení kruhu z dialogu „Nový kruh“ právě jednou (H2-12).
 *
 * ID kruhu vzniká s dialogem a je v jeho uloženém stavu, takže ho zná i dialog obnovený po otočení obrazovky. Zakládání,
 * které tou dobou běželo, doběhne, ale původní obrazovka se o něm už nedozví; obnovený dialog proto zakládání spustí
 * znovu se stejným ID. Druhý pokus počká na první a najde jeho kruh: nevznikne druhý kruh se stejným jménem a rodiči
 * nejde druhá žádost. Dřív ID vznikalo až při klepnutí, takže každý další pokus zakládal nový kruh.
 */
internal object CircleDrafts {
    private val lock = Any()

    /**
     * @param existing kruh s tímto ID, pokud ho už dřívější pokus založil
     * @param create založí kruh s tímto ID a rozešle ho členům
     * @param afterwards krok po založení, který se smí opakovat (žádost dítěte rodiči se pro stejný kruh nezdvojí)
     */
    fun <T : Any> once(id: String, existing: (String) -> T?, create: (String) -> T, afterwards: (T) -> Unit = {}): T =
        synchronized(lock) { (existing(id) ?: create(id)).also(afterwards) }
}
