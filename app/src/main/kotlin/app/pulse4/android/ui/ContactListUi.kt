package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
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
private val Line = Accent.copy(alpha = 0.16f)

private const val DAY_MS = 24 * 60 * 60 * 1000L

/** Jak dlouho smí zpráva čekat, než to stojí za zmínku; kratší čekání je běžné, druhý telefon bývá vypnutý. */
private const val LATE_MS = 2 * DAY_MS

/** Od kdy to nejspíš samo nedojde a je potřeba zásah. */
private const val STUCK_MS = 7 * DAY_MS
private const val REVEAL_MS = 1000L

/** Semafor v ikoně člověka: v pořádku, časem se podívat, vyřešit hned. */
internal enum class Light(val color: Color) {
    OK(Color(0xFF22C55E)),
    LOOK(Color(0xFFFACC15)),
    FIX(Color(0xFFEF4444)),
    ;

    val label get() = when (this) {
        OK -> tr("V pořádku", "All fine")
        LOOK -> tr("Potřebuje pozornost", "Needs attention")
        FIX -> tr("Potřebuje vyřešit", "Needs fixing")
    }
}

/** Proč u kontaktu nesvítí zelená; od nejzávažnějšího. */
internal enum class ContactAlert(val light: Light) {
    /** Posílám data někomu, u koho není ověřené, kdo to je. */
    EXPOSED(Light.FIX),
    STUCK(Light.FIX),

    /** Nabídka serveru nebo seznámení, karta s odpovědí je nahoře v Kruzích. */
    REQUEST(Light.LOOK),
    UNCHECKED(Light.LOOK),
    SERVER(Light.LOOK),
    LATE(Light.LOOK),
    ;

    val text get() = when (this) {
        EXPOSED -> tr("Posíláte data, ale neporovnali jste kontrolní kód. Mohl by je dostat někdo jiný.", "You send data but have not compared the check code. Somebody else could get it.")
        STUCK -> tr("Některá data čekají na doručení déle než týden. Ověřte, že druhý telefon má Pulse4 a internet.", "Some data has been undelivered for over a week. Check that the other phone has Pulse4 and internet.")
        REQUEST -> tr("Čeká na vaši odpověď nahoře v Kruzích.", "Waiting for your answer at the top of Circles.")
        UNCHECKED -> tr("Porovnejte kontrolní kód.", "Compare the check code.")
        SERVER -> tr("Zkontrolujte server, přes který si posíláte.", "Check the server you use together.")
        LATE -> tr("Některá data čekají na doručení déle než 2 dny. Dorazí, až se telefony spojí.", "Some data has been undelivered for over 2 days. It arrives once the phones connect.")
    }
}

/** [waitingMs] = jak dlouho čeká nejstarší nedoručená zpráva. */
internal fun contactAlerts(
    contact: ContactRow,
    sends: Boolean,
    server: ContactServerService.Status?,
    asksIntroduction: Boolean,
    serverUnresolved: Boolean,
    waitingMs: Long,
): List<ContactAlert> = listOfNotNull(
    ContactAlert.EXPOSED.takeIf { contact.unchecked && sends },
    ContactAlert.STUCK.takeIf { waitingMs > STUCK_MS },
    ContactAlert.REQUEST.takeIf { asksIntroduction || server == ContactServerService.Status.INCOMING },
    ContactAlert.UNCHECKED.takeIf { contact.unchecked && !sends },
    ContactAlert.SERVER.takeIf { serverUnresolved || server == ContactServerService.Status.FAILED },
    ContactAlert.LATE.takeIf { waitingMs in LATE_MS + 1..STUCK_MS },
)

/** Jedno písmeno, u jména z více částí dvě: z první a z poslední. */
internal fun initials(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return listOfNotNull(parts.firstOrNull() ?: "?", parts.drop(1).lastOrNull())
        .joinToString("") { it.substring(0, it.offsetByCodePoints(0, 1)) }.uppercase()
}

