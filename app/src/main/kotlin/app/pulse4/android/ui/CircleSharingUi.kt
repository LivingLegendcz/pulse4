@file:Suppress("FunctionNaming") // Composable funkce se píší s velkým písmenem

package app.pulse4.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.Upload
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.data.ContactRow
import app.pulse4.android.di.CircleSharingService
import app.pulse4.android.di.CircleSharingView
import app.pulse4.android.di.ServiceLocator
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.ui.CircleSharingPlan
import app.pulse4.ui.GrantEditor
import app.pulse4.ui.SharingCategoryText
import app.pulse4.ui.SharingChoice
import java.time.temporal.ChronoUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val Sky = Color(0xFF38BDF8)
private val Teal = Color(0xFF2DD4BF)
private val Amber = Color(0xFFF59E0B)
private val CardBackground = Color(0xFF14161F)
private val DialogBackground = Color(0xFF0A101B)
private val Body = Color(0xFFE2E8F0)
private val Muted = Color(0xFF94A3B8)
private const val SHORT_ID_CHARS = 8

private fun names(categories: Set<Category>): String = categories.sorted().joinToString(", ", transform = ::categoryLabel)

private fun nameOf(contacts: List<ContactRow>, id: String): String =
    contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(SHORT_ID_CHARS)

/** Sdílení se přepočítá, když se změní sdílení, kruhy, kontakty, žádost správce nebo vlastní rozhodnutí. */
@Composable
private fun <T> rememberSharing(sl: ServiceLocator, key: Any?, read: () -> T): T? {
    val consents by remember(sl) { sl.db.guardianConsents().all() }.collectAsStateWithLifecycle(emptyList())
    val settings by remember(sl) { sl.db.settings().observe(listOf(CircleSharingService.KEY, CircleSharingService.LOCAL_KEY)) }
        .collectAsStateWithLifecycle(emptyList())
    val grants by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(emptyList())
    val groups by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val value by io(listOf(key, consents, settings, grants, groups, contacts), read)
    return value
}

/**
 * V detailu kruhu: u členů ([full]) karta s tím, co uživatel posílá a u správce i o co kruh žádá. Nad grafy a aktivitami
 * jen odkaz na výběr, aby neodsouval obsah; co na uživatele čeká, je vidět na všech záložkách.
 */
@Composable
internal fun CircleSharingSection(sl: ServiceLocator, group: Group, meId: String, contacts: List<ContactRow>, full: Boolean) {
    val view = rememberSharing(sl, group to meId) { sl.circleSharing.view(meId, group) } ?: return
    var editing by rememberSaveable(group.id) { mutableStateOf(false) }
    var asking by rememberSaveable(group.id) { mutableStateOf(false) }
    var notice by remember(group.id) { mutableStateOf<String?>(null) }
    val sends = if (view.sent.isEmpty) stringResource(R.string.contact_sends_nothing) else stringResource(R.string.contact_sends, names(view.sent.categories))
    if (full || view.waits) {
        SharingCard(if (view.waits) Amber else Teal) {
            if (view.waits) {
                Text(stringResource(R.string.circle_share_title), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                DirectionLine(true, sends)
                WaitingLine(view, contacts)
                OpenButton(view) { editing = true }
            } else {
                ChoiceRow(stringResource(R.string.circle_share_title), sends) { editing = true }
            }
            if (full) SharingDetails(view)
            notice?.let { Line(it, Teal) }
            if (full && view.canAsk) {
                val asks = if (view.asked.isEmpty()) stringResource(R.string.circle_ask_none) else stringResource(R.string.circle_ask_yours, names(view.asked))
                ChoiceRow(stringResource(R.string.circle_ask_open), asks) { asking = true }
            }
        }
    } else {
        val count = view.sent.categories.size
        CircleLink(Icons.Outlined.Upload, if (count == 0) stringResource(R.string.circle_share_open) else stringResource(R.string.circle_share_link, count), Teal) { editing = true }
        notice?.let { Line(it, Teal) }
    }
    if (editing) SharingEditorDialog(sl, view, meId, contacts, onSaved = { notice = it }) { editing = false }
    if (asking) AskDialog(sl, view) { asking = false }
}

@Composable
private fun SharingDetails(view: CircleSharingView) {
    if (!view.asking.isEmpty) Line(stringResource(R.string.child_waits_for_parent, names(view.asking.categories)), Sky)
    if (!view.prepared.isEmpty) Line(stringResource(R.string.circle_share_prepared, names(view.prepared.categories)))
    if (view.targets.isEmpty()) Line(stringResource(R.string.circle_share_alone), Muted)
    if (view.asked.isNotEmpty() && !view.canAsk) Line(stringResource(R.string.circle_share_asks, names(view.asked)))
}

/** Volba s tím, jak je teď nastavená; klepnutím se mění. */
@Composable
private fun ChoiceRow(title: String, value: String, onClick: () -> Unit) = Row(
    Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick).padding(vertical = 6.dp),
    verticalAlignment = Alignment.CenterVertically,
) {
    Column(Modifier.weight(1f)) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
        Line(value)
    }
    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = null, tint = Muted)
}

