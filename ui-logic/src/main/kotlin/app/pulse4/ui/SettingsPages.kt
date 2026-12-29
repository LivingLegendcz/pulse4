package app.pulse4.ui

import app.pulse4.provider.PARTIAL_PREFIX
import app.pulse4.provider.ProviderError
import java.text.Normalizer
import java.util.Locale

/** Skupiny v přehledu Nastavení v pořadí zobrazení. */
enum class SettingsGroup { SOURCES, SHARING, PRIVACY, APP }

/**
 * Stránky Nastavení v pořadí zobrazení. [OVERVIEW] je seznam všech ostatních a do žádné skupiny nepatří.
 * Každá značka má jednu stránku pro účet i zařízení; co na značce nezávisí (ruční zápis váhy), má vlastní.
 *
 * @param legacyTab číslo dřívější záložky; trasy `settings/5` nesou i oznámení zobrazená před aktualizací aplikace
 */
enum class SettingsPage(val group: SettingsGroup?, private val legacyTab: Int? = null) {
    OVERVIEW(null, legacyTab = 2),
    GARMIN(SettingsGroup.SOURCES),
    WITHINGS(SettingsGroup.SOURCES),
    HEALTH_CONNECT(SettingsGroup.SOURCES),
    WEIGHT(SettingsGroup.SOURCES),
    SHARING(SettingsGroup.SHARING, legacyTab = 1),
    CONNECTION(SettingsGroup.SHARING, legacyTab = 3),
    FAMILY(SettingsGroup.SHARING, legacyTab = 5),
    HIDDEN_PLACES(SettingsGroup.PRIVACY),
    BACKUP(SettingsGroup.PRIVACY, legacyTab = 4),
    IDENTITY(SettingsGroup.PRIVACY),
    PROFILE(SettingsGroup.APP),
    DISPLAY(SettingsGroup.APP, legacyTab = 0),
    BACKGROUND(SettingsGroup.APP),
    ABOUT(SettingsGroup.APP),
    DIAGNOSTICS(SettingsGroup.APP, legacyTab = 6);

    /** Trasa navigace, která otevře přímo tuhle stránku. */
    val route: String get() = "settings/${name.lowercase(Locale.ROOT)}"

    /** Stránka, která se opravdu ukáže: Diagnostika jen se zapnutými experimentálními nástroji, jinak přehled. */
    fun shown(diagnosticsShown: Boolean): SettingsPage = if (this == DIAGNOSTICS && !diagnosticsShown) OVERVIEW else this

    companion object {
        /** Stránka z argumentu trasy `settings/{page}`: jméno, nebo číslo dřívější záložky; neznámý otevře přehled. */
        fun fromRoute(arg: String?): SettingsPage =
            entries.firstOrNull { it.name.equals(arg, ignoreCase = true) || (it.legacyTab != null && it.legacyTab.toString() == arg) } ?: OVERVIEW

        fun of(group: SettingsGroup, diagnosticsShown: Boolean): List<SettingsPage> =
            entries.filter { it.group == group && it.shown(diagnosticsShown) == it }
    }
}

/** Kde uživatel v Nastavení je: stránka a jestli ji otevřela přímo jiná obrazovka nebo oznámení. */
data class SettingsPlace(val page: SettingsPage, val direct: Boolean) {
    /**
     * Systémové „zpět“ vrací na přehled jen ze stránky otevřené z přehledu. Přímo otevřená stránka (z oznámení, z Dnes)
     * a přehled „zpět“ nechají být, takže se odejde z Nastavení tam, odkud uživatel přišel.
     */
    fun backGoesToOverview(diagnosticsShown: Boolean): Boolean = !direct && page.shown(diagnosticsShown) != SettingsPage.OVERVIEW

    companion object {
        fun opened(page: SettingsPage) = SettingsPlace(page, direct = page != SettingsPage.OVERVIEW)
    }
}

/** Hledání v Nastavení: bez ohledu na velikost písmen a diakritiku, každé slovo dotazu musí v položce být. */
object SettingsSearch {
    data class Hit(val page: SettingsPage, val label: String)

    /** @param items názvy jednotlivých voleb každé stránky; první je název stránky samotné */
    fun find(query: String, items: Map<SettingsPage, List<String>>): List<Hit> {
        val words = fold(query).split(' ').filter { it.isNotBlank() }
        if (words.isEmpty()) return emptyList()
        return items.flatMap { (page, labels) ->
            labels.filter { label -> fold(label).let { text -> words.all { it in text } } }.map { Hit(page, it) }
        }
    }

    private fun fold(text: String): String =
        Normalizer.normalize(text, Normalizer.Form.NFD).replace(Regex("\\p{M}+"), "").lowercase(Locale.ROOT)
}

/** Stav zdroje dat na jeden řádek v přehledu i na stránce zdroje. */
enum class SourceHealth {
    OFF, SIGN_IN_AGAIN, FAILED, WAITING, OFFLINE, OK;

    val needsAttention: Boolean get() = this == SIGN_IN_AGAIN || this == FAILED

    companion object {
        /** [errors] jsou kódy chyb oblastí; samotný výpadek sítě po dřívějším úspěchu není závada, doplní se příště. */
        fun of(connected: Boolean, signInExpired: Boolean, errors: List<String>, lastSuccessMs: Long?): SourceHealth = when {
            signInExpired -> SIGN_IN_AGAIN
            !connected -> OFF
            errors.isNotEmpty() && lastSuccessMs != null && errors.all(::onlyNetwork) -> OFFLINE
            errors.isNotEmpty() -> FAILED
            lastSuccessMs == null -> WAITING
            else -> OK
        }

        /** Chybu způsobila jen síť; u částečného stažení to musí platit pro všechny chybějící metriky. */
        fun onlyNetwork(errorCode: String): Boolean =
            errorCode.removePrefix(PARTIAL_PREFIX).split(',').all { it.substringAfter('=') == ProviderError.NETWORK_CODE }
    }
}
