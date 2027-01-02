package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.IntroductionService
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.unchecked
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.PLog
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sync.RelayAddress
import app.pulse4.ui.GivenNames
import app.pulse4.ui.RelayChoice
import app.pulse4.ui.RelayQuestion
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Soft = Color(0xFFCBD5E1)
private val Amber = Color(0xFFF59E0B)

/** Řádek na kartě kontaktu; ukazuje se, jen když je koho s kým seznámit (aspoň dva kontakty). */
@Composable
internal fun IntroduceLine(onOpen: () -> Unit) = TextButton(onOpen, Modifier.padding(start = 2.dp, bottom = 4.dp)) {
    Icon(Icons.Outlined.PersonAdd, contentDescription = null, tint = PairingTeal, modifier = Modifier.size(16.dp))
    Text(tr("Seznámit s jiným kontaktem", "Introduce to another contact"), Modifier.padding(start = 6.dp), color = PairingTeal, fontWeight = FontWeight.Bold)
}

/** Prostředník: s kým [who] seznámit a co se přitom pošle. */
@Composable
internal fun IntroducePickDialog(sl: ServiceLocator, who: ContactRow, others: List<ContactRow>, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var picked by rememberSaveable { mutableStateOf<String?>(null) }
    var problem by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    val old by io(others) { (others + who).filter { sl.introductions.needsUpdate(it.identity) }.map { it.identity }.toSet() }
    val outdated = old.orEmpty()
    val ask = {
        busy = true
        scope.launch {
            val started = withContext(Dispatchers.IO) {
                runCatchingCancellable { sl.introductions.start(who.identity, checkNotNull(picked)) }
                    .onFailure { e -> PLog.w("Introductions", e) { "An introduction could not start" } }.getOrDefault(false)
            }
            busy = false
            if (started) onDismiss() else problem = tr("Nejde to. Možná se na totéž už čeká.", "This did not work. You may already be waiting for the same introduction.")
        }
        Unit
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Soft,
        title = { Text(tr("S kým se má ${who.displayName} seznámit?", "Who should ${who.displayName} meet?"), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (who.identity in outdated) Body(updateFirst(who.displayName), Amber)
                others.forEach { c ->
                    val usable = c.identity !in outdated && who.identity !in outdated
                    Row(Modifier.fillMaxWidth().clickable(enabled = usable) { picked = c.identity }, verticalAlignment = Alignment.CenterVertically) {
                        RadioButton(picked == c.identity, { picked = c.identity }, enabled = usable)
                        Column {
                            Text(c.displayName, style = MaterialTheme.typography.bodyLarge, color = if (usable) Color.White else PairingMuted)
                            if (c.identity in outdated) Body(updateFirst(c.displayName), Amber)
                        }
                    }
                }
                Heading(tr("Nejdřív se zeptáme obou", "Both are asked first"))
                Body(tr("Každý zatím uvidí jen jméno toho druhého. Kontakt dostanou, až budou oba souhlasit.", "For now each sees only the other's name. They get the contact once both agree."))
                Heading(tr("Zdravotní data se neposílají", "No health data is sent"))
                Body(tr("Ani vaše, ani jejich. Co si budou posílat, si potom nastaví sami.", "Neither yours nor theirs. They decide later what to send each other."))
                Button(ask, Modifier.fillMaxWidth(), enabled = picked != null && !busy) { Text(tr("Zeptat se obou", "Ask both"), fontWeight = FontWeight.Bold) }
                problem?.let { Body(it, Amber) }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text(tr("Zrušit", "Cancel"), color = PairingMuted) } },
    )
}

private fun updateFirst(name: String) = tr("$name má starší verzi Pulse4, která seznámení ještě neumí.", "$name has an older version of Pulse4 that cannot do introductions yet.")

/** V Kruzích: žádosti o seznámení a seznámení, která vede tento telefon. */
@Composable
internal fun IntroductionCards(sl: ServiceLocator, contacts: List<ContactRow>, modifier: Modifier = Modifier) {
    val state by rememberFlow(IntroductionService.State()) { sl.introductions.state }
    val scope = rememberCoroutineScope()
    val names = contacts.associate { it.identity to it.displayName }
    val asked = state.waiting.filter { it.by in names }
    val mine = state.mine.filter { it.first in names && it.second in names }
    if (asked.isEmpty() && mine.isEmpty()) return
    fun act(action: () -> Unit) {
        scope.launch {
            withContext(Dispatchers.IO) {
                runCatchingCancellable(action).onFailure { e -> PLog.w("Introductions", e) { "An introduction step failed" } }
                sl.requestNotifier.reconcileSoon()
            }
        }
    }
    Column(modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        asked.forEach { a ->
            val twin = contacts.any { GivenNames.sameLooking(it.displayName, a.name) }
            RequestCard(names.getValue(a.by), a.name, twin, onAgree = { act { sl.introductions.agree(a.ref) } }, onDecline = { act { sl.introductions.decline(a.ref) } })
        }
        mine.forEach { m -> ProgressCard(names.getValue(m.first), names.getValue(m.second), m.done) { act { sl.introductions.cancel(m.ref) } } }
    }
}

