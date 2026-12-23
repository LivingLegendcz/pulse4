package app.pulse4.ui

import java.text.Normalizer

/**
 * Ninth audit (11, 13, 14, 39): how a person is named when the name was chosen by somebody else.
 *
 * A name this phone's user gave to a contact is the user's own word. Every other name came over the network: a circle
 * member picked it when it paired with the circle's admin, an admin sent it with a member's key, a child's phone put
 * it into a notice for its guardian. Whoever chose it could choose the name of somebody the user trusts. So such a
 * name is never shown like a contact's: the screen says where it comes from ([Given]), and where the person has to
 * tell two identities apart, or the name looks like one of the user's own contacts ([Given.lookalike]), it shows the
 * start of the address too. The words around the name are the app's (string resources); this file only decides.
 */
object GivenNames {
    /** How much of an address is shown next to a name. */
    const val SHORT_ID_CHARS = 8

    sealed interface Label {
        val id: String
    }

    /** One of this phone's own contacts, under the name the user keeps it under. */
    data class Own(override val id: String, val name: String) : Label

    /** Not a contact here; [name] was chosen by somebody else. [lookalike]: it reads like the name of an own contact. */
    data class Given(override val id: String, val name: String, val lookalike: Boolean) : Label {
        val shortId: String get() = shortId(id)
    }

    /** Not a contact here and nobody gave a name: only the address can be shown. */
    data class Unknown(override val id: String) : Label {
        val shortId: String get() = shortId(id)
    }

    fun shortId(id: String): String = id.take(SHORT_ID_CHARS)

    /**
     * [ownNames]: this phone's contacts by address (a contact with a blank name is still a contact). [given]: the name
     * that came from elsewhere, shown as one short line ([IncomingRequestPlanner.displayLine]).
     */
    fun label(id: String, ownNames: Map<String, String?>, given: String?): Label {
        val name = IncomingRequestPlanner.displayLine(given)
        return when {
            id in ownNames -> ownNames[id]?.trim()?.takeIf { it.isNotEmpty() }?.let { Own(id, it) } ?: Unknown(id)
            name == null -> Unknown(id)
            else -> Given(
                id,
                name,
                lookalike = mixedScripts(name) ||
                    ownNames.any { (other, own) -> other != id && own != null && sameLooking(own, name) },
            )
        }
    }

    /**
     * Do two names read the same to a person? Case, accents, spaces and punctuation do not tell them apart
     * ("Máma" and "mama."), and neither do signs that cannot be seen.
     */
    fun sameLooking(a: String, b: String): Boolean {
        val x = skeleton(a)
        return x.isNotEmpty() && x == skeleton(b)
    }

    /**
     * Audit 2026-12-23 (10, finding 19): letters of two scripts in one name ("Mаma" with a Cyrillic "а") are how a
     * name is made to read like another one; nobody names a person like that. Such a name always shows the address.
     */
    fun mixedScripts(s: String): Boolean {
        val scripts = HashSet<Character.UnicodeScript>()
        var i = 0
        while (i < s.length) {
            val cp = s.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isLetter(cp)) continue
            val script = Character.UnicodeScript.of(cp)
            if (script != Character.UnicodeScript.COMMON && script != Character.UnicodeScript.INHERITED) scripts += script
        }
        return scripts.size > 1
    }

    private fun skeleton(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKD).filter { it.isLetterOrDigit() }.lowercase()
            .map { CONFUSABLES[it] ?: it }.joinToString("")

    /**
     * Audit 2026-12-23 (10, finding 19): Cyrillic and Greek letters that look like Latin ones, so a name written all
     * in the other script ("Мата" for "Mama") still reads as the same name.
     */
    private val CONFUSABLES: Map<Char, Char> = mapOf(
        'а' to 'a', 'в' to 'b', 'е' to 'e', 'ё' to 'e', 'к' to 'k', 'м' to 'm', 'н' to 'h', 'о' to 'o', 'р' to 'p',
        'с' to 'c', 'т' to 't', 'у' to 'y', 'х' to 'x', 'і' to 'i', 'ї' to 'i', 'ј' to 'j', 'ѕ' to 's', 'һ' to 'h',
        'ԁ' to 'd', 'ԛ' to 'q', 'ԝ' to 'w', 'ӏ' to 'l', 'ь' to 'b',
        'α' to 'a', 'β' to 'b', 'ε' to 'e', 'η' to 'n', 'ι' to 'i', 'κ' to 'k', 'μ' to 'u', 'ν' to 'v', 'ο' to 'o',
        'ρ' to 'p', 'τ' to 't', 'υ' to 'u', 'χ' to 'x', 'ω' to 'w',
    )
}