/** Odkaz bez rámečku nad obsahem kruhu, aby se nepletl s výběrem metriky a období pod ním. */
@Composable
internal fun CircleLink(icon: ImageVector, text: String, color: Color, onClick: () -> Unit) =
    TextButton(onClick, contentPadding = PaddingValues(horizontal = 8.dp)) {
        Icon(icon, contentDescription = null, Modifier.size(16.dp), tint = color)
        Spacer(Modifier.width(6.dp))
        Text(text, style = MaterialTheme.typography.labelMedium, color = color)
    }

/** V seznamu kruhů: kruhy, které čekají, až uživatel vybere, co do nich posílat. */
@Composable
internal fun CircleSharingRequests(sl: ServiceLocator, meId: String, contacts: List<ContactRow>) {
    val waiting = rememberSharing(sl, meId) { sl.circleSharing.waiting(meId) }.orEmpty()
    var openedId by rememberSaveable { mutableStateOf<String?>(null) }
    waiting.forEach { view ->
        SharingCard(Amber) {
            Text(stringResource(R.string.circle_share_request_title, view.group.name), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold, color = Color.White)
            WaitingLine(view, contacts)
            OpenButton(view) { openedId = view.group.id }
        }
    }
    waiting.firstOrNull { it.group.id == openedId }?.let { SharingEditorDialog(sl, it, meId, contacts, onSaved = {}) { openedId = null } }
}

/** Druhy dat, o které kruh žádá; v založení kruhu i ve změně žádosti. */
@Composable
internal fun AskedDataChips(selected: Set<Category>, onChange: (Set<Category>) -> Unit) = FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
    Category.entries.forEach { category ->
        FilterChip(
            selected = category in selected,
            onClick = { onChange(if (category in selected) selected - category else selected + category) },
            label = { Text(categoryLabel(category)) },
        )
    }
}

@Composable
private fun SharingCard(accent: Color, content: @Composable () -> Unit) = Card(
    shape = RoundedCornerShape(16.dp),
    border = BorderStroke(1.dp, accent.copy(alpha = 0.5f)),
    colors = CardDefaults.cardColors(containerColor = CardBackground),
    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
) {
    Column(Modifier.cardArtwork(CardArt.People).padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) { content() }
}

@Composable
private fun Line(text: String, color: Color = Body) = Text(text, style = MaterialTheme.typography.bodySmall, color = color)

@Composable
private fun WaitingLine(view: CircleSharingView, contacts: List<ContactRow>) {
    if (!view.waits) return
    val text = when {
        view.undecided.isNotEmpty() -> stringResource(R.string.circle_share_undecided, names(view.undecided))
        !view.prepared.isEmpty -> stringResource(R.string.circle_share_confirm_prepared)
        else -> stringResource(R.string.circle_share_new_members, view.newMembers.joinToString(", ") { nameOf(contacts, it) })
    }
    Line(text, Amber)
}

@Composable
private fun OpenButton(view: CircleSharingView, onClick: () -> Unit) {
    val chosen = !view.sent.isEmpty || !view.asking.isEmpty || !view.prepared.isEmpty
    val label = if (view.waits) R.string.circle_share_answer else if (chosen) R.string.circle_share_change else R.string.circle_share_open
    val text = @Composable { Text(stringResource(label), fontWeight = FontWeight.Bold) }
    if (chosen && !view.waits) OutlinedButton(onClick, Modifier.fillMaxWidth()) { text() } else Button(onClick, Modifier.fillMaxWidth()) { text() }
}