/** Kdo už odpověděl a kdo odmítl, se prostředníkovi záměrně neukazuje. */
@Composable
private fun ProgressCard(first: String, second: String, done: Boolean, onEnd: () -> Unit) = IntroCard(
    Icons.Outlined.PersonAdd, tr("Seznámení: $first a $second", "Introduction: $first and $second"),
) {
    if (done) {
        Body(tr("Hotovo. Oba souhlasili a kontakt na toho druhého jim odchází.", "Done. Both agreed and are getting each other's contact."))
    } else {
        Body(tr("Čeká se, až budou oba souhlasit. Když se to nestane do 30 dnů, seznámení samo skončí.", "Waiting until both agree. If that does not happen within 30 days, the introduction ends by itself."))
    }
    TextButton(onEnd) { Text(if (done) tr("Skrýt", "Hide") else tr("Zrušit seznámení", "Cancel the introduction"), color = PairingMuted) }
}

/** Souhlas předem: klíč ani kontrolní kód protějšku tu ještě není. */
@Composable
private fun RequestCard(by: String, other: String, sameName: Boolean, onAgree: () -> Unit, onDecline: () -> Unit) = IntroCard(
    Icons.Outlined.PersonAdd, tr("Nový kontakt: $other", "New contact: $other"),
) {
    Body(tr("Seznámit vás chce $by. Když budete oba souhlasit, uložíte se navzájem do kontaktů.", "$by wants to introduce you. If you both agree, you are saved in each other's contacts."))
    if (sameName) Body(tr("Kontakt s tímto jménem už máte. Může jít o někoho jiného.", "You already have a contact with this name. This may be somebody else."), Amber)
    Heading(tr("Co $other dostane", "What $other gets"))
    Body(tr("Vaše jméno, párovací kód a adresu serveru a schránky. Žádná zdravotní data.", "Your name, pairing code, and server and mailbox address. No health data."))
    FitColumns(Modifier.fillMaxWidth()) {
        OutlinedButton(onDecline, Modifier.fillMaxWidth()) { Text(tr("Odmítnout", "Decline"), color = Color(0xFFF43F5E)) }
        Button(onAgree, Modifier.fillMaxWidth()) { Text(tr("Souhlasím", "I agree"), fontWeight = FontWeight.Bold) }
    }
    ButtonNote(tr("Odmítnutí nikomu neoznámíme, seznámení jen samo skončí.", "Nobody is told that you declined, the introduction just ends by itself."))
}

