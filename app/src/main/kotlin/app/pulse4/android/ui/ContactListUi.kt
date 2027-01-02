package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.ContactServerService
import app.pulse4.android.di.IntroductionService
import app.pulse4.android.di.ServiceLocator
import app.pulse4.android.di.unchecked
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.domain.tr
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sync.RelayAddress
import app.pulse4.ui.ContactSharing
import app.pulse4.ui.RelayQuestion
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.withTimeoutOrNull

private val Accent = Color(0xFF38BDF8)
private val Muted = Color(0xFF94A3B8)
private val Amber = Color(0xFFF59E0B)
private val Line = Accent.copy(alpha = 0.16f)

/** Jak dlouho smí zpráva čekat, než to stojí za zmínku; kratší čekání je běžné, druhý telefon bývá vypnutý. */
private const val STUCK_MS = 2 * 24 * 60 * 60 * 1000L

private const val REVEAL_MS = 1000L

/** Proč si kontakt říká o pozornost; text se ukazuje i na zavřeném řádku. */
internal enum class ContactAlert {
    /** Nabídka serveru nebo seznámení, karta s odpovědí je nahoře v Kruzích. */
    REQUEST,
    UNCHECKED,
    SERVER,
    STUCK,
    ;

    val text get() = when (this) {
        REQUEST -> tr("Čeká na vaši odpověď nahoře v Kruzích", "Waiting for your answer at the top of Circles")
        UNCHECKED -> tr("Porovnejte kontrolní kód", "Compare the check code")
        SERVER -> tr("Zkontrolujte server", "Check the server")
        STUCK -> tr("Nedoručená data déle než 2 dny", "Undelivered data for over 2 days")
    }
}

internal fun contactAlerts(
    contact: ContactRow,
    server: ContactServerService.Status?,
    asksIntroduction: Boolean,
    serverUnresolved: Boolean,
    stuck: Boolean,
): List<ContactAlert> = listOfNotNull(
    ContactAlert.REQUEST.takeIf { asksIntroduction || server == ContactServerService.Status.INCOMING },
    ContactAlert.UNCHECKED.takeIf { contact.unchecked },
    ContactAlert.SERVER.takeIf { serverUnresolved || server == ContactServerService.Status.FAILED },
    ContactAlert.STUCK.takeIf { stuck },
)

@Composable
private fun rememberAlerts(sl: ServiceLocator, contacts: List<ContactRow>): Map<String, List<ContactAlert>> {
    val servers by rememberFlow(ContactServerService.State()) { sl.contactServers.state }
    val relays by rememberFlow(emptyList()) { sl.settings.relayServersFlow }
    val introductions by rememberFlow(IntroductionService.State()) { sl.introductions.state }
    val stuck by rememberFlow(emptyList()) { sl.db.outbox().waitingSince(System.currentTimeMillis() - STUCK_MS) }
    val unresolved by io(listOf(servers, relays, introductions)) {
        introductions.origins.filter { (id, origin) ->
            origin.relay?.let(RelayAddress::parse)?.let { serverQuestion(sl, id, it) != RelayQuestion.NONE } == true
        }.keys
    }
    return contacts.associate { c ->
        val id = c.identity
        id to contactAlerts(c, servers.talks[id]?.status, introductions.waiting.any { it.by == id }, id in unresolved.orEmpty(), id in stuck)
    }
}

