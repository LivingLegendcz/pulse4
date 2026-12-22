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
            else -> Given(id, name, lookalike = ownNames.any { (other, own) -> other != id && own != null && sameLooking(own, name) })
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

    private fun skeleton(s: String): String =
        Normalizer.normalize(s, Normalizer.Form.NFKD).filter { it.isLetterOrDigit() }.lowercase()
}