/** U kontaktu, dokud s ním uživatel neporovná kontrolní kód napřímo; u ověřeného nejvýš nevyřešený server. */
@Composable
internal fun UncheckedContactNotice(sl: ServiceLocator, contact: ContactRow, modifier: Modifier = Modifier) {
    val state by rememberFlow(IntroductionService.State()) { sl.introductions.state }
    if (!contact.unchecked) {
        if (contact.identity in state.origins) Column(modifier) { OtherServerButton(sl, contact, state.origins[contact.identity]?.relay) }
        return
    }
    val scope = rememberCoroutineScope()
    val name = contact.displayName
    val origin = state.origins[contact.identity]
    var asking by rememberSaveable(contact.identity) { mutableStateOf(false) }
    Column(modifier) {
        IntroCard(Icons.Outlined.WarningAmber, tr("$name: totožnost zatím neověřená", "$name: identity not checked yet"), Amber) {
            val by = origin?.by ?: tr("někdo jiný", "somebody else")
            Body(tr("Kontakt vám předal: $by. Že je to opravdu $name, zjistíte jen porovnáním kódu.", "This contact was passed on by: $by. Only comparing the code shows that it really is $name."))
            Text(
                tr("Kontrolní kód: ${contact.fingerprint}", "Check code: ${contact.fingerprint}"),
                style = MaterialTheme.typography.labelMedium, fontFamily = JetBrainsMonoFamily, fontWeight = FontWeight.ExtraBold, color = PairingTeal,
            )
            Body(tr("Zavolejte si a kód si přečtěte, nebo se potkejte. $name ho má na kartě Můj QR kód.", "Call each other and read the code out, or meet. $name finds it on the My QR code card."))
            Button({ asking = true }, Modifier.fillMaxWidth()) { Text(tr("Kód souhlasí", "The code matches"), fontWeight = FontWeight.Bold) }
            ButtonNote(tr("Do té doby s tímto kontaktem nejde založit rodinná vazba a před sdílením dat vás upozorníme.", "Until then this contact cannot be used for a family link and you are warned before sharing data."))
            OtherServerButton(sl, contact, origin?.relay)
        }
    }
    if (asking) {
        AlertDialog(
            onDismissRequest = { asking = false },
            title = { Text(tr("Porovnali jste kód napřímo?", "Did you compare the code directly?")) },
            text = { DialogText(tr("Potvrďte to, jen když vám kód řekl přímo $name. Kód přeposlaný tím, kdo vás seznámil, nic nedokazuje.", "Confirm only if $name told you the code directly. A code forwarded by the person who introduced you proves nothing.")) },
            confirmButton = {
                TextButton({
                    asking = false
                    scope.launch {
                        withContext(Dispatchers.IO) {
                            sl.introductions.confirm(contact.identity)
                            sl.requestNotifier.reconcileSoon()
                        }
                    }
                }) { Text(tr("Ano, souhlasí", "Yes, it matches")) }
            },
            dismissButton = { TextButton({ asking = false }) { Text(tr("Zpět", "Back")) } },
        )
    }
}

/** Co je potřeba rozhodnout, když je seznámený kontakt na serveru [offered]. */
internal fun serverQuestion(sl: ServiceLocator, contact: String, offered: RelayAddress): RelayQuestion =
    if (sl.contactServers.serverOf(contact) == offered.toString()) RelayQuestion.NONE else RelayChoice.afterPairing(sl.relaySelection.state(), offered)

/** Seznámený kontakt je na jiném serveru: stejná otázka jako po naskenování jeho kódu, jen na klepnutí. */
@Composable
private fun OtherServerButton(sl: ServiceLocator, contact: ContactRow, relay: String?) {
    val offered = relay?.let(RelayAddress::parse) ?: return
    var entry by rememberSaveable(stateSaver = RelayChoiceEntry.Saver) { mutableStateOf<RelayChoiceEntry?>(null) }
    val question by io(contact.identity to (entry == null)) { serverQuestion(sl, contact.identity, offered) }
    question?.takeIf { it != RelayQuestion.NONE }?.let { q ->
        Body(tr("${contact.displayName} používá jiný server: $relay. Zprávy zatím nemusí docházet.", "${contact.displayName} uses a different server: $relay. Messages may not arrive yet."), Amber)
        OutlinedButton({ entry = RelayChoiceEntry.forQuestion(q, contact.displayName, offered, contact.identity) }, Modifier.fillMaxWidth()) {
            Text(tr("Vyřešit server", "Sort out the server"), color = PairingTeal)
        }
    }
    entry?.let { RelayChoiceDialog(sl, it) { entry = null } }
}

/** V potvrzení sdílení: komu z [recipients] by data šla, i když není ověřené, kdo to je. */
@Composable
internal fun UncheckedRecipientsWarning(contacts: List<ContactRow>, recipients: Collection<String>) {
    val names = contacts.filter { it.unchecked && it.identity in recipients }.joinToString(", ") { it.displayName }
    if (names.isNotEmpty()) {
        Body(tr("Pozor, neporovnali jste kontrolní kód: $names. Data by mohl dostat někdo jiný.", "Careful, you have not compared the check code: $names. Somebody else could get the data."), Amber)
    }
}

@Composable
private fun IntroCard(icon: ImageVector, title: String, accent: Color = PairingTeal, content: @Composable () -> Unit) = Card(
    Modifier.fillMaxWidth(),
    shape = RoundedCornerShape(14.dp),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.55f)),
    colors = CardDefaults.cardColors(containerColor = PairingCardBackground),
) {
    Column(Modifier.cardArtwork(CardArt.People).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(18.dp))
            Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
        }
        content()
    }
}

@Composable
private fun Heading(text: String) = Text(text, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, color = PairingTeal)

@Composable
private fun Body(text: String, color: Color = Soft) = Text(text, style = MaterialTheme.typography.bodySmall, color = color)