@Composable
private fun rememberAlerts(sl: ServiceLocator, contacts: List<ContactRow>, sends: (String) -> Boolean): Map<String, List<ContactAlert>> {
    val servers by rememberFlow(ContactServerService.State()) { sl.contactServers.state }
    val relays by rememberFlow(emptyList()) { sl.settings.relayServersFlow }
    val introductions by rememberFlow(IntroductionService.State()) { sl.introductions.state }
    val waiting by rememberFlow(emptyList()) { sl.db.outbox().oldestWaiting() }
    val unresolved by io(listOf(servers, relays, introductions)) {
        introductions.origins.filter { (id, origin) ->
            origin.relay?.let(RelayAddress::parse)?.let { serverQuestion(sl, id, it) != RelayQuestion.NONE } == true
        }.keys
    }
    val now = System.currentTimeMillis()
    return contacts.associate { c ->
        val id = c.identity
        id to contactAlerts(
            c, sends(id), servers.talks[id]?.status, introductions.waiting.any { it.by == id }, id in unresolved.orEmpty(),
            waitingMs = waiting.firstOrNull { it.recipient == id }?.let { now - it.sinceMs } ?: 0,
        )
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
    val sentTo = contacts.associate { c -> c.identity to sending?.let { ContactSharing.grantsTo(it, groupsById, c.identity) } }
    val alerts = rememberAlerts(sl, contacts) { !sentTo[it].isNullOrEmpty() }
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
                val reasons = alerts[c.identity].orEmpty()
                PersonRow(c.displayName, reasons.maxOfOrNull { it.light } ?: Light.OK, DayFold(open) { opened = c.identity.takeIf { !open } }) {
                    // Samotný neporovnaný kód vysvětluje upozornění hned pod tím.
                    (reasons - ContactAlert.UNCHECKED).forEach { LightReason(it) }
                    UncheckedContactNotice(sl, c, Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
                    ContactSharingLine(
                        sent = sentTo[c.identity],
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

@Composable
private fun LightReason(alert: ContactAlert) = Row(
    Modifier.padding(horizontal = 14.dp, vertical = 4.dp),
    horizontalArrangement = Arrangement.spacedBy(8.dp),
) {
    Box(Modifier.padding(top = 5.dp).size(8.dp).background(alert.light.color, CircleShape))
    Text(alert.text, style = MaterialTheme.typography.bodySmall, color = Color(0xFFE2E8F0))
}

/** Iniciály na semaforu. Žlutá a červená jsou plné, aby se od zelené lišily i jasem, ne jen odstínem. */
@Composable
internal fun PersonIcon(name: String, light: Light) = Box(
    Modifier.size(36.dp).background(if (light == Light.OK) light.color.copy(alpha = 0.20f) else light.color, CircleShape),
    contentAlignment = Alignment.Center,
) {
    Text(
        initials(name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, maxLines = 1,
        // Kolečko se s velikostí písma nemění, dvě písmena by z něj jinak přetekla.
        fontSize = with(LocalDensity.current) { 14.dp.toSp() },
        color = when (light) { Light.OK -> Color(0xFF4ADE80); Light.LOOK -> Color(0xFF1C1917); Light.FIX -> Color.White },
    )
}

/**
 * Člověk na jednom řádku; jméno a [light], [details] až po klepnutí. Bez [fold] není co
 * rozbalit. [label] je štítek za jménem, [inset] odsazení od kraje karty.
 */
@Composable
internal fun PersonRow(
    name: String,
    light: Light,
    fold: DayFold?,
    label: @Composable () -> Unit = {},
    inset: Dp = 14.dp,
    details: @Composable () -> Unit,
) {
    val place = remember { BringIntoViewRequester() }
    var height by remember { mutableIntStateOf(0) }
    var tapped by remember { mutableStateOf(false) }
    val tap = fold?.let { DayFold(it.open) { tapped = !it.open; it.onToggle() } }
    // Podrobnosti posledního kontaktu by se jinak rozbalily pod okrajem obrazovky; část se dočítá, proto po každé změně výšky.
    LaunchedEffect(tapped) {
        if (tapped) withTimeoutOrNull(REVEAL_MS) { snapshotFlow { height }.collectLatest { place.bringIntoView() } }
        tapped = false
    }
    Column(Modifier.fillMaxWidth().bringIntoViewRequester(place).onSizeChanged { height = it.height }) {
        Row(
            Modifier.fillMaxWidth().then(if (tap == null) Modifier else Modifier.foldTap(tap, tap.open)).semantics { stateDescription = light.label }.heightIn(min = 52.dp).padding(horizontal = inset, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            PersonIcon(name, light)
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp), itemVerticalAlignment = Alignment.CenterVertically) {
                Text(name, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                label()
            }
            if (fold != null) Icon(if (fold.open) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null, Modifier.size(20.dp), tint = Muted)
        }
        if (fold?.open == true) details()
    }
}