/**
 * Výběr, co posílat do kruhu, a jedno společné potvrzení. První krok jen přepíná volby; druhý jmenuje, kdo co nově
 * uvidí, trasu a historii. Teprve jeho potvrzením se něco změní.
 */
@Composable
private fun SharingEditorDialog(sl: ServiceLocator, current: CircleSharingView, meId: String, contacts: List<ContactRow>, onSaved: (String) -> Unit, onDismiss: () -> Unit) {
    // Potvrzuje se to, co uživatel vidí: změna kruhu nebo sdílení při otevřeném dialogu návrh pod rukou nezmění.
    val view = remember { current }
    val scope = rememberCoroutineScope()
    val isMinor by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    var categoryNames by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(view.suggested.categories.mapTo(HashSet()) { it.name }) }
    var extraNames by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(view.suggested.extras.mapTo(HashSet()) { it.name }) }
    var confirming by rememberSaveable { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val choice = remember(categoryNames, extraNames) {
        val categories = Category.entries.filterTo(LinkedHashSet()) { it.name in categoryNames }
        SharingChoice(categories, if (Category.ACTIVITY in categories) Field.entries.filterTo(LinkedHashSet()) { it.name in extraNames } else emptySet())
    }
    fun choose(next: SharingChoice) {
        categoryNames = next.categories.mapTo(HashSet()) { it.name }
        extraNames = next.extras.mapTo(HashSet()) { it.name }
    }
    val plan = remember(view, choice) { sl.circleSharing.plan(meId, view, choice) }
    val saved = stringResource(R.string.circle_share_saved)
    val failed = stringResource(R.string.circle_share_failed)
    val save = {
        saving = true
        scope.launch {
            val result = withContext(Dispatchers.IO) { sl.circleSharing.save(view, choice, plan) }
            val problem = result.exceptionOrNull()
            // Žádost odeslaná rodiči není chyba: výběr je uložený a její text říká, na co se čeká.
            if (problem == null || problem is app.pulse4.android.di.ConsentPendingException) {
                onSaved(problem?.message ?: saved)
                onDismiss()
            } else {
                error = problem.message ?: failed
                saving = false
            }
        }
        Unit
    }
    val asksParent = isMinor && plan.widen.isNotEmpty()
    val next = when {
        plan.isEmpty -> R.string.circle_share_keep
        !confirming -> R.string.circle_share_continue
        asksParent -> R.string.ui_odeslat_rodici_ke_schvaleni
        plan.widen.isNotEmpty() -> R.string.circle_share_send
        else -> R.string.circle_share_save
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DialogBackground,
        titleContentColor = Color.White,
        textContentColor = Body,
        title = {
            Text(stringResource(if (confirming) R.string.circle_share_confirm_title else R.string.circle_share_title_in, view.group.name), fontWeight = FontWeight.ExtraBold)
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (confirming) Confirmation(sl, plan, contacts, asksParent) else Choices(sl, view, contacts, choice, ::choose)
                if (choice.isEmpty) Line(stringResource(R.string.circle_share_nothing), Amber)
                error?.let { Line(it, MaterialTheme.colorScheme.error) }
            }
        },
        confirmButton = {
            Button({ if (confirming || plan.isEmpty) save() else confirming = true }, enabled = !saving) { Text(stringResource(next), fontWeight = FontWeight.Bold) }
        },
        dismissButton = {
            TextButton({ if (confirming) confirming = false else onDismiss() }) {
                Text(stringResource(if (confirming) R.string.ui_zpet else R.string.ui_zrusit), color = Muted)
            }
        },
    )
}