/** Kontakty jako krátké řádky v jedné kartě; klepnutí rozbalí podrobnosti, otevřený je nejvýš jeden. */
@Composable
internal fun ContactList(
    sl: ServiceLocator,
    contacts: List<ContactRow>,
    activeGrants: List<ShareGrant>,
    groups: List<Group>,
    dailyAuthors: Set<String>,
    actsByAuthor: Map<String, Int>,
    onOpenSharing: (String) -> Unit,
    onRemove: (ContactRow) -> Unit,
) {
    // Jen sdílení, která opravdu posílají (u dítěte schválená rodičem), stejně jako je bere plánovač.
    val sending by io(activeGrants) { sl.shareService.effectiveGrants() }
    val groupsById = remember(groups) { groups.associateBy { it.id } }
    val people by io(contacts) { sl.introductions.introducible(contacts) }
    val introducible = people.orEmpty()
    val alerts = rememberAlerts(sl, contacts)
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    var introducing by rememberSaveable { mutableStateOf<String?>(null) }
    introducible.firstOrNull { it.identity == introducing }?.let { IntroducePickDialog(sl, it, introducible - it) { introducing = null } }
    Card(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(18.dp),
        border = BorderStroke(1.dp, Accent.copy(alpha = 0.32f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF0C121E)),
    ) {
        Column(Modifier.cardArtwork(CardArt.People)) {
            contacts.forEachIndexed { i, c ->
                if (i > 0) HorizontalDivider(color = Line)
                val open = opened == c.identity
                PersonRow(c.displayName, alerts[c.identity].orEmpty().map { it.text }, DayFold(open) { opened = c.identity.takeIf { !open } }) {
                    UncheckedContactNotice(sl, c, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    ContactSharingLine(
                        sent = sending?.let { ContactSharing.grantsTo(it, groupsById, c.identity) },
                        sendsDaily = c.identity in dailyAuthors,
                        activities = actsByAuthor[c.identity] ?: 0,
                    ) { onOpenSharing(c.identity) }
                    ContactServerLine(sl, c)
                    // U neověřeného kontaktu je kód už v upozornění, i s návodem.
                    if (!c.unchecked) {
                        Text(
                            tr("Kontrolní kód: ${c.fingerprint}", "Check code: ${c.fingerprint}"),
                            Modifier.padding(horizontal = 14.dp, vertical = 6.dp),
                            style = MaterialTheme.typography.labelSmall, fontFamily = JetBrainsMonoFamily, color = Muted,
                        )
                    }
                    if (introducible.size > 1 && c in introducible) IntroduceLine { introducing = c.identity }
                    TextButton({ onRemove(c) }, Modifier.padding(start = 2.dp, bottom = 4.dp)) {
                        Icon(Icons.Outlined.DeleteOutline, contentDescription = null, Modifier.size(16.dp), tint = Muted)
                        Text(tr("Odebrat kontakt", "Remove contact"), Modifier.padding(start = 6.dp), color = Muted, fontWeight = FontWeight.Bold)
                    }
                }
            }
        }
    }
}

/** Člověk na jednom řádku; oranžové [alerts] jsou vidět i na zavřeném, [details] až po klepnutí. */
@Composable
internal fun PersonRow(name: String, alerts: List<String>, fold: DayFold, details: @Composable () -> Unit) {
    val place = remember { BringIntoViewRequester() }
    var height by remember { mutableIntStateOf(0) }
    var tapped by remember { mutableStateOf(false) }
    val tap = DayFold(fold.open) { tapped = !fold.open; fold.onToggle() }
    // Podrobnosti posledního kontaktu by se jinak rozbalily pod okrajem obrazovky; část se dočítá, proto po každé změně výšky.
    LaunchedEffect(tapped) {
        if (tapped) withTimeoutOrNull(REVEAL_MS) { snapshotFlow { height }.collectLatest { place.bringIntoView() } }
        tapped = false
    }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(place).onSizeChanged { height = it.height }) {
        Row(
            Modifier.fillMaxWidth().foldTap(tap, fold.open).heightIn(min = 52.dp).padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Box(Modifier.size(34.dp).background(Accent.copy(alpha = 0.18f), CircleShape), contentAlignment = Alignment.Center) {
                Text(name.take(1).uppercase(), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Accent)
            }
            Column(Modifier.weight(1f)) {
                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                alerts.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = Amber) }
            }
            Icon(if (fold.open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, Modifier.size(20.dp), tint = Muted)
        }
        if (fold.open) details()
    }
}
