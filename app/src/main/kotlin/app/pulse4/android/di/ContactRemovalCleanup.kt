package app.pulse4.android.di

import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.PendingContactRemoval
import app.pulse4.android.data.PendingContactRemovals
import app.pulse4.sync.OutboxManager

/**
 * Úklid po odebrání kontaktu. Odebrání kontaktu samo zařadí zprávy, které mají protistraně říct, aby smazala
 * přijatá data, že rodinná vazba skončila nebo že se změnilo členství v kruhu. Aby mohly odejít a aby šlo přijmout
 * jejich potvrzení, drží se veřejný klíč odebraného kontaktu ještě nějakou dobu ([PendingContactRemovals]).
 * Kontakt sám už mezi kontakty není: nic dalšího se mu neposílá a jeho data se nepřijímají.
 */
internal class ContactRemovalCleanup(
    private val data: PulseDataAccess,
    private val settings: ShareSettingsAccess,
    private val outbox: OutboxManager,
    /** Zahodí klíč kontaktu v transportní vrstvě; od té chvíle mu nejde nic zašifrovat. */
    private val dropKey: (identity: String) -> Unit,
) {
    /**
     * Kontakt byl právě smazán z kontaktů. Čeká-li na něj ve frontě ještě nějaká zpráva, jeho klíč se podrží;
     * jinak se zahodí hned.
     *
     * @return `true`, pokud úklid pokračuje (klíč zůstává)
     */
    fun begin(contact: ContactRow?, identity: String, nowMs: Long): Boolean {
        val others = load().filterNot { it.identity == identity }
        if (contact == null || !hasOpenMessages(identity)) {
            save(others)
            dropKey(identity)
            return false
        }
        save(
            others + PendingContactRemoval(
                identity = identity,
                publicKeyB64 = contact.publicKeyB64,
                displayName = contact.displayName,
                removedAtMs = nowMs,
                expiresAtMs = nowMs + PendingContactRemovals.KEEP_KEY_MS,
            ),
        )
        return true
    }

    /** Dokončí úklid tam, kde už není co doručit nebo kde vypršela lhůta. Vrací počet dokončených. */
    fun finishDue(nowMs: Long): Int {
        val pending = load()
        if (pending.isEmpty()) return 0
        val keep = pending.filter { removal ->
            when {
                // Kontakt je znovu spárovaný: klíč mu zůstává a úklid tím končí.
                data.contacts().count(removal.identity) > 0 -> false
                nowMs in removal.removedAtMs until removal.expiresAtMs && hasOpenMessages(removal.identity) -> true
                else -> {
                    // Co se nestihlo doručit, už neodejde; evidence odeslaného zůstává, takže po případném novém
                    // spárování se odebrání pošle znovu.
                    outbox.cancelForRecipient(removal.identity)
                    dropKey(removal.identity)
                    false
                }
            }
        }
        if (keep.size != pending.size) save(keep)
        return pending.size - keep.size
    }

    /** Odebrané kontakty, po kterých se ještě uklízí. */
    fun pending(): List<PendingContactRemoval> = load()

    /**
     * Úklid po kontaktu [identity] už běží: mezi kontakty není a jeho klíč se drží kvůli zprávám, které na něj čekají.
     * Opakované odebrání téhož kontaktu pak nemá co dělat. Nové [begin] bez řádku kontaktu by jeho klíč zahodilo
     * a žádosti o odebrání dat ve frontě by už nešlo zašifrovat.
     */
    fun underWay(identity: String): Boolean = data.contacts().count(identity) == 0 && load().any { it.identity == identity }

    private fun hasOpenMessages(identity: String): Boolean = outbox.inFlight().any { it.recipient == identity }

    private fun load(): List<PendingContactRemoval> = PendingContactRemovals.decode(settings.getRaw(PendingContactRemovals.KEY))

    private fun save(removals: List<PendingContactRemoval>) {
        val encoded = PendingContactRemovals.encode(removals)
        if ((settings.getRaw(PendingContactRemovals.KEY) ?: EMPTY) != encoded) settings.put(PendingContactRemovals.KEY, encoded)
    }

    private companion object {
        const val EMPTY = "[]"
    }
}