@Composable
private fun Choices(sl: ServiceLocator, view: CircleSharingView, contacts: List<ContactRow>, choice: SharingChoice, onChoice: (SharingChoice) -> Unit) {
    val states by remember(sl) { sl.shareService.consentStateByGrant() }.collectAsStateWithLifecycle(emptyMap())
    val elsewhere by io(view) { sl.shareService.grants().filter { it.active } }
    WaitingLine(view, contacts)
    if (view.undecided.isNotEmpty()) Line(stringResource(R.string.circle_share_suggested), Muted)
    AllOrNothing(onChoice)
    ButtonNote(stringResource(R.string.circle_share_all_note))
    Category.entries.forEach { category ->
        val on = category in choice.categories
        val consent = view.grants.firstOrNull { g -> g.fields.any { it.category == category } }?.let { states[it.id] }?.let(::consentUiLabel)
        val otherwise = GrantEditor.otherCoverageRecipients(elsewhere.orEmpty(), view.group.id, view.targets, category).size
        val details = listOfNotNull(
            SharingCategoryText.forDirect(view.grants, category, choice.extras).takeIf { it != categoryLabel(category) },
            consent ?: consentUiLabel(app.pulse4.android.di.ConsentUiState.WAITING).takeIf { category in view.asking.categories },
            if (!on && otherwise > 0) pluralStringResource(R.plurals.ui2_members_receiving_otherwise, otherwise, otherwise) else null,
        )
        SharingSwitch(category, categoryLabel(category), details.joinToString(" · "), on) { checked ->
            onChoice(choice.copy(categories = if (checked) choice.categories + category else choice.categories - category))
        }
        if (on && category == Category.ACTIVITY) ActivityDetailChecks(choice.extras) { onChoice(choice.copy(extras = it)) }
    }
}

/** Kdo co nově uvidí a kdo o co přijde; stejný výsledek pro víc lidí je na jednom řádku. */
@Composable
private fun Confirmation(sl: ServiceLocator, plan: CircleSharingPlan, contacts: List<ContactRow>, asksParent: Boolean) {
    val today by rememberToday(sl)
    @Composable
    fun lines(text: Int, who: Map<String, Set<Category>>, color: Color) = who.entries.groupBy({ it.value }, { it.key }).forEach { (what, ids) ->
        Line(stringResource(text, ids.joinToString(", ") { nameOf(contacts, it) }, names(what)), color)
    }
    lines(R.string.circle_share_gains, plan.gained, Teal)
    UncheckedRecipientsWarning(contacts, plan.gained.keys)
    ActivityDetailsLine(plan.newExtras)
    plan.historyFrom?.takeIf { it.isBefore(today) }?.let { from ->
        val days = ChronoUnit.DAYS.between(from, today).toInt()
        Line(stringResource(R.string.circle_share_history, fmt.date(from), pluralStringResource(R.plurals.sharing_days, days, days)), Amber)
    }
    lines(R.string.circle_share_loses, plan.lost, Amber)
    if (plan.withdrawn.isNotEmpty()) Line(stringResource(R.string.child_request_withdrawn, names(plan.withdrawn)), Amber)
    if (asksParent) Line(stringResource(R.string.circle_share_minor), Amber)
}

@Composable
private fun AskDialog(sl: ServiceLocator, view: CircleSharingView, onDismiss: () -> Unit) {
    val scope = rememberCoroutineScope()
    var askedNames by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(view.asked.mapTo(HashSet()) { it.name }) }
    val asked = Category.entries.filterTo(LinkedHashSet()) { it.name in askedNames }
    var failed by remember { mutableStateOf(false) }
    val change = { next: Set<Category> -> askedNames = next.mapTo(HashSet()) { it.name } }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DialogBackground,
        titleContentColor = Color.White,
        textContentColor = Body,
        title = { Text(stringResource(R.string.circle_ask_open), fontWeight = FontWeight.ExtraBold) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Line(stringResource(R.string.circle_ask_note))
                AllOrNothing { change(it.categories) }
                AskedDataChips(asked, change)
                Line(stringResource(R.string.circle_ask_no_route), Muted)
                if (failed) Line(stringResource(R.string.circle_share_failed), Amber)
            }
        },
        confirmButton = {
            Button({
                scope.launch {
                    val result = withContext(Dispatchers.IO) { if (asked == view.asked) Result.success(Unit) else sl.circleSharing.ask(view.group.id, asked) }
                    if (result.isSuccess) onDismiss() else failed = true
                }
            }) { Text(stringResource(R.string.circle_ask_save), fontWeight = FontWeight.Bold) }
        },
        dismissButton = { TextButton(onDismiss) { Text(stringResource(R.string.ui_zrusit), color = Muted) } },
    )
}
