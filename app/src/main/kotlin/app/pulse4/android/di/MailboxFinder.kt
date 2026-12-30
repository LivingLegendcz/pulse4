package app.pulse4.android.di

import app.pulse4.android.data.Settings
import app.pulse4.android.reticulum.HeardMailbox
import app.pulse4.sync.ContactMailboxes

/** Schránka, kterou si uživatel může nastavit; [contactName] = používá ji kontakt, `null` = sama se ohlásila v síti. */
data class FoundMailbox(val hash: String, val contactName: String?)

/**
 * Schránky, které jde nabídnout uživateli bez vlastní: ty, které používají jeho kontakty (dají se hned ověřit), a ty,
 * které se samy ohlásily, zatímco byl telefon připojený. Žádná se nenastaví sama.
 */
class MailboxFinder(
    private val settings: Settings,
    /** Jméno kontaktu a jeho schránky. */
    private val ofContacts: () -> List<Pair<String, List<String>>>,
    private val reachable: (hashes: Collection<String>, maxWaitMs: Long) -> List<String>,
    private val heard: () -> List<HeardMailbox>,
    private val apply: () -> Unit,
) {
    /** Nic neposílá: co už je známo. Ohlášené se pamatují i po ukončení aplikace. */
    fun known(): List<FoundMailbox> {
        remember(heard())
        val contacts = ofContacts().flatMap { (name, hashes) -> hashes.map { FoundMailbox(it, name) } }
        return (contacts + stored().map { FoundMailbox(it, null) }).distinctBy { it.hash }
    }

    /** Schránky kontaktů ověří přes server a do [maxWaitMs] čeká, jestli se ohlásí nějaká další. */
    fun search(maxWaitMs: Long): List<FoundMailbox> {
        val deadline = System.currentTimeMillis() + maxWaitMs
        val contacts = known().filter { it.contactName != null }
        // Ohlášenou schránku jde nabídnout hned; na síť se čeká, jen když je co ověřit nebo ještě není nic.
        val answered = if (contacts.isEmpty() && stored().isNotEmpty()) emptySet() else reachable(contacts.map { it.hash }, maxWaitMs).toSet()
        while (answered.isEmpty() && heard().isEmpty() && stored().isEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(POLL_MS)
        return known().filter { it.contactName == null || it.hash in answered }
    }

    fun use(mailbox: FoundMailbox) {
        settings.addMailbox(mailbox.hash, mailbox.contactName)
        settings.put(KEY, "")
        apply()
    }

    private fun stored(): List<String> = settings.getRaw(KEY).orEmpty().split(' ').filter(ContactMailboxes::isValidHash)

    private fun remember(found: List<HeardMailbox>) {
        val before = stored()
        val next = (found.map { it.hash } + before).distinct().take(MAX_REMEMBERED)
        if (next != before) settings.put(KEY, next.joinToString(" "))
    }

    companion object {
        /** Ohlášené schránky; jen v tomto telefonu, do zálohy nepatří. */
        const val KEY = "mailbox.heard"
        const val SEARCH_MS = 12_000L
        private const val MAX_REMEMBERED = 4
        private const val POLL_MS = 250L
    }
}
