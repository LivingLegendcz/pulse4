package app.pulse4.android.ui

import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.setValue
import app.pulse4.sync.RelayAddress
import app.pulse4.sync.ScannedRelay
import app.pulse4.ui.ListedRelay
import app.pulse4.ui.RelayQuestion

/** Stránka výběru propojovacího serveru. */
internal enum class RelayPage { WHERE, SAME, DIFFERENT, ASK_PARENT, SOURCES, DIRECTORY, OWN, CONFIRM, MAILBOX, DONE }

/**
 * Rozpracovaný výběr propojovacího serveru: stránka, kontakt, jeho server a co uživatel zatím vybral nebo napsal.
 * Přežije otočení obrazovky ([Saver]), včetně načteného adresáře, aby se nestahoval znovu.
 *
 * @param contactName kontakt, po jehož uložení se aplikace ptá; `null` při změně z Kruhů nebo Nastavení
 * @param offered server z párovacího kódu kontaktu
 * @param contactId adresa kontaktu [contactName]; se [first] = [RelayPage.SOURCES] se vybraný server jen nabídne jemu
 */
@Stable
internal class RelayChoiceEntry(val first: RelayPage, val contactName: String? = null, val offered: RelayAddress? = null, val contactId: String? = null, page: RelayPage = first) {
    val offering: Boolean get() = contactId != null && first == RelayPage.SOURCES

    var page by mutableStateOf(page)
        private set

    /** Vybraný server, který čeká na ověření; nic předvybraného tu nikdy není. */
    var picked by mutableStateOf<ScannedRelay?>(null)
        private set
    var ownHost by mutableStateOf("")
    var ownPort by mutableStateOf(RelayAddress.DEFAULT_PORT.toString())
    var ownMailbox by mutableStateOf("")
    var filter by mutableStateOf("")

    /** Načtený adresář; `null`, dokud se nenačetl. */
    var listed by mutableStateOf<List<ListedRelay>?>(null)

    /** Server odpověděl rámcem Reticula (jinak jen drží spojení); určuje text na stránce [RelayPage.DONE]. */
    var confirmedReticulum by mutableStateOf(false)
        private set

    /** Proč se poslední server nebo volba neuložily; zmizí s jiným serverem i stránkou. */
    var problem by mutableStateOf<String?>(null)

    fun open(next: RelayPage) {
        problem = null
        if (next == RelayPage.SOURCES || next == RelayPage.DIRECTORY) picked = null
        page = next
    }

    fun pick(relay: ScannedRelay) {
        problem = null
        picked = relay
    }

    /** Server z QR kódu: ukáže se a čeká na potvrzení. */
    fun scanned(relay: ScannedRelay) {
        problem = null
        picked = relay
        page = RelayPage.CONFIRM
    }

    /** Server z ručně zadané adresy; `null`, když adresa nebo port neplatí. Do pole adresy jde vložit i `server:port`. */
    fun ownAddress(): RelayAddress? {
        val pasted = ownHost.trim().takeIf { it.count { c -> c == ':' } == 1 }?.let(RelayAddress::parse)
        return pasted ?: ownPort.toIntOrNull()?.let { RelayAddress.of(ownHost, it) }
    }

    /** Server je uložený; bez vlastní schránky ([needsMailbox]) ještě přijde na řadu ona. */
    fun done(reticulum: Boolean = confirmedReticulum, needsMailbox: Boolean = false) {
        confirmedReticulum = reticulum
        problem = null
        page = if (needsMailbox) RelayPage.MAILBOX else RelayPage.DONE
    }

    /** O stránku zpět; `false` na první stránce (tam panel zavírá volající) a po uložení. */
    fun back(): Boolean {
        val target = when (page) {
            first, RelayPage.DONE, RelayPage.MAILBOX -> return false
            RelayPage.DIRECTORY, RelayPage.OWN, RelayPage.CONFIRM -> RelayPage.SOURCES
            else -> first
        }
        open(target)
        return true
    }

    companion object {
        /** Začátek výběru po uložení kontaktu; `null`, když se není na co ptát. */
        fun forQuestion(question: RelayQuestion, contactName: String, offered: RelayAddress?, contactId: String? = null): RelayChoiceEntry? = when (question) {
            RelayQuestion.NONE -> null
            RelayQuestion.WHERE -> RelayChoiceEntry(RelayPage.WHERE, contactName)
            RelayQuestion.USE_SAME -> RelayChoiceEntry(RelayPage.SAME, contactName, offered)
            RelayQuestion.DIFFERENT -> RelayChoiceEntry(RelayPage.DIFFERENT, contactName, offered, contactId)
            RelayQuestion.ASK_PARENT -> RelayChoiceEntry(RelayPage.ASK_PARENT, contactName)
        }

        val Saver: Saver<RelayChoiceEntry?, Any> = listSaver(
            save = { entry ->
                if (entry == null) {
                    emptyList()
                } else {
                    listOf(
                        entry.first.name, entry.contactName, entry.offered?.toString(), entry.contactId, entry.page.name,
                        entry.picked?.address?.toString(), entry.picked?.mailbox, entry.ownHost, entry.ownPort, entry.filter,
                        entry.listed?.let { rows -> ArrayList(rows.flatMap { listOf(it.name, it.address.toString()) }) }, entry.confirmedReticulum, entry.problem, entry.ownMailbox,
                    )
                }
            },
            restore = ::restore,
        )

        private fun restore(saved: List<Any?>): RelayChoiceEntry? {
            if (saved.isEmpty()) return null
            val text = { index: Int -> saved[index] as String? }
            val address = { index: Int -> text(index)?.let(RelayAddress::parse) }
            var next = 0
            val first = RelayPage.valueOf(text(next++)!!)
            val contact = text(next++)
            val offered = address(next++)
            return RelayChoiceEntry(first, contact, offered, text(next++), RelayPage.valueOf(text(next++)!!)).apply {
                val pickedAddress = address(next++)
                val mailbox = text(next++)
                picked = pickedAddress?.let { ScannedRelay(it, mailbox) }
                ownHost = text(next++).orEmpty()
                ownPort = text(next++).orEmpty()
                filter = text(next++).orEmpty()
                listed = (saved[next++] as List<*>?)?.chunked(2)?.mapNotNull { (name, at) ->
                    RelayAddress.parse(at as String)?.let { ListedRelay(name as String, it) }
                }
                confirmedReticulum = saved[next++] as Boolean
                problem = text(next++)
                ownMailbox = text(next).orEmpty()
            }
        }
    }
}
