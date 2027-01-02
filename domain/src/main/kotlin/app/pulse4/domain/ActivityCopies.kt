package app.pulse4.domain

/**
 * Tentýž trénink může přijít z více zdrojů. Poznají se podle předpony čísla aktivity a zůstane ten s vyšším pořadím:
 * soubor z hodinek a účet Garmin (i ručně přidaný soubor) před hodinkami dalších značek, ty před Health Connect.
 */
object ActivityCopies {
    const val HEALTH_CONNECT = "hc-"

    /** Od nejslabšího; pořadí odpovídá [DailySources.PROVIDER_ORDER] odzadu. */
    private val WEAKER = listOf(
        HEALTH_CONNECT to Provider.HEALTH_CONNECT,
        "suunto-" to Provider.SUUNTO_DIRECT,
        "polar-" to Provider.POLAR_DIRECT,
        "coros-" to Provider.COROS,
    )

    fun prefix(provider: Provider): String = WEAKER.first { it.second == provider }.first

    fun rank(activityId: String): Int = WEAKER.indexOfFirst { activityId.startsWith(it.first) }.let { if (it < 0) WEAKER.size else it }

    /** Zdroj, jehož čísla ani časy nejsou z Garminu: kopie se pozná podle překryvu, ne podle stejného začátku. */
    fun isOtherSource(activityId: String): Boolean = rank(activityId) < WEAKER.size

    fun isBrand(activityId: String): Boolean = isOtherSource(activityId) && !activityId.startsWith(HEALTH_CONNECT)
}
