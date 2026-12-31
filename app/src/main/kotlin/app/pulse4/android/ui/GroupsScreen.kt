@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package app.pulse4.android.ui

import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.ui.text.style.TextAlign
import app.pulse4.domain.runCatchingCancellable
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import app.pulse4.domain.czechName
import android.graphics.Bitmap
import android.graphics.Color as AColor
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.CompareArrows
import androidx.compose.material.icons.automirrored.outlined.DirectionsRun
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AdminPanelSettings
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.EmojiEvents
import androidx.compose.material.icons.outlined.Equalizer
import androidx.compose.material.icons.outlined.FamilyRestroom
import androidx.compose.material.icons.outlined.Folder
import androidx.compose.material.icons.outlined.Group
import androidx.compose.material.icons.outlined.GroupAdd
import androidx.compose.material.icons.outlined.People
import androidx.compose.material.icons.outlined.Person
import androidx.compose.material.icons.outlined.PersonAdd
import androidx.compose.material.icons.outlined.Public
import androidx.compose.material.icons.outlined.QrCode
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Star
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.pulse4.android.R
import app.pulse4.android.ui.theme.MutedText
import app.pulse4.android.ui.theme.JetBrainsMonoFamily
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.ReceivedRow
import app.pulse4.android.data.effectiveMovingTimeS
import app.pulse4.android.data.toDomain
import app.pulse4.android.di.ConsentUiState
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricType
import app.pulse4.domain.Sport
import app.pulse4.sharing.ActivityProjection
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.Category
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import app.pulse4.sync.Pairing
import app.pulse4.sync.RelayAddress
import app.pulse4.ui.RelayChoice
import app.pulse4.ui.RelayQuestion
import app.pulse4.sync.Wire
import app.pulse4.ui.Aggregation
import app.pulse4.ui.ChartKey
import app.pulse4.ui.CircleLeaderboard
import app.pulse4.ui.GrantEditor
import app.pulse4.ui.QrEncoder
import androidx.compose.ui.graphics.FilterQuality
import app.pulse4.domain.tr
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull

private const val ALL_FRIENDS_GROUP_ID = "__ALL_FRIENDS__"

internal fun filterTopLevelGroupActivities(
    rows: List<app.pulse4.android.data.ActivitySummaryRow>,
): List<app.pulse4.android.data.ActivitySummaryRow> = rows.filterNot { row ->
    if (app.pulse4.android.di.ImportService.isMultisportLegId(row.id)) return@filterNot true
    val act = row.json?.let { js -> runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), js) }.getOrNull() }
    act != null && ("multisport-leg" in act.tags || act.tags.any { it.startsWith("parent:") })
}

/**
 * QR kód jako bitmapa s jedním pixelem na modul (typicky ~40–80 px, s okrajem 2 moduly; bílý podklad kolem
 * obrázku doplní zbytek tichého okraje). Text se kóduje v UTF-8 ([QrEncoder]), takže jméno s diakritikou
 * přečte druhý telefon beze změny.
 *
 * Vykresluje se přes `Image(filterQuality = FilterQuality.None)`, takže se zvětší bez rozmazání
 * na libovolnou velikost a hustotu displeje (ostrý i na xxxhdpi / tabletu), a místo ~350 tis.
 * volání `setPixel` se celá bitmapa naplní jedním `setPixels`.
 */
fun qrBitmap(text: String): Bitmap {
    val m = QrEncoder.encode(text)
    val n = m.size
    val pixels = IntArray(n * n)
    for (y in 0 until n) {
        val row = y * n
        for (x in 0 until n) pixels[row + x] = if (m.dark(x, y)) AColor.BLACK else AColor.WHITE
    }
    return Bitmap.createBitmap(n, n, Bitmap.Config.ARGB_8888).also { it.setPixels(pixels, 0, n, 0, 0, n, n) }
}

/**
 * Stromová architektura obrazovky Skupiny (`GroupsScreen`):
 *
 * ÚROVEŇ 1 (Kořen stromu — Seznam skupin & kontaktů, když `openedGroupId == null`):
 * - Přehledný seznam skupin (karty jednotlivých skupin s výčtem členů, sdílených kategorií a počtem aktivit)
 * - Tlačítka "Nová skupina" a "QR párování"
 * - Sekce ověřených P2P kontaktů
 *
 * ÚROVEŇ 2 (Detail rozkliknuté skupiny, když `openedGroupId != null`):
 * - Drobečková navigace "Skupiny · Název skupiny"
 * - Rozdělení dat rozkliknuté skupiny do 3 samostatných tabů:
 *   0 -> Sdílené metriky (společný Grafana graf členů skupiny + žebříček a statistiky)
 *   1 -> Sdílené aktivity (feed aktivit členů skupiny + Compare porovnávání)
 *   2 -> Členové & Co sdílím (správa členů této skupiny a přepínače kategorií, které do skupiny sdílím)
 */
@Composable
fun GroupsScreen(
    sl: ServiceLocator,
    onOpenActivity: (String) -> Unit = {},
    onCompareActivities: (List<String>) -> Unit = {},
    onOpenSharingOverview: () -> Unit = {},
) {
    val contacts by remember(sl) { sl.db.contacts().all() }.collectAsStateWithLifecycle(emptyList())
    val groups by remember(sl) { sl.db.grants().groups() }.collectAsStateWithLifecycle(emptyList())
    val grants by remember(sl) { sl.db.grants().all() }.collectAsStateWithLifecycle(emptyList())
    val receivedDaily by remember(sl) { sl.db.inbox().objects("daily") }.collectAsStateWithLifecycle(emptyList())
    val receivedActsRaw by remember(sl) { sl.db.inbox().objects("activity") }.collectAsStateWithLifecycle(emptyList())
    val receivedActs = remember(receivedActsRaw) {
        receivedActsRaw.filterNot { app.pulse4.android.di.ImportService.isMultisportLegId(it.objectId) }
    }
    val myActsRaw by remember(sl) { sl.db.activities().recentSummaries(60) }.collectAsStateWithLifecycle(emptyList())
    val myActs = remember(myActsRaw) {
        filterTopLevelGroupActivities(myActsRaw).take(20)
    }

    val decodedGroups = remember(groups) {
        groups.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(Group.serializer(), it.json) }.getOrNull() }
            .filter { !it.dissolved }
    }
    val activeGrants = remember(grants) {
        grants.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(ShareGrant.serializer(), it.json) }.getOrNull() }
            .filter { it.active }
    }

    val selfHash by io(Unit) { sl.bridge.ensureStarted().deliveryHash }
    val meId = selfHash ?: sl.bridge.info?.deliveryHash ?: "me"

    // null = Jsme v kořeni stromu (Seznam kruhů); jinak ID rozkliknutého kruhu (nebo ALL_FRIENDS_GROUP_ID)
    // rememberSaveable: otevřený kruh přežije rotaci i ukončení procesu.
    var openedGroupId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // Systémové „zpět“ z detailu kruhu vrací na seznam kruhů (dřív přeskočilo na jiný tab / ukončilo aplikaci).
    androidx.activity.compose.BackHandler(enabled = openedGroupId != null) { openedGroupId = null }
    // Otevřený dialog (i s rozpracovaným obsahem) přežije otočení obrazovky.
    var showPairingDialog by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showNewGroupDialog by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    var showAddFamilyDialog by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }

    if (showPairingDialog) {
        PairingModalDialog(sl = sl, onDismiss = { showPairingDialog = false })
    }

    if (showNewGroupDialog) {
        CreateGroupModalDialog(
            sl = sl,
            contacts = contacts,
            onCreated = { newGroupId ->
                showNewGroupDialog = false
                openedGroupId = newGroupId
            },
            onDismiss = { showNewGroupDialog = false }
        )
    }

    if (showAddFamilyDialog) {
        AddFamilyLinkModalDialog(
            sl = sl,
            contacts = contacts,
            onOpenPairing = {
                showAddFamilyDialog = false
                showPairingDialog = true
            },
            onDismiss = { showAddFamilyDialog = false }
        )
    }

    if (openedGroupId == null) {
        // ÚROVEŇ 1: Kořen stromu — Seznam kruhů + Přidat kruh + Kontakty
        GroupsTreeRootView(
            sl = sl,
            contacts = contacts,
            pairingOpen = showPairingDialog,
            decodedGroups = decodedGroups,
            activeGrants = activeGrants,
            receivedDaily = receivedDaily,
            receivedActs = receivedActs,
            meId = meId,
            onOpenGroup = { gId -> openedGroupId = gId },
            onOpenNewGroup = { showNewGroupDialog = true },
            onOpenPairing = { showPairingDialog = true },
            onOpenSharingOverview = onOpenSharingOverview,
            onOpenAddFamily = { showAddFamilyDialog = true }
        )
    } else {
        // ÚROVEŇ 2: Detail rozkliknutého kruhu (Metriky | Aktivity | Členové & Sdílení)
        val currentGroup = decodedGroups.firstOrNull { it.id == openedGroupId }
        GroupDetailBranchView(
            sl = sl,
            groupId = openedGroupId!!,
            currentGroup = currentGroup,
            meId = meId,
            contacts = contacts,
            activeGrants = activeGrants,
            receivedDaily = receivedDaily,
            receivedActs = receivedActs,
            myActs = myActs,
            onBackToTree = { openedGroupId = null },
            onOpenPairing = { showPairingDialog = true },
            onOpenAddFamily = { showAddFamilyDialog = true },
            onOpenSharingOverview = onOpenSharingOverview,
            onOpenActivity = onOpenActivity,
            onCompareActivities = onCompareActivities
        )
    }
}

/**
 * ÚROVEŇ 1 (Kořen stromu):
 * Přehledný seznam všech kruhů s možností přidat nový kruh, spárovat kontakt a rozkliknout libovolný kruh.
 */
@Composable
private fun GroupsTreeRootView(
    sl: ServiceLocator,
    contacts: List<ContactRow>,
    pairingOpen: Boolean,
    decodedGroups: List<Group>,
    activeGrants: List<ShareGrant>,
    receivedDaily: List<ReceivedRow>,
    receivedActs: List<ReceivedRow>,
    meId: String,
    onOpenGroup: (String) -> Unit,
    onOpenNewGroup: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenSharingOverview: () -> Unit,
    onOpenAddFamily: () -> Unit,
) {
    val activeCatsTotal = remember(activeGrants) {
        activeGrants.flatMap { it.fields }.map { it.category }.distinct().size
    }
    val scope = rememberCoroutineScope()
    var contactToDelete by remember { mutableStateOf<ContactRow?>(null) }
    var contactActionMessage by remember { mutableStateOf<String?>(null) }
    var contactActionIsError by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 14.dp, vertical = 10.dp)
    ) {
        // ─── AMBITIOUS NORDIC-CYBERNETIC HERO: KRUHY DŮVĚRY & RETICULUM P2P MESH ───
        Card(
            shape = RoundedCornerShape(26.dp),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF070C14)),
            border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.42f)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = R.drawable.img_nordic_wellness_hero,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                    alpha = 0.55f
                )
                // Procedurální P2P Mesh souhvězdí a radarové kružnice na pozadí
                Canvas(Modifier.matchParentSize()) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            listOf(Color(0x88050911), Color(0xCC070C14), Color(0xF2060A10))
                        )
                    )
                    val cx = size.width * 0.84f
                    val cy = size.height * 0.34f
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(Color(0xFF2DD4BF).copy(alpha = 0.28f), Color.Transparent),
                            center = Offset(cx, cy),
                            radius = size.width * 0.55f
                        ),
                        center = Offset(cx, cy),
                        radius = size.width * 0.55f
                    )
                    listOf(36.dp.toPx(), 68.dp.toPx(), 102.dp.toPx()).forEachIndexed { idx, r ->
                        drawCircle(
                            color = Color(0xFF2DD4BF).copy(alpha = 0.16f - idx * 0.04f),
                            radius = r,
                            center = Offset(cx, cy),
                            style = Stroke(width = 1.dp.toPx())
                        )
                    }
                    // Mesh uzly
                    val meshPts = listOf(
                        Offset(cx, cy),
                        Offset(cx - 48.dp.toPx(), cy - 22.dp.toPx()),
                        Offset(cx - 32.dp.toPx(), cy + 38.dp.toPx()),
                        Offset(cx + 28.dp.toPx(), cy + 30.dp.toPx()),
                        Offset(cx - 82.dp.toPx(), cy + 8.dp.toPx())
                    )
                    for (i in 1 until meshPts.size) {
                        drawLine(
                            color = Color(0xFF38BDF8).copy(alpha = 0.32f),
                            start = meshPts[0],
                            end = meshPts[i],
                            strokeWidth = 1.2.dp.toPx()
                        )
                    }
                    drawLine(
                        color = Color(0xFF2DD4BF).copy(alpha = 0.22f),
                        start = meshPts[1],
                        end = meshPts[4],
                        strokeWidth = 1.dp.toPx()
                    )
                    meshPts.forEachIndexed { idx, pt ->
                        drawCircle(
                            color = if (idx == 0) Color(0xFF2DD4BF) else Color(0xFF38BDF8),
                            radius = if (idx == 0) 4.5.dp.toPx() else 3.dp.toPx(),
                            center = pt
                        )
                    }
                }

                Column(Modifier.padding(18.dp)) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        itemVerticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(50))
                                .background(Color(0xFF0A1926).copy(alpha = 0.85f))
                                .padding(horizontal = 10.dp, vertical = 4.dp)
                        ) {
                            Box(Modifier.size(7.dp).background(Color(0xFF2DD4BF), CircleShape))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_reticulum_p2p_mesh_e2ee),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF2DD4BF),
                                letterSpacing = 1.2.sp,
                                fontSize = 10.sp
                            )
                        }
                        Text(stringResource(R.string.ui_zero_cloud),
                            style = MaterialTheme.typography.labelSmall,
                            fontFamily = JetBrainsMonoFamily,
                            fontWeight = FontWeight.Bold,
                            color = Color(0xFF38BDF8),
                            fontSize = 10.sp
                        )
                    }

                    Spacer(Modifier.height(10.dp))
                    Text(stringResource(R.string.ui_kruhy_duvery),
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.ui_sdilejte_vybrane_biometricke_metriky_garmin_a),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1)
                    )

                    Spacer(Modifier.height(14.dp))

                    // Glassmorphic Bento Strip s živými P2P statistikami
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf(
                            Triple(tr("KRUHY", "CIRCLES"), "${decodedGroups.size + 1}", Color(0xFF38BDF8)),
                            Triple(tr("KONTAKTY", "CONTACTS"), "${contacts.size}", Color(0xFF2DD4BF)),
                            Triple(tr("SDÍLENÁ DATA", "SHARED DATA"), "$activeCatsTotal/6", Color(0xFFA855F7))
                        ).forEach { (lbl, valueStr, col) ->
                            Card(
                                shape = RoundedCornerShape(14.dp),
                                colors = CardDefaults.cardColors(containerColor = Color(0xFF0B1320).copy(alpha = 0.82f)),
                                border = BorderStroke(1.dp, col.copy(alpha = 0.32f)),
                                modifier = Modifier.weight(1f)
                            ) {
                                Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                                    FitText(
                                        lbl,
                                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                        color = Color(0xFF94A3B8),
                                        minFontSize = 6.5.sp,
                                        maxFontSize = 10.sp,
                                    )
                                    Text(
                                        valueStr,
                                        style = MaterialTheme.typography.titleMedium,
                                        fontFamily = JetBrainsMonoFamily,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = col
                                    )
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(14.dp))

                    FitColumns(Modifier.fillMaxWidth().height(IntrinsicSize.Min), spacing = 8.dp) {
                        OutlinedButton(
                            onClick = onOpenPairing,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0xFF0A1924).copy(alpha = 0.75f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().fillMaxHeight()
                        ) {
                            Icon(Icons.Outlined.QrCode, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_qr_parovani), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFF2DD4BF), textAlign = TextAlign.Center, maxLines = 2)
                        }
                        Button(
                            onClick = onOpenNewGroup,
                            shape = RoundedCornerShape(14.dp),
                            colors = ButtonDefaults.buttonColors(containerColor = Color(0xFF0369A1), contentColor = Color.White),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().fillMaxHeight()
                        ) {
                            Icon(Icons.Outlined.GroupAdd, contentDescription = null, modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_novy_kruh), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center, maxLines = 2)
                        }
                    }
                    ButtonNote(stringResource(R.string.note_circles_pair_new))

                    Spacer(Modifier.height(8.dp))

                    FitColumns(Modifier.fillMaxWidth().height(IntrinsicSize.Min), spacing = 8.dp) {
                        OutlinedButton(
                            onClick = onOpenSharingOverview,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0xFF0A1924).copy(alpha = 0.75f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().fillMaxHeight()
                        ) {
                            Icon(Icons.Outlined.Security, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_sdileni_a_opravneni), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFF38BDF8), textAlign = TextAlign.Center, maxLines = 2)
                        }
                        OutlinedButton(
                            onClick = onOpenAddFamily,
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, Color(0xFFA855F7).copy(alpha = 0.7f)),
                            colors = ButtonDefaults.outlinedButtonColors(containerColor = Color(0xFF150F24).copy(alpha = 0.75f)),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                            modifier = Modifier.fillMaxWidth().fillMaxHeight()
                        ) {
                            Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Color(0xFFA855F7), modifier = Modifier.size(17.dp))
                            Spacer(Modifier.width(6.dp))
                            Text(stringResource(R.string.ui_pridat_dite), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold, color = Color(0xFFA855F7), textAlign = TextAlign.Center, maxLines = 2)
                        }
                    }
                    ButtonNote(stringResource(R.string.note_circles_sharing_child))
                }
            }
        }

        // H2-01: žádosti o spárování a stopy nespárovaných telefonů
        PairingRequestsSection(sl, Modifier.padding(top = 12.dp))
        ContactServerOffers(sl, contacts, Modifier.padding(top = 12.dp))

        // Bez propojovacího serveru: jak se teď posílá a kde to změnit
        RelayStatusSection(sl, contacts.isNotEmpty(), refreshKey = pairingOpen, Modifier.padding(top = 12.dp))

        // Souhlas rodiče u kruhů a zaparkované pozvánky (jen účet nezletilého)
        CircleConsentSection(sl)
        // Šestý audit (2): pozvánky do kruhů, které telefon nemůže ověřit, čekají na rozhodnutí uživatele.
        CircleInvitationSection(sl, contacts, onJoined = onOpenGroup)
        NearbyHandoffCard(sl, Modifier.padding(top = 12.dp))

        Spacer(Modifier.height(18.dp))

        // Sekce 1: Strom kruhů
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.Folder, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    tr("MOJE KRUHY (${decodedGroups.size + 1})", "MY CIRCLES (${decodedGroups.size + 1})"),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFFCBD5E1),
                    letterSpacing = 1.sp
                )
            }
            Text(stringResource(R.string.ui_klepnutim_otevrete_detail),
                style = MaterialTheme.typography.labelSmall,
                color = MutedText
            )
        }
        Spacer(Modifier.height(8.dp))

        val dailyAuthors = remember(receivedDaily) { receivedDaily.mapTo(LinkedHashSet()) { it.author } }
        val actsByAuthor = remember(receivedActs) { receivedActs.groupingBy { it.author }.eachCount() }

        // Speciální souhrnná větev: Všichni spárovaní přátelé
        val allParticipantIds = remember(contacts, dailyAuthors, meId) {
            (listOf(meId) + contacts.map { it.identity } + dailyAuthors).distinct()
        }
        GroupTreeFolderCard(
            icon = Icons.Outlined.Public,
            title = tr("Všichni spárovaní přátelé", "All paired friends"),
            subtitle = tr("Data od všech vašich kontaktů pohromadě", "Data from all your contacts together"),
            memberNames = allParticipantIds.map { id ->
                if (id == meId) tr("Já", "Me") else contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(8)
            },
            sharedDailyCount = dailyAuthors.size,
            sharedActivitiesCount = receivedActs.size,
            activeCategoriesCount = activeCatsTotal,
            accentColor = Color(0xFF38BDF8),
            bgImageRes = R.drawable.img_nordic_wellness_hero,
            onClick = { onOpenGroup(ALL_FRIENDS_GROUP_ID) }
        )

        // Jednotlivé uživatelské skupiny s unikátní atmosférou
        val groupPalettes = listOf(Color(0xFF10B981), Color(0xFFA855F7), Color(0xFFF59E0B), Color(0xFFEC4899))
        val groupBgImages = listOf(
            R.drawable.img_alpine_trail_hero,
            R.drawable.img_motif_hrv_autonomic,
            R.drawable.img_sport_cycling_hero,
            R.drawable.img_sport_tactical_hero
        )
        decodedGroups.forEachIndexed { idx, g ->
            val color = groupPalettes[idx % groupPalettes.size]
            val bgRes = groupBgImages[idx % groupBgImages.size]
            val memberNames = g.members.map { id ->
                if (id == meId) tr("Já", "Me") else contacts.firstOrNull { it.identity == id }?.displayName ?: id.take(8)
            }
            val groupDailyAuthors = dailyAuthors.count { it in g.members }
            val groupActsCount = actsByAuthor.entries.sumOf { (author, count) -> if (author in g.members) count else 0 }
            val groupGrants = activeGrants.filter { it.groupId == g.id || it.recipients.intersect(g.members).isNotEmpty() }
            val groupCatsCount = groupGrants.flatMap { it.fields }.map { it.category }.distinct().size

            GroupTreeFolderCard(
                icon = Icons.Outlined.Group,
                title = g.name,
                subtitle = tr("Šifrovaný kruh", "Encrypted circle"),
                memberNames = memberNames,
                sharedDailyCount = groupDailyAuthors,
                sharedActivitiesCount = groupActsCount,
                activeCategoriesCount = groupCatsCount,
                accentColor = color,
                bgImageRes = bgRes,
                onClick = { onOpenGroup(g.id) }
            )
            CircleGoalLine(sl, g, meId, receivedActs)
        }

        // Atmosférická karta pro rychlé vytvoření nové skupiny
        Card(
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.35f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A121E)),
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 6.dp)
                .clickable { onOpenNewGroup() }
        ) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.horizontalGradient(
                            listOf(Color(0xFF0F243C).copy(alpha = 0.65f), Color(0xFF0A121E))
                        )
                    )
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                    Box(
                        modifier = Modifier
                            .size(44.dp)
                            .background(Color(0xFF38BDF8).copy(alpha = 0.18f), RoundedCornerShape(14.dp)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Outlined.Add, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(22.dp))
                    }
                    Spacer(Modifier.width(12.dp))
                    Column {
                        Text(stringResource(R.string.ui_zalozit_novy_kruh_duvery),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                        Text(stringResource(R.string.ui_napr_rodina_bezecky_oddil_trener_nebo),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8)
                        )
                    }
                }
                Box(
                    modifier = Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF38BDF8).copy(alpha = 0.16f))
                        .padding(horizontal = 10.dp, vertical = 6.dp)
                ) {
                    Text(stringResource(R.string.ui_novy),
                        style = MaterialTheme.typography.labelSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color(0xFF38BDF8)
                    )
                }
            }
        }

        Spacer(Modifier.height(18.dp))

        // Sekce 2: Ověřené P2P kontakty v kořeni stromu
        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.People, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text(
                    tr("OVĚŘENÉ KONTAKTY (${contacts.size})", "VERIFIED CONTACTS (${contacts.size})"),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.ExtraBold,
                    color = Color(0xFFCBD5E1),
                    letterSpacing = 0.8.sp
                )
            }
            TextButton(onClick = onOpenPairing) {
                Icon(Icons.Outlined.PersonAdd, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(4.dp))
                Text(stringResource(R.string.ui_sparovat_uzel), color = Color(0xFF2DD4BF), fontWeight = FontWeight.Bold)
            }
        }

        if (contacts.isEmpty()) {
            Card(
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, Color(0xFF1E293B)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0B111C)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp)) {
                    Text(stringResource(R.string.ui_zatim_nemate_zadne_sparovane_p2p_kontakty),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.Bold,
                        color = Color.White
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(stringResource(R.string.ui_klepnete_na_qr_parovani_pro_zobrazeni),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        } else {
            contacts.forEachIndexed { idx, c ->
                val hasSentData = c.identity in dailyAuthors || c.identity in actsByAuthor
                val nodeAccent = if (hasSentData) Color(0xFF38BDF8) else Color(0xFF10B981)
                Card(
                    shape = RoundedCornerShape(18.dp),
                    border = BorderStroke(1.dp, nodeAccent.copy(alpha = 0.32f)),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFF0C121E)),
                    modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                ) {
                    ContentWithActions(
                        Modifier.fillMaxWidth()
                            .background(Brush.horizontalGradient(listOf(nodeAccent.copy(alpha = 0.10f), Color.Transparent)))
                            .padding(14.dp),
                        actions = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    modifier = Modifier
                                        .background(nodeAccent.copy(alpha = 0.15f), RoundedCornerShape(10.dp))
                                        .padding(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Icon(
                                        if (hasSentData) Icons.Outlined.Share else Icons.Outlined.CheckCircle,
                                        contentDescription = null,
                                        tint = nodeAccent,
                                        modifier = Modifier.size(13.dp)
                                    )
                                    Spacer(Modifier.width(4.dp))
                                    Text(
                                        if (hasSentData) tr("Sdílíte", "You share") else tr("Ověřeno", "Verified"),
                                        style = MaterialTheme.typography.labelSmall,
                                        fontWeight = FontWeight.Bold,
                                        color = nodeAccent
                                    )
                                }
                                IconButton(
                                    onClick = { contactToDelete = c },
                                    modifier = Modifier.size(48.dp)
                                ) {
                                    Icon(
                                        Icons.Outlined.DeleteOutline,
                                        contentDescription = tr("Odebrat kontakt", "Remove contact"),
                                        tint = Color(0xFF94A3B8),
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        },
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Box(
                                modifier = Modifier
                                    .size(42.dp)
                                    .background(nodeAccent.copy(alpha = 0.18f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    c.displayName.take(1).uppercase(),
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = nodeAccent
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Text(
                                    c.displayName,
                                    style = MaterialTheme.typography.titleSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = Color.White
                                )
                                Text(
                                    tr("Kontrolní kód: ${c.fingerprint}", "Check code: ${c.fingerprint}"),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = Color(0xFF94A3B8),
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                    ContactServerLine(sl, c)
                }
            }
        }
        contactActionMessage?.let { msg ->
            Spacer(Modifier.height(8.dp))
            Text(
                msg,
                style = MaterialTheme.typography.bodySmall,
                color = if (contactActionIsError) Color(0xFFEF4444) else Color(0xFF2DD4BF)
            )
        }
        contactToDelete?.let { target ->
            AlertDialog(
                onDismissRequest = { contactToDelete = null },
                containerColor = Color(0xFF0A101B),
                titleContentColor = Color.White,
                textContentColor = Color(0xFFCBD5E1),
                title = { Text(tr("Odebrat kontakt ${target.displayName}?", "Remove contact ${target.displayName}?"), fontWeight = FontWeight.ExtraBold) },
                text = {
                    DialogText(stringResource(R.string.ui_zrusi_se_aktivni_sdileni_pro_tento),
                        style = MaterialTheme.typography.bodySmall
                    )
                },
                confirmButton = {
                    Button(
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFEF4444)),
                        onClick = {
                            contactToDelete = null
                            scope.launch {
                                val res = withContext(Dispatchers.IO) {
                                    sl.shareService.deleteContact(target.identity)
                                }
                                res.onSuccess {
                                    contactActionIsError = false
                                    contactActionMessage = tr("Kontakt „${target.displayName}“ byl odebrán.", "Contact “${target.displayName}” was removed.")
                                }.onFailure { err ->
                                    contactActionIsError = true
                                    contactActionMessage = err.message ?: tr("Kontakt se nepodařilo odebrat.", "The contact could not be removed.")
                                }
                            }
                        }
                    ) {
                        Text(stringResource(R.string.ui_odebrat), fontWeight = FontWeight.Bold)
                    }
                },
                dismissButton = {
                    TextButton(onClick = { contactToDelete = null }) {
                        Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
                    }
                }
            )
        }
        Spacer(Modifier.height(16.dp))
    }
}

@Composable
private fun GroupTreeFolderCard(
    icon: ImageVector,
    title: String,
    subtitle: String,
    memberNames: List<String>,
    sharedDailyCount: Int,
    sharedActivitiesCount: Int,
    activeCategoriesCount: Int,
    accentColor: Color,
    bgImageRes: Int = R.drawable.img_nordic_wellness_hero,
    onClick: () -> Unit,
) {
    Card(
        shape = RoundedCornerShape(22.dp),
        border = BorderStroke(1.dp, accentColor.copy(alpha = 0.45f)),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF090F1A)),
        modifier = Modifier
            .fillMaxWidth()
            .padding(vertical = 6.dp)
            .clickable { onClick() }
    ) {
        Box(Modifier.fillMaxWidth()) {
            ArtworkImage(
                res = bgImageRes,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.matchParentSize(),
                alpha = 0.32f
            )
            Canvas(Modifier.matchParentSize()) {
                drawRect(
                    brush = Brush.horizontalGradient(
                        listOf(Color(0xE6080D17), Color(0xCC0A111E), Color(0x990A111E))
                    )
                )
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(accentColor.copy(alpha = 0.24f), Color.Transparent),
                        center = Offset(size.width * 0.9f, size.height * 0.2f),
                        radius = size.width * 0.45f
                    ),
                    center = Offset(size.width * 0.9f, size.height * 0.2f),
                    radius = size.width * 0.45f
                )
            }

            Column(Modifier.padding(16.dp)) {
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Box(
                            modifier = Modifier
                                .size(46.dp)
                                .background(accentColor.copy(alpha = 0.20f), RoundedCornerShape(14.dp)),
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(icon, contentDescription = null, tint = accentColor, modifier = Modifier.size(24.dp))
                        }
                        Spacer(Modifier.width(12.dp))
                        Column {
                            Text(
                                title,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White
                            )
                            Text(
                                subtitle,
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFCBD5E1)
                            )
                        }
                    }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier
                            .padding(start = 6.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(accentColor.copy(alpha = 0.18f))
                            .padding(horizontal = 10.dp, vertical = 5.dp)
                    ) {
                        Text(stringResource(R.string.ui_otevrit),
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = accentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                        Text(
                            " ›",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.Bold,
                            color = accentColor,
                            maxLines = 1,
                            softWrap = false
                        )
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Avatarové kroužky členů + výčet jmen
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy((-6).dp)) {
                        memberNames.take(5).forEachIndexed { i, mName ->
                            Box(
                                modifier = Modifier
                                    .size(24.dp)
                                    .background(
                                        if (i == 0) accentColor else Color(0xFF1E293B),
                                        CircleShape
                                    ),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    mName.take(1).uppercase(),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = if (i == 0) Color(0xFF06101A) else Color.White,
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    Text(
                        "${pluralStringResource(R.plurals.ui2_members, memberNames.size, memberNames.size)}: ${memberNames.joinToString(", ")}",
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFE2E8F0),
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis
                    )
                }

                Spacer(Modifier.height(10.dp))

                // Souhrnné štítky sdílených dat ve skupině
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .background(Color(0xFF0F172A).copy(alpha = 0.85f), RoundedCornerShape(9.dp))
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.Equalizer, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                tr("Metriky: $sharedDailyCount přátel", "Metrics: $sharedDailyCount friends"),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = Color(0xFF38BDF8),
                                fontSize = 10.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .background(Color(0xFF0F172A).copy(alpha = 0.85f), RoundedCornerShape(9.dp))
                            .padding(horizontal = 9.dp, vertical = 4.dp)
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.AutoMirrored.Outlined.DirectionsRun, contentDescription = null, tint = Color(0xFF10B981), modifier = Modifier.size(13.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(
                                pluralStringResource(R.plurals.ui2_activities, sharedActivitiesCount, sharedActivitiesCount),
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = JetBrainsMonoFamily,
                                color = Color(0xFF10B981),
                                fontSize = 10.sp,
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                    }
                    if (activeCategoriesCount > 0) {
                        Box(
                            modifier = Modifier
                                .background(accentColor.copy(alpha = 0.20f), RoundedCornerShape(9.dp))
                                .padding(horizontal = 9.dp, vertical = 4.dp)
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Outlined.Share, contentDescription = null, tint = accentColor, modifier = Modifier.size(13.dp))
                                Spacer(Modifier.width(4.dp))
                                Text(
                                    pluralStringResource(R.plurals.ui2_sharing_sections, activeCategoriesCount, activeCategoriesCount),
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = accentColor,
                                    fontSize = 10.sp,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * ÚROVEŇ 2 (Detail rozkliknuté skupiny):
 * Po rozkliknutí skupiny ze stromu zobrazí drobečkovou navigaci a rozdělí data skupiny na:
 * 0 -> Sdílené metriky (společný graf + žebříček členů skupiny)
 * 1 -> Sdílené aktivity (aktivity členů této skupiny + Compare)
 * 2 -> Členové & Co sdílím (správa členů a kategorií sdílených do této skupiny)
 */
@Composable
private fun GroupDetailBranchView(
    sl: ServiceLocator,
    groupId: String,
    currentGroup: Group?,
    meId: String,
    contacts: List<ContactRow>,
    activeGrants: List<ShareGrant>,
    receivedDaily: List<ReceivedRow>,
    receivedActs: List<ReceivedRow>,
    myActs: List<app.pulse4.android.data.ActivitySummaryRow>,
    onBackToTree: () -> Unit,
    onOpenPairing: () -> Unit,
    onOpenAddFamily: () -> Unit,
    onOpenSharingOverview: () -> Unit = {},
    onOpenActivity: (String) -> Unit,
    onCompareActivities: (List<String>) -> Unit,
) {
    var activeTab by rememberSaveable { mutableStateOf(0) } // 0 = Metriky, 1 = Aktivity, 2 = Členové & Sdílení
    // Review H2-V01: members whose key an admin passed on are shown under the name they paired with the admin with.
    val passedOn by io(currentGroup) { sl.shareService.circleKeys.byIdentity() }
    val passedOnWords = PassedOnWords.of(androidx.compose.ui.platform.LocalResources.current)
    val circleContacts = remember(contacts, passedOn, passedOnWords) { withPassedOnMembers(contacts, passedOn.orEmpty().values, passedOnWords) }

    val participantIds = remember(currentGroup, contacts, meId, receivedDaily) {
        if (currentGroup != null) {
            currentGroup.members.toList()
        } else {
            (listOf(meId) + contacts.map { it.identity } + receivedDaily.map { it.author }).distinct()
        }
    }

    val groupTitle = currentGroup?.name ?: tr("Všichni spárovaní přátelé", "All paired friends")
    val memberNames = remember(participantIds, circleContacts, meId) {
        participantIds.map { id ->
            if (id == meId) tr("Já", "Me") else circleContacts.firstOrNull { it.identity == id }?.displayName ?: id.take(8)
        }
    }
    val headerBgRes = if (currentGroup == null) R.drawable.img_nordic_wellness_hero else R.drawable.img_alpine_trail_hero

    // Posouvá se celá obrazovka: pevná hlavička by na malém displeji s velkým písmem nenechala na obsah místo.
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        // Atmosférická Hero hlavička rozkliknuté skupiny se skleněným přepínačem sekcí
        Card(
            shape = RoundedCornerShape(22.dp),
            border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.40f)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF080E18)),
            modifier = Modifier.fillMaxWidth()
        ) {
            Box(Modifier.fillMaxWidth()) {
                ArtworkImage(
                    res = headerBgRes,
                    contentDescription = null,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.matchParentSize(),
                    alpha = 0.38f
                )
                Canvas(Modifier.matchParentSize()) {
                    drawRect(
                        brush = Brush.verticalGradient(
                            listOf(Color(0x99060B13), Color(0xD9080E18), Color(0xF5080E18))
                        )
                    )
                }

                Column(Modifier.padding(14.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF0F1F32).copy(alpha = 0.85f))
                                .clickable { onBackToTree() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = tr("Zpět na kruhy", "Back to circles"),
                                tint = Color(0xFF38BDF8),
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.ui_kruhy),
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.Bold,
                                color = Color(0xFF38BDF8),
                                maxLines = 1,
                                softWrap = false
                            )
                        }
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                groupTitle,
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.ExtraBold,
                                color = Color.White,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                "${pluralStringResource(R.plurals.ui2_members, participantIds.size, participantIds.size)} · ${memberNames.joinToString(", ")}",
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFFCBD5E1),
                                maxLines = 3,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    Spacer(Modifier.height(10.dp))

                    // 3 skleněné segmentové záložky uvnitř rozkliknuté skupiny
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        val branchTabs = listOf(
                            Triple(0, tr("Metriky", "Metrics"), Icons.Outlined.Equalizer),
                            Triple(1, tr("Aktivity", "Activities"), Icons.AutoMirrored.Outlined.DirectionsRun),
                            Triple(2, tr("Členové", "Members"), Icons.Outlined.People)
                        )
                        branchTabs.forEach { (idx, label, icon) ->
                            val selected = activeTab == idx
                            Card(
                                shape = RoundedCornerShape(12.dp),
                                border = BorderStroke(
                                    1.dp,
                                    if (selected) Color(0xFF38BDF8) else Color(0xFF1E293B)
                                ),
                                colors = CardDefaults.cardColors(
                                    containerColor = if (selected) Color(0xFF0E2942) else Color(0xFF0B121E).copy(alpha = 0.78f)
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .clickable { activeTab = idx }
                            ) {
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 8.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.Center,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(
                                        icon,
                                        contentDescription = null,
                                        tint = if (selected) Color(0xFF38BDF8) else Color(0xFF94A3B8),
                                        modifier = Modifier.size(15.dp)
                                    )
                                    Spacer(Modifier.width(5.dp))
                                    Text(
                                        label,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (selected) FontWeight.ExtraBold else FontWeight.Medium,
                                        color = if (selected) Color.White else Color(0xFF94A3B8),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        // Review B-13: a claim to take over the circle, or the prompt to name a co-admin.
        if (currentGroup != null) CircleSuccessionSection(sl, currentGroup, meId, circleContacts)
        if (currentGroup != null) CircleGoalSection(sl, currentGroup, meId, circleContacts, receivedActs)

        when (activeTab) {
            0 -> GroupMetricsComparisonSection(
                sl = sl,
                groupTitle = groupTitle,
                participantIds = participantIds,
                meId = meId,
                contacts = circleContacts,
                receivedDaily = receivedDaily
            )
            1 -> GroupSharedActivitiesSection(
                contacts = circleContacts,
                participantIds = participantIds,
                receivedActs = receivedActs,
                myActs = myActs,
                onOpenActivity = onOpenActivity,
                onCompareActivities = onCompareActivities
            )
            else -> GroupBranchMembersAndSharingSection(
                sl = sl,
                groupId = groupId,
                currentGroup = currentGroup,
                meId = meId,
                participantIds = participantIds,
                contacts = contacts,
                passedOn = passedOn.orEmpty(),
                activeGrants = activeGrants,
                onOpenPairing = onOpenPairing,
                onOpenAddFamily = onOpenAddFamily,
                onOpenSharingOverview = onOpenSharingOverview,
                onBackToTree = onBackToTree
            )
        }
    }
}

/**
 * Sekce 0 uvnitř rozkliknuté skupiny: Sdílené metriky (Grafana Multi-Series graf + žebříček členů).
 */
@Composable
private fun GroupMetricsComparisonSection(
    sl: ServiceLocator,
    groupTitle: String,
    participantIds: List<String>,
    meId: String,
    contacts: List<ContactRow>,
    receivedDaily: List<ReceivedRow>,
) {
    val units by sl.settings.unitSystemFlow.collectAsStateWithLifecycle()
    var activeField by rememberSaveable { mutableStateOf(Field.HRV_DAILY) }
    var windowDays by rememberSaveable { mutableStateOf(7) }

    val palette = listOf(
        Color(0xFF10B981), // Emerald (Já)
        Color(0xFF38BDF8), // Cyan
        Color(0xFFF59E0B), // Amber
        Color(0xFFEC4899), // Pink
        Color(0xFFC4B5FD), // Violet (pairwise CIEDE2000 >= 25 with the rest, see SeriesColorAllocator)
        Color(0xFF2563EB)  // Royal Blue
    )

    val metricTypeForField = when (activeField) {
        Field.WEIGHT -> MetricType.WEIGHT
        Field.SLEEP_DURATION -> MetricType.SLEEP_DURATION
        Field.HRV_DAILY -> MetricType.HRV
        Field.BB_LAST -> MetricType.BODY_BATTERY
        Field.HR_DAILY -> MetricType.RESTING_HEART_RATE
        else -> MetricType.STEPS
    }

    val unitSuffix = when (activeField) {
        Field.WEIGHT -> fmt.weightUnit()
        Field.SLEEP_DURATION -> "h"
        Field.HRV_DAILY -> "ms"
        Field.BB_LAST -> "b."
        Field.HR_DAILY -> "bpm"
        else -> ""
    }

    // Stejný „dnes“ jako ostatní obrazovky (pásmo z Nastavení, přepnutí o půlnoci), H1-13.
    val groupToday by rememberToday(sl)
    val myDataByDate by io(listOf(activeField, windowDays, units, groupToday)) {
        val today = groupToday
        val obs = if (metricTypeForField == MetricType.WEIGHT) {
            runCatchingCancellable { sl.withings.trend(MetricType.WEIGHT, windowDays) }.getOrDefault(emptyList())
        } else {
            sl.db.observations().forRange(today.minusDays((windowDays - 1).toLong()).toString(), today.toString()).map { it.toDomain() }
        }
        val dates = (0 until windowDays).map { today.minusDays((windowDays - 1 - it).toLong()).toString() }
        val byDate = obs.filter { it.type == metricTypeForField && !it.deleted }.groupBy { it.localDate }
        dates to dates.associateWith { d -> Aggregation.value(metricTypeForField, byDate[d].orEmpty()) }
    }

    val datesAxis = myDataByDate?.first ?: (0 until windowDays).map {
        groupToday.minusDays((windowDays - 1 - it).toLong()).toString()
    }
    val myMap = myDataByDate?.second.orEmpty()

    // Sdílené denní projekce se dekódují jednou a mimo hlavní vlákno (ne při každé změně pole / okna v kompozici).
    val dailyFieldsByAuthor by produceState(
        initialValue = emptyMap<String, Map<String, Map<Field, Double>>>(),
        receivedDaily,
    ) {
        value = withContext(Dispatchers.Default) {
            val out = HashMap<String, HashMap<String, MutableMap<Field, Double>>>()
            for (r in receivedDaily) {
                val sp = runCatchingCancellable { Wire.json.decodeFromString(SharedProjection.serializer(), r.payload) }.getOrNull() ?: continue
                // Sloučení více projekcí téhož dne (např. z různých grantů), aby novější nepřepsala pole starší.
                val dayMap = out.getOrPut(r.author) { HashMap() }.getOrPut(sp.date) { HashMap() }
                for ((field, elem) in sp.fields) {
                    val v = (elem as? JsonPrimitive)?.doubleOrNull ?: continue
                    if (v.isFinite()) dayMap[field] = v
                }
            }
            out
        }
    }

    val multiSeries = remember(participantIds, dailyFieldsByAuthor, myMap, datesAxis, activeField, contacts, meId, units) {
        participantIds.mapIndexed { idx, memberId ->
            val isMe = memberId == meId
            val name = if (isMe) tr("Já", "Me") else contacts.firstOrNull { it.identity == memberId }?.displayName ?: memberId.take(8)
            val color = palette[idx % palette.size]

            val valuesForDates: List<Double?> = if (isMe) {
                datesAxis.map { d ->
                    val raw = myMap[d]
                    when (activeField) {
                        Field.SLEEP_DURATION -> raw?.div(3600.0)
                        Field.WEIGHT -> raw?.let(fmt::convertWeight)
                        else -> raw
                    }
                }
            } else {
                val byDateFields = dailyFieldsByAuthor[memberId].orEmpty()

                datesAxis.map { d ->
                    val raw = byDateFields[d]?.get(activeField)
                    when (activeField) {
                        Field.SLEEP_DURATION -> raw?.div(3600.0)
                        Field.WEIGHT -> raw?.let(fmt::convertWeight)
                        else -> raw
                    }
                }
            }

            SeriesItem(
                id = memberId,
                label = name,
                color = color,
                values = valuesForDates,
                unit = unitSuffix
            )
        }
    }

    val fieldMotifBg = when (activeField) {
        Field.HRV_DAILY -> R.drawable.img_motif_hrv_autonomic
        Field.SLEEP_DURATION -> R.drawable.img_motif_sleep_night
        Field.BB_LAST -> R.drawable.img_motif_body_battery
        Field.HR_DAILY -> R.drawable.img_motif_heart_pulse
        Field.WEIGHT -> R.drawable.img_motif_body_silhouette
        else -> R.drawable.img_nordic_wellness_hero
    }

    Column {
        // Výběr metriky a časového okna
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            listOf(
                Triple(Field.HRV_DAILY, "HRV", PulseIcons.Hrv),
                Triple(Field.SLEEP_DURATION, tr("Spánek", "Sleep"), PulseIcons.Sleep),
                Triple(Field.BB_LAST, "Body Battery", PulseIcons.BodyBattery),
                Triple(Field.HR_DAILY, tr("Klidový tep", "Resting heart rate"), PulseIcons.HeartRate),
                Triple(Field.WEIGHT, tr("Váha", "Weight"), PulseIcons.Weight)
            ).forEach { (f, label, icon) ->
                FilterChip(
                    selected = activeField == f,
                    onClick = { activeField = f },
                    leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(16.dp)) },
                    label = { Text(label, fontWeight = if (activeField == f) FontWeight.Bold else FontWeight.Normal) }
                )
            }
        }

        FlowRow(
            Modifier.fillMaxWidth().padding(vertical = 2.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            itemVerticalAlignment = Alignment.CenterVertically
        ) {
            Text(stringResource(R.string.ui_casove_okno_telemetrie),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF94A3B8)
            )
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                listOf(7, 14, 30).forEach { d ->
                    FilterChip(
                        selected = windowDays == d,
                        onClick = { windowDays = d },
                        label = { Text("${d}d", fontFamily = JetBrainsMonoFamily) }
                    )
                }
            }
        }

        // Společný Grafana MultiSeries graf členů skupiny – výchozí je společná osa (skutečné naměřené hodnoty)
        MultiSeriesLineChart(
            series = multiSeries,
            xLabels = datesAxis.map { it.takeLast(5) },
            title = "$groupTitle · ${pluralStringResource(R.plurals.sharing_days, windowDays, windowDays)}",
            infoKey = ChartKey.GROUP_COMPARE,
            defaultIndependentScale = false
        )

        Spacer(Modifier.height(10.dp))
        val isRanked = isRankedGroupField(activeField)
        SectionTitle(
            if (isRanked) tr("Žebříček a statistiky členů kruhu (${participantIds.size})", "Ranking and statistics of circle members (${participantIds.size})")
            else tr("Přehled hodnot členů kruhu (${participantIds.size})", "Overview of circle members' values (${participantIds.size})"),
            icon = if (isRanked) Icons.Outlined.EmojiEvents else Icons.Outlined.People
        )

        // Pořadí podle hodnot jednoho dne (posledního, kdy mají data všichni), jinak podle průměru za okno; u člena
        // den poslední hodnoty a důvod prázdného stavu (H1-V08, CircleLeaderboard).
        val leaderboard = remember(participantIds, multiSeries, dailyFieldsByAuthor, datesAxis, activeField, meId, isRanked) {
            val members = participantIds.map { memberId ->
                val values = multiSeries.firstOrNull { it.id == memberId }?.values.orEmpty()
                val byDay = if (memberId == meId) null else dailyFieldsByAuthor[memberId].orEmpty()
                val lastWithField = byDay?.filterValues { activeField in it }?.keys?.maxOrNull()
                val gap = when {
                    byDay == null -> CircleLeaderboard.Gap.NONE
                    byDay.isEmpty() -> CircleLeaderboard.Gap.NOTHING_SHARED
                    lastWithField == null -> CircleLeaderboard.Gap.NOT_SHARING_FIELD
                    else -> CircleLeaderboard.Gap.NO_DATA_IN_WINDOW
                }
                CircleLeaderboard.Member(memberId, values, gap, lastWithField)
            }
            CircleLeaderboard.build(datesAxis, members, ranked = isRanked, lowerIsBetter = activeField == Field.HR_DAILY)
        }
        CircleLeaderboard.basisNote(leaderboard, fmt)?.let { note ->
            Text(note, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8))
        }

        val orderedParticipants = remember(leaderboard, participantIds, contacts, meId, isRanked) {
            val origIndex = participantIds.withIndex().associate { (i, id) -> id to i }
            val items = leaderboard.entries.map { (origIndex[it.memberId] ?: 0) to it }
            if (isRanked) {
                items
            } else {
                // U tělesných / individuálních metrik (např. váha) bez pořadí: nejdřív Já, pak podle jména.
                items.sortedWith(
                    compareByDescending<Pair<Int, CircleLeaderboard.Entry>> { it.second.memberId == meId }
                        .thenByDescending { it.second.shown != null }
                        .thenBy { (_, e) ->
                            (contacts.firstOrNull { it.identity == e.memberId }?.displayName ?: e.memberId).lowercase()
                        }
                )
            }
        }

        orderedParticipants.forEach { (origIdx, entry) ->
            val memberId = entry.memberId
            val isMe = memberId == meId
            val contact = contacts.firstOrNull { it.identity == memberId }
            val displayShort = if (isMe) tr("Já", "Me") else contact?.displayName ?: memberId.take(8)
            val memberName = if (isMe) tr("Já (vlastník)", "Me (owner)") else contact?.displayName ?: (memberId.take(8) + "…")
            val memberColor = palette[origIdx % palette.size]
            val latestVal = entry.shown
            val avgVal = entry.average

            Card(
                modifier = Modifier.fillMaxWidth().padding(vertical = 5.dp),
                shape = RoundedCornerShape(18.dp),
                border = BorderStroke(1.dp, memberColor.copy(alpha = 0.45f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B))
            ) {
                Box(Modifier.fillMaxWidth()) {
                    ArtworkImage(
                        res = fieldMotifBg,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.matchParentSize(),
                        alpha = 0.22f
                    )
                    Canvas(Modifier.matchParentSize()) {
                        drawRect(
                            brush = Brush.horizontalGradient(
                                listOf(Color(0xEB090E18), Color(0xCC0A101B), memberColor.copy(alpha = 0.14f))
                            )
                        )
                    }
                    Row(
                        Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                            val badgeText = when {
                                isRanked -> entry.rank?.let { "#$it" } ?: "—"
                                isMe -> tr("Já", "Me")
                                else -> memberInitials(displayShort)
                            }
                            Box(
                                modifier = Modifier
                                    .size(34.dp)
                                    .background(memberColor.copy(alpha = 0.22f), CircleShape),
                                contentAlignment = Alignment.Center
                            ) {
                                Text(
                                    badgeText,
                                    style = MaterialTheme.typography.labelMedium,
                                    fontFamily = JetBrainsMonoFamily,
                                    fontWeight = FontWeight.ExtraBold,
                                    color = memberColor
                                )
                            }
                            Spacer(Modifier.width(12.dp))
                            Column {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Box(Modifier.size(8.dp).background(memberColor, CircleShape))
                                    Spacer(Modifier.width(6.dp))
                                    Text(
                                        memberName,
                                        style = MaterialTheme.typography.titleSmall,
                                        fontWeight = FontWeight.ExtraBold,
                                        color = Color.White
                                    )
                                }
                                Text(
                                    CircleLeaderboard.memberStatus(entry, isMe, windowDays, fmt),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color(0xFF94A3B8)
                                )
                            }
                        }

                        Column(horizontalAlignment = Alignment.End) {
                            val formattedLatest = if (latestVal != null) {
                                formatGroupFieldValue(activeField, latestVal)
                            } else "—"
                            Text(
                                formattedLatest,
                                style = MaterialTheme.typography.titleMedium,
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = FontWeight.ExtraBold,
                                color = if (latestVal != null) memberColor else MutedText
                            )
                            CircleLeaderboard.valueNote(entry, fmt)?.let { note ->
                                Text(note, style = MaterialTheme.typography.labelSmall, color = Color(0xFF94A3B8), fontSize = 10.sp)
                            }
                            if (avgVal != null && entry.count >= 2) {
                                val rangeDecimals = if (activeField == Field.WEIGHT || activeField == Field.SLEEP_DURATION) 1 else 0
                                Text(
                                    "Ø ${formatGroupFieldValue(activeField, avgVal)} · ${fmt.number(entry.min ?: avgVal, rangeDecimals)}–${fmt.number(entry.max ?: avgVal, rangeDecimals)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = Color(0xFFCBD5E1),
                                    fontSize = 10.sp
                                )
                            }
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Určuje, zda u dané metriky dává smysl řadit členy kruhu do soutěžního žebříčku (#1, #2, …).
 * Váha a další metriky tělesné kompozice znamenají pro každého člověka něco jiného,
 * proto se zobrazují jen jako neutrální přehled bez pořadí.
 */
internal fun isRankedGroupField(field: Field): Boolean =
    field.category != app.pulse4.sharing.Category.BODY_COMPOSITION

private fun memberInitials(name: String): String {
    val parts = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.isEmpty() -> "?"
        parts.size == 1 -> parts[0].take(2).uppercase()
        else -> "${parts[0].first()}${parts[1].first()}".uppercase()
    }
}

private fun formatGroupFieldValue(field: Field, value: Double): String = when (field) {
    Field.SLEEP_DURATION -> fmt.sleep(value * 3600.0)
    Field.WEIGHT -> "${fmt.number(value, 1)} ${fmt.weightUnit()}"
    Field.HRV_DAILY -> "${fmt.number(value, 0)} ms"
    Field.HR_DAILY -> "${fmt.number(value, 0)} bpm"
    Field.BB_LAST -> "${fmt.number(value, 0)} b."
    else -> fmt.number(value, 0)
}

/**
 * Sekce 1 uvnitř rozkliknuté skupiny: Dedikovaný feed společných aktivit členů skupiny + Compare.
 */
@Composable
private fun GroupSharedActivitiesSection(
    contacts: List<ContactRow>,
    participantIds: List<String>,
    receivedActs: List<ReceivedRow>,
    myActs: List<app.pulse4.android.data.ActivitySummaryRow>,
    onOpenActivity: (String) -> Unit,
    onCompareActivities: (List<String>) -> Unit,
) {
    var filterMode by rememberSaveable { mutableStateOf(0) } // 0 = Vše v kruhu, 1 = Od členů kruhu, 2 = Moje
    var selectedActsForCompare by rememberSaveable(stateSaver = StringSetSaver) { mutableStateOf(setOf<String>()) }

    val contactsMap = remember(contacts) { contacts.associate { it.identity to it.displayName } }
    val participantSet = remember(participantIds) { participantIds.toSet() }
    val allActivities by produceState<List<UnifiedActivityItem>>(
        initialValue = emptyList(),
        myActs,
        receivedActs,
        contactsMap,
        participantSet
    ) {
        value = withContext(Dispatchers.Default) {
            val zoneCache = HashMap<String, ZoneId>()
            val defaultZone = ZoneId.systemDefault()
            val shared = receivedActs.filter {
                it.author in participantSet && !app.pulse4.android.di.ImportService.isMultisportLegId(it.objectId)
            }.mapNotNull { r ->
                val p = runCatchingCancellable { Wire.json.decodeFromString(ActivityProjection.serializer(), r.payload) }.getOrNull() ?: return@mapNotNull null
                val sp = runCatchingCancellable { Sport.valueOf(p.sport) }.getOrDefault(Sport.OTHER)
                val cName = contactsMap[r.author] ?: r.author.take(8)
                UnifiedActivityItem(
                    key = "shared:${r.author}:${r.objectId}",
                    sport = sp,
                    title = "${sp.czechName()} · $cName",
                    ownerName = cName,
                    isShared = true,
                    startUtcMs = p.startUtcMs,
                    localDate = p.localDate,
                    distanceM = p.distanceM,
                    movingTimeS = p.movingTimeS?.takeIf { it > 0.0 } ?: p.totalTimeS,
                    ascentM = p.ascentM,
                    avgHeartRate = p.avgHeartRate,
                    maxHeartRate = null
                )
            }
            val mine = filterTopLevelGroupActivities(myActs).take(15).mapNotNull { row ->
                if (row.title != null) {
                    val sp = runCatchingCancellable { Sport.valueOf(row.sport) }.getOrDefault(Sport.OTHER)
                    val zone = row.zoneId?.let { zid ->
                        zoneCache.getOrPut(zid) { runCatchingCancellable { ZoneId.of(zid) }.getOrDefault(defaultZone) }
                    } ?: defaultZone
                    UnifiedActivityItem(
                        key = row.id,
                        sport = sp,
                        title = tr("${row.title} · Já", "${row.title} · Me"),
                        ownerName = tr("Já", "Me"),
                        isShared = false,
                        startUtcMs = row.startUtcMs,
                        localDate = Instant.ofEpochMilli(row.startUtcMs).atZone(zone).toLocalDate().toString(),
                        distanceM = row.distanceM,
                        movingTimeS = row.effectiveMovingTimeS(),
                        ascentM = row.ascentM,
                        avgHeartRate = row.avgHeartRate,
                        maxHeartRate = row.maxHeartRate,
                        caloriesKcal = row.caloriesKcal,
                        aerobicTe = row.aerobicTe,
                        trainingLoad = row.trainingLoad,
                        zoneId = row.zoneId,
                    )
                } else {
                    val a = row.json?.let { js -> runCatchingCancellable { Wire.json.decodeFromString(Activity.serializer(), js) }.getOrNull() } ?: return@mapNotNull null
                    val zone = zoneCache.getOrPut(a.zoneId) { runCatchingCancellable { ZoneId.of(a.zoneId) }.getOrDefault(defaultZone) }
                    UnifiedActivityItem(
                        key = a.id,
                        sport = a.sport,
                        title = tr("${a.title ?: a.sport.czechName()} · Já", "${a.title ?: a.sport.czechName()} · Me"),
                        ownerName = tr("Já", "Me"),
                        isShared = false,
                        startUtcMs = a.startUtcMs,
                        localDate = Instant.ofEpochMilli(a.startUtcMs).atZone(zone).toLocalDate().toString(),
                        distanceM = a.distanceM,
                        movingTimeS = a.movingTimeS?.takeIf { it > 0.0 } ?: a.totalTimeS,
                        ascentM = a.ascentM,
                        avgHeartRate = a.avgHeartRate,
                        maxHeartRate = a.maxHeartRate,
                        caloriesKcal = a.caloriesKcal,
                        aerobicTe = a.aerobicTrainingEffect,
                        trainingLoad = a.trainingLoad,
                        zoneId = a.zoneId,
                    )
                }
            }
            // Sdílená aktivita bez přesného času na svém dni, ne pod všemi mými (H1-V01).
            sortActivitiesNewestFirst(shared + mine, defaultZone)
        }
    }

    val filtered = remember(allActivities, filterMode) {
        when (filterMode) {
            1 -> allActivities.filter { it.isShared }
            2 -> allActivities.filter { !it.isShared }
            else -> allActivities
        }
    }

    Column {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            FilterChip(
                selected = filterMode == 0,
                onClick = { filterMode = 0 },
                label = { Text(tr("Vše (${allActivities.size})", "All (${allActivities.size})")) }
            )
            FilterChip(
                selected = filterMode == 1,
                onClick = { filterMode = 1 },
                leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(tr("Od členů (${allActivities.count { it.isShared }})", "From members (${allActivities.count { it.isShared }})")) }
            )
            FilterChip(
                selected = filterMode == 2,
                onClick = { filterMode = 2 },
                leadingIcon = { Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.size(16.dp)) },
                label = { Text(tr("Moje (${allActivities.count { !it.isShared }})", "Mine (${allActivities.count { !it.isShared }})")) }
            )
        }

        if (selectedActsForCompare.isNotEmpty()) {
            Card(
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, Color(0xFF38BDF8)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2942)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp)
            ) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        tr("Vybráno ${selectedActsForCompare.size}/4", "Selected ${selectedActsForCompare.size}/4"),
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = FontWeight.Bold,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(onClick = { selectedActsForCompare = emptySet() }) {
                            Text(stringResource(R.string.ui_zrusit), maxLines = 1, softWrap = false)
                        }
                        Button(
                            enabled = selectedActsForCompare.size >= 2,
                            onClick = { onCompareActivities(selectedActsForCompare.toList()) }
                        ) {
                            Icon(Icons.AutoMirrored.Outlined.CompareArrows, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(tr("Porovnat (${selectedActsForCompare.size})", "Compare (${selectedActsForCompare.size})"), maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        } else {
            Text(stringResource(R.string.ui_zaskrtnete_2_az_4_aktivity_clenu),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFF94A3B8),
                modifier = Modifier.padding(vertical = 4.dp)
            )
        }

        if (filtered.isEmpty()) {
            Card(
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF131722)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp)
            ) {
                Column(Modifier.padding(16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(stringResource(R.string.ui_zatim_zadne_aktivity_v_tomto_filtru), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Bold)
                    Text(stringResource(R.string.ui_jakmile_clenove_tohoto_kruhu_nasdili_sve),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )
                }
            }
        } else {
            filtered.forEach { act ->
                val checked = act.key in selectedActsForCompare
                ActivityCardItem(
                    a = act,
                    isChecked = checked,
                    onToggleCompare = { c ->
                        selectedActsForCompare = if (c) {
                            if (selectedActsForCompare.size < 4) selectedActsForCompare + act.key else selectedActsForCompare
                        } else {
                            selectedActsForCompare - act.key
                        }
                    },
                    onClick = { onOpenActivity(act.key) }
                )
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Sekce 2 uvnitř rozkliknuté skupiny:
 * Správa členů této skupiny a přepínače kategorií dat, které JÁ sdílím s touto skupinou.
 */
@Composable
private fun GroupBranchMembersAndSharingSection(
    sl: ServiceLocator,
    groupId: String,
    currentGroup: Group?,
    meId: String,
    participantIds: List<String>,
    contacts: List<ContactRow>,
    passedOn: Map<String, app.pulse4.android.data.CircleMemberKey> = emptyMap(),
    activeGrants: List<ShareGrant>,
    onOpenPairing: () -> Unit,
    onOpenAddFamily: () -> Unit = {},
    onOpenSharingOverview: () -> Unit = {},
    onBackToTree: () -> Unit = {},
) {
    val scope = rememberCoroutineScope()
    // Review H2-V01: a member is named after the contact, or after the name the admin passed on with its key.
    fun nameOf(id: String): String =
        contacts.firstOrNull { it.identity == id }?.displayName ?: passedOn[id]?.name?.takeIf { it.isNotBlank() } ?: id.take(10)
    var notice by remember { mutableStateOf<String?>(null) }
    var selectedSourceMode by rememberSaveable { mutableStateOf(0) } // 0 = Všechny zdroje, 1 = Withings, 2 = Garmin
    var showHandoverDialog by remember { mutableStateOf(false) }
    var showDissolveConfirmDialog by remember { mutableStateOf(false) }
    val confirm = rememberConfirmAction()
    ConfirmActionHost(confirm)

    val isMinorAccount by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    val grantStateFlow = remember(sl) { sl.shareService.consentStateByGrant() }
    val grantStates by grantStateFlow.collectAsStateWithLifecycle(emptyMap())
    val isSelfAdmin = currentGroup != null && meId in currentGroup.effectiveAdmins

    // Dialog pro předání správy kruhu jinému členovi (poslední správce)
    if (showHandoverDialog && currentGroup != null) {
        val candidates = (currentGroup.members - meId).toList()
        var selectedTarget by remember { mutableStateOf(candidates.firstOrNull()) }
        AlertDialog(
            onDismissRequest = { showHandoverDialog = false },
            containerColor = Color(0xFF0A101B),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = {
                Text(stringResource(R.string.ui_predat_spravu_kruhu), fontWeight = FontWeight.ExtraBold)
            },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        tr(
                            "Jste poslední správce kruhu '${currentGroup.name}'. Před odchodem vyberte nástupce, kterému předáte správu. Zůstáváte správcem, dokud nástupce převzetí nepotvrdí.",
                            "You are the last admin of the circle '${currentGroup.name}'. Before leaving, choose a successor to hand the management to. You stay admin until the successor confirms.",
                        ),
                        style = MaterialTheme.typography.bodySmall
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        candidates.forEach { candId ->
                            val cName = nameOf(candId)
                            FilterChip(
                                selected = selectedTarget == candId,
                                onClick = { selectedTarget = candId },
                                label = { Text(cName) }
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    enabled = selectedTarget != null,
                    onClick = {
                        val targetId = selectedTarget ?: return@Button
                        showHandoverDialog = false
                        scope.launch {
                            notice = withContext(Dispatchers.IO) {
                                sl.shareService.initiateAdminHandover(currentGroup.id, targetId).fold(
                                    onSuccess = {
                                        val cName = nameOf(targetId)
                                        tr(
                                            "Žádost o předání správy kruhu odeslána členovi '$cName'. Zůstáváte správcem, dokud ji nepotvrdí.",
                                            "A request to take over the circle was sent to '$cName'. You stay admin until they confirm it.",
                                        )
                                    },
                                    onFailure = { it.message ?: tr("Předání správy selhalo.", "Handing over the management failed.") }
                                )
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.ui_odeslat_predani), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showHandoverDialog = false }) {
                    Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
                }
            }
        )
    }

    // Dialog pro zrušení kruhu
    if (showDissolveConfirmDialog && currentGroup != null) {
        AlertDialog(
            onDismissRequest = { showDissolveConfirmDialog = false },
            containerColor = Color(0xFF0A101B),
            titleContentColor = Color.White,
            textContentColor = Color(0xFFCBD5E1),
            title = { Text(tr("Zrušit kruh '${currentGroup.name}'?", "Dissolve circle '${currentGroup.name}'?"), fontWeight = FontWeight.ExtraBold) },
            text = {
                DialogText(stringResource(R.string.ui_kruh_bude_rozpusten_a_vsechna_aktivni),
                    style = MaterialTheme.typography.bodySmall
                )
            },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF43F5E)),
                    onClick = {
                        showDissolveConfirmDialog = false
                        scope.launch {
                            val res = withContext(Dispatchers.IO) {
                                sl.shareService.dissolveCircle(currentGroup.id)
                            }
                            if (res.isSuccess) {
                                onBackToTree()
                            } else {
                                notice = res.exceptionOrNull()?.message ?: tr("Kruh se nepodařilo zrušit.", "The circle could not be dissolved.")
                            }
                        }
                    }
                ) {
                    Text(stringResource(R.string.ui_zrusit_kruh), fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showDissolveConfirmDialog = false }) {
                    Text(stringResource(R.string.ui_zpet), color = Color(0xFF94A3B8))
                }
            }
        )
    }

    // Popisek pod názvem se počítá z polí grantu (SharingCategoryText), aby říkal, co se opravdu sdílí.
    val categories = listOf(
        Triple(Category.SLEEP, tr("Spánek", "Sleep"), R.drawable.img_motif_sleep_night),
        Triple(Category.HRV, tr("HRV a regenerace", "HRV and recovery"), R.drawable.img_motif_hrv_autonomic),
        Triple(Category.BODY_BATTERY, "Body Battery", R.drawable.img_motif_body_battery),
        Triple(Category.HEART_RATE, tr("Klidový tep", "Resting heart rate"), R.drawable.img_motif_heart_pulse),
        Triple(Category.ACTIVITY, tr("Aktivity & GPS trasy", "Activities & GPS routes"), R.drawable.img_alpine_trail_hero),
        Triple(Category.BODY_COMPOSITION, tr("Váha & Tělo", "Weight & Body"), R.drawable.img_motif_body_silhouette)
    )

    val targetRecipients = remember(currentGroup, contacts, passedOn, meId) {
        if (currentGroup != null) {
            // Review H2-V01: only members this phone can reach; the others are named and offered once reachable.
            app.pulse4.sharing.MembershipPolicy.reachableTargets(currentGroup, meId, contacts.mapTo(HashSet()) { it.identity } + passedOn.keys)
        } else {
            contacts.map { it.identity }.toSet()
        }
    }
    val unpairedTargets = currentGroup?.let { g -> (g.members - meId - targetRecipients).sorted() }.orEmpty()
    val unpairedNote = if (unpairedTargets.isEmpty()) {
        ""
    } else {
        " " + androidx.compose.ui.res.pluralStringResource(
            R.plurals.circles_share_skips_unpaired, unpairedTargets.size, unpairedTargets.size,
            unpairedTargets.joinToString(", ") { nameOf(it) },
        )
    }

    Column {
        // Banner pro převzetí správy kruhu
        // Review B-12: an expired offer is not offered to the target; its initiator is told that it expired.
        val handoverNow = System.currentTimeMillis()
        if (currentGroup != null && currentGroup.pendingAdminHandover?.initiatedBy == meId &&
            app.pulse4.sharing.CircleAdminPolicy.isHandoverExpired(currentGroup, handoverNow)
        ) {
            Text(
                stringResource(R.string.consent_handover_expired),
                style = MaterialTheme.typography.labelSmall,
                color = Color(0xFFF59E0B),
                modifier = Modifier.padding(vertical = 4.dp),
            )
        }
        if (currentGroup != null && app.pulse4.sharing.CircleAdminPolicy.openHandoverFor(currentGroup, meId, handoverNow) != null) {
            val initiatorId = currentGroup.pendingAdminHandover!!.initiatedBy
            val initiatorName = nameOf(initiatorId)
            Card(
                shape = RoundedCornerShape(16.dp),
                border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.7f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF231807)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.AdminPanelSettings, contentDescription = null, tint = Color(0xFFF59E0B), modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_nabidka_prevzeti_spravy_kruhu), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.ExtraBold, color = Color.White)
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        tr("Správce $initiatorName vám předává správu tohoto kruhu.", "Admin $initiatorName is handing the management of this circle to you."),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFFDE68A)
                    )
                    Spacer(Modifier.height(8.dp))
                    Button(
                        onClick = {
                            scope.launch {
                                notice = withContext(Dispatchers.IO) {
                                    sl.shareService.acceptAdminHandover(currentGroup.id).fold(
                                        onSuccess = { tr(
                                            "Správa kruhu '${currentGroup.name}' byla úspěšně převzata.",
                                            "You have taken over the management of the circle '${currentGroup.name}'.",
                                        ) },
                                        onFailure = { it.message ?: tr("Převzetí správy selhalo.", "Taking over the management failed.") }
                                    )
                                }
                            }
                        },
                        colors = ButtonDefaults.buttonColors(containerColor = Color(0xFFF59E0B), contentColor = Color.Black),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.ui_prevzit_spravu_kruhu), fontWeight = FontWeight.ExtraBold)
                    }
                    ButtonNote(stringResource(R.string.note_circle_admin_accept))
                }
            }
        }

        notice?.let { msg ->
            Card(
                shape = RoundedCornerShape(14.dp),
                border = BorderStroke(1.dp, Color(0xFF38BDF8).copy(alpha = 0.5f)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0F2942)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Text(msg, Modifier.padding(12.dp), style = MaterialTheme.typography.bodySmall, color = Color.White)
            }
        }

        // 1. Přepínače kategorií sdílených do tohoto kruhu (pouze pro skutečné kruhy; virtuální 'Všichni přátelé' odkazuje na globální profil)
        if (currentGroup == null) {
            Card(
                shape = RoundedCornerShape(20.dp),
                border = BorderStroke(1.dp, Color(0xFF232A3B)),
                colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
                modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.Share, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.ui_prehled_vsech_sparovanych_pratel),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                    }
                    Text(stringResource(R.string.ui_vsichni_pratele_je_souhrnny_pohled_na),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF94A3B8)
                    )
                    Button(
                        onClick = onOpenSharingOverview,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.ui_otevrit_prehled_sdileni_a_opravneni))
                    }
                }
            }
        } else {
        Card(
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color(0xFF232A3B)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Outlined.Share, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(8.dp))
                    Text(
                        tr("Co sdílím do kruhu '${currentGroup.name}'", "What I share with the circle '${currentGroup.name}'"),
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.ExtraBold,
                        color = Color.White
                    )
                }
                Spacer(Modifier.height(4.dp))
                Text(stringResource(R.string.ui_zapnete_biometricke_domeny_ktere_chcete_automaticky_2),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF94A3B8)
                )

                if (isMinorAccount) {
                    Spacer(Modifier.height(8.dp))
                    Card(
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.5f)),
                        colors = CardDefaults.cardColors(containerColor = Color(0xFF1F1607)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(
                            tr(
                                "Účet nezletilého: každé nové nebo rozšířené sdílení se odešle rodiči ke schválení a zapne se až po jeho souhlasu. ",
                                "Minor's account: every new or extended sharing is sent to a parent for approval and turns on only with their consent. ",
                            ) +
                                tr(
                                    "Zúžení a vypnutí se projeví hned. Data, která už byla doručena, nemusí jít vzít zpět.",
                                    "Narrowing and turning off apply right away. Data already delivered may not be recoverable.",
                                ),
                            Modifier.padding(10.dp),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFFFDE68A)
                        )
                    }
                    ChildRequestsSection(sl = sl, groupId = currentGroup.id, onNotice = { notice = it })
                }

                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.ui_zdroj_dat_pro_nova_sdileni), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
                ) {
                    GrantEditor.SourceChoice.entries.forEachIndexed { mode, choice ->
                        FilterChip(
                            selected = selectedSourceMode == mode,
                            onClick = { selectedSourceMode = mode },
                            label = { Text(choice.label) }
                        )
                    }
                }
                ButtonNote(stringResource(R.string.note_share_source_new))

                var pendingGroupEnableCat by rememberSaveable { mutableStateOf<Pair<Category, String>?>(null) }
                var pendingGroupDisableCat by rememberSaveable { mutableStateOf<Pair<Category, String>?>(null) }
                var includeActRoute by rememberSaveable { mutableStateOf(false) }
                var includeActExactTime by rememberSaveable { mutableStateOf(false) }
                var includeActCharts by rememberSaveable { mutableStateOf(false) }

                pendingGroupEnableCat?.let { (cat, catTitle) ->
                    AlertDialog(
                        onDismissRequest = { pendingGroupEnableCat = null },
                        containerColor = Color(0xFF0A101B),
                        titleContentColor = Color.White,
                        textContentColor = Color(0xFFCBD5E1),
                        title = { Text(tr("Zapnout sdílení: $catTitle", "Turn on sharing: $catTitle"), fontWeight = FontWeight.ExtraBold) },
                        text = {
                            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                                Text(stringResource(R.string.ui_zapnutim_sdileni_do_kruhu_se_clenum),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFFFDE68A)
                                )
                                if (cat == Category.ACTIVITY) {
                                    Text(stringResource(R.string.ui_vychozi_volba_sdili_pouze_souhrn_aktivity),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = Color.White
                                    )
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = includeActRoute, onCheckedChange = { includeActRoute = it })
                                        Text(stringResource(R.string.ui_gps_trasa_muze_odhalit_polohu), style = MaterialTheme.typography.labelSmall)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = includeActExactTime, onCheckedChange = { includeActExactTime = it })
                                        Text(stringResource(R.string.ui_presny_cas_startu_a_konce), style = MaterialTheme.typography.labelSmall)
                                    }
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(checked = includeActCharts, onCheckedChange = { includeActCharts = it })
                                        Text(stringResource(R.string.sharing_activity_charts_option), style = MaterialTheme.typography.labelSmall)
                                    }
                                }
                            }
                        },
                        confirmButton = {
                            Button(onClick = {
                                val chosenSources = GrantEditor.SourceChoice.entries.getOrNull(selectedSourceMode)?.providers
                                val extraAct = buildSet {
                                    if (includeActRoute) add(Field.ACT_ROUTE)
                                    if (includeActExactTime) add(Field.ACT_EXACT_TIME)
                                    if (includeActCharts) add(Field.ACT_CHARTS)
                                }
                                pendingGroupEnableCat = null
                                scope.launch {
                                    val preparedGrant = withContext(Dispatchers.IO) {
                                        val now = System.currentTimeMillis()
                                        val self = sl.bridge.ensureStarted().deliveryHash
                                        val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
                                        val res = GrantEditor.toggleGroupCategory(
                                            activeGrants = activeGrants,
                                            groupId = currentGroup.id,
                                            category = cat,
                                            enable = true,
                                            targetRecipients = targetRecipients,
                                            ownerId = self,
                                            today = today,
                                            nowMs = now,
                                            sources = chosenSources,
                                            newGrantId = UUID.randomUUID().toString(),
                                            extraActivityFields = extraAct,
                                        )
                                        (res as? GrantEditor.GroupToggleResult.Save)?.grant
                                    } ?: return@launch
                                    // Non-ADULT: the service stores a PENDING guardian request instead of the grant and fails with
                                    // ConsentPendingException (its message tells the child the request was sent).
                                    notice = withContext(Dispatchers.IO) {
                                        val now = System.currentTimeMillis()
                                        sl.shareService.saveGrantWithPolicy(preparedGrant).fold(
                                            onSuccess = {
                                                sl.shareService.planAndEnqueue(now)
                                                tr("Sdílení dat '$catTitle' do kruhu zapnuto.$unpairedNote", "Sharing of '$catTitle' with the circle is on.$unpairedNote")
                                            },
                                            onFailure = { it.message ?: tr("Aktivace sdílení selhala.", "Turning on sharing failed.") }
                                        )
                                    }
                                }
                            }) { Text(if (isMinorAccount) tr("Odeslat rodiči ke schválení", "Send to parent for approval") else tr("Potvrdit a zapnout", "Confirm and turn on")) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingGroupEnableCat = null }) { Text(stringResource(R.string.ui_zrusit)) }
                        }
                    )
                }

                pendingGroupDisableCat?.let { (cat, catTitle) ->
                    AlertDialog(
                        onDismissRequest = { pendingGroupDisableCat = null },
                        containerColor = Color(0xFF0A101B),
                        titleContentColor = Color.White,
                        textContentColor = Color(0xFFCBD5E1),
                        title = { Text(tr("Odvolat sdílení: $catTitle?", "Revoke sharing: $catTitle?"), fontWeight = FontWeight.ExtraBold) },
                        text = {
                            DialogText(stringResource(R.string.ui_budouci_synchronizace_teto_sekce_pro_kruh),
                                style = MaterialTheme.typography.bodySmall
                            )
                        },
                        confirmButton = {
                            Button(onClick = {
                                pendingGroupDisableCat = null
                                scope.launch {
                                    notice = withContext(Dispatchers.IO) {
                                        val now = System.currentTimeMillis()
                                        val self = sl.bridge.ensureStarted().deliveryHash
                                        val today = LocalDate.now(ZoneId.of(sl.settings.zoneId))
                                        when (val res = GrantEditor.toggleGroupCategory(
                                            activeGrants = activeGrants,
                                            groupId = currentGroup.id,
                                            category = cat,
                                            enable = false,
                                            targetRecipients = targetRecipients,
                                            ownerId = self,
                                            today = today,
                                            nowMs = now,
                                            sources = null,
                                            newGrantId = "",
                                        )) {
                                            is GrantEditor.GroupToggleResult.Save -> {
                                                sl.shareService.saveGrantWithPolicy(res.grant).fold(
                                                    onSuccess = {
                                                        sl.shareService.planAndEnqueue(now)
                                                        tr("Sdílení dat '$catTitle' bylo zúženo.", "Sharing of '$catTitle' was narrowed.")
                                                    },
                                                    onFailure = { it.message ?: tr("Úprava sdílení selhala.", "Changing the sharing failed.") }
                                                )
                                            }
                                            is GrantEditor.GroupToggleResult.Revoke -> {
                                                sl.shareService.revoke(res.grantId, now)
                                                sl.shareService.planAndEnqueue(now)
                                                sl.shareService.scheduleShare()
                                                tr("Sdílení dat '$catTitle' bylo odvoláno.", "Sharing of '$catTitle' was revoked.")
                                            }
                                            GrantEditor.GroupToggleResult.Noop -> tr("Žádná změna.", "No change.")
                                        }
                                    }
                                }
                            }) { Text(stringResource(R.string.ui_odvolat)) }
                        },
                        dismissButton = {
                            TextButton(onClick = { pendingGroupDisableCat = null }) { Text(stringResource(R.string.ui_zrusit)) }
                        }
                    )
                }

                if (targetRecipients.isEmpty()) {
                    Text(stringResource(R.string.ui_v_tomto_kruhu_zatim_neni_zadny),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFF59E0B)
                    )
                } else {
                    categories.forEach { (cat, title, bgRes) ->
                        val subtitle = app.pulse4.ui.SharingCategoryText.forCircle(activeGrants, currentGroup.id, cat)
                        val catColor = cat.unifiedColor()
                        val matchingGrant = GrantEditor.findGroupCategoryGrant(activeGrants, currentGroup.id, cat)
                        val isEnabled = matchingGrant != null
                        val otherCoverage = GrantEditor.otherCoverageRecipients(activeGrants, currentGroup.id, targetRecipients, cat)
                        val grantSourceText = matchingGrant?.let { g ->
                            GrantEditor.sourceChoiceFrom(g.sources)?.let { " · ${it.label}" }.orEmpty() +
                                (consentUiLabel(grantStates[g.id] ?: ConsentUiState.NOT_REQUIRED)?.let { " · $it" } ?: "")
                        }.orEmpty()
                        val otherInfoText = if (!isEnabled && otherCoverage.isNotEmpty()) {
                            " · " + pluralStringResource(R.plurals.ui2_members_receiving_otherwise, otherCoverage.size, otherCoverage.size)
                        } else {
                            ""
                        }

                        Card(
                            shape = RoundedCornerShape(14.dp),
                            border = BorderStroke(1.dp, if (isEnabled) catColor.copy(alpha = 0.55f) else Color(0xFF1E293B)),
                            colors = CardDefaults.cardColors(containerColor = Color(0xFF0E1524)),
                            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
                        ) {
                            Box(Modifier.fillMaxWidth()) {
                                ArtworkImage(
                                    res = bgRes,
                                    contentDescription = null,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.matchParentSize(),
                                    alpha = if (isEnabled) 0.28f else 0.12f
                                )
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .background(
                                            Brush.horizontalGradient(
                                                listOf(Color(0xE60B111E), Color(0xCC0E1524))
                                            )
                                        )
                                        .padding(horizontal = 12.dp, vertical = 10.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                        Box(
                                            modifier = Modifier
                                                .size(38.dp)
                                                .background(catColor.copy(alpha = if (isEnabled) 0.22f else 0.10f), RoundedCornerShape(11.dp)),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            Icon(
                                                cat.unifiedIcon(),
                                                contentDescription = null,
                                                tint = if (isEnabled) catColor else MutedText,
                                                modifier = Modifier.size(19.dp)
                                            )
                                        }
                                        Spacer(Modifier.width(10.dp))
                                        Column {
                                            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.ExtraBold, color = Color.White)
                                            Text("$subtitle$grantSourceText$otherInfoText", style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                        }
                                    }
                                    Switch(
                                        checked = isEnabled,
                                        onCheckedChange = { enable ->
                                            if (enable) {
                                                includeActRoute = false
                                                includeActExactTime = false
                                                includeActCharts = false
                                                pendingGroupEnableCat = cat to title
                                            } else {
                                                pendingGroupDisableCat = cat to title
                                            }
                                        }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
        }

        Spacer(Modifier.height(12.dp))

        UnpairedMembersBanner(sl, groupId, refreshKey = currentGroup?.members to contacts.size, onOpenPairing = onOpenPairing)
        // 2. Členové tohoto kruhu + role Správce/Člen + možnost přidat/odebrat člena
        Card(
            shape = RoundedCornerShape(20.dp),
            border = BorderStroke(1.dp, Color(0xFF232A3B)),
            colors = CardDefaults.cardColors(containerColor = Color(0xFF0A101B)),
            modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp)
        ) {
            Column(Modifier.padding(16.dp)) {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    itemVerticalAlignment = Alignment.CenterVertically
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Outlined.People, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(
                            tr("Členové kruhu (${participantIds.size})", "Circle members (${participantIds.size})"),
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.ExtraBold,
                            color = Color.White
                        )
                    }
                    FlowRow {
                        TextButton(onClick = onOpenAddFamily) {
                            Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Color(0xFFA855F7), modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.ui_pridat_dite), color = Color(0xFFA855F7))
                        }
                        TextButton(onClick = onOpenPairing) {
                            Icon(Icons.Outlined.PersonAdd, contentDescription = null, modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text(stringResource(R.string.ui_novy_kontakt))
                        }
                    }
                }

                val effectiveAdmins = currentGroup?.effectiveAdmins ?: emptySet()
                participantIds.forEach { memberId ->
                    val isMe = memberId == meId
                    val isAdmin = memberId in effectiveAdmins
                    val contact = contacts.firstOrNull { it.identity == memberId }
                    val passedOnKey = passedOn[memberId]?.takeIf { contact == null }
                    val name = if (isMe) tr("Já (vlastník zařízení)", "Me (owner of this device)") else nameOf(memberId)
                    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
                        ContentWithActions(
                            Modifier.fillMaxWidth(),
                            actions = {
                                // Review B-07: only an admin can remove a member.
                                if (!isMe && currentGroup != null && isSelfAdmin) {
                                    TextButton(
                                        onClick = {
                                            confirm.ask(
                                                tr("Odebrat člena '$name'?", "Remove member '$name'?"),
                                                tr(
                                                    "$name přestane vidět data sdílená v tomto kruhu a vy jeho.",
                                                    "$name will stop seeing data shared in this circle and you will stop seeing theirs.",
                                                ),
                                                tr("Odebrat", "Remove"),
                                            ) {
                                                scope.launch {
                                                    notice = withContext(Dispatchers.IO) {
                                                        sl.shareService.removeMemberFromGroup(currentGroup, memberId).fold(
                                                            onSuccess = { tr("Člen '$name' odebrán z kruhu.", "Member '$name' was removed from the circle.") },
                                                            onFailure = { it.message ?: tr("Člena se nepodařilo odebrat.", "The member could not be removed.") },
                                                        )
                                                    }
                                                }
                                            }
                                        }
                                    ) {
                                        Text(stringResource(R.string.ui_odebrat), color = Color(0xFFF43F5E))
                                    }
                                }
                            },
                        ) {
                            Column {
                                FlowRow(itemVerticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (isMe) Icons.Outlined.Star else Icons.Outlined.Person,
                                            contentDescription = null,
                                            tint = if (isMe) Color(0xFFFFB300) else Color(0xFF38BDF8),
                                            modifier = Modifier.size(16.dp)
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            name,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color.White
                                        )
                                    }
                                    if (currentGroup != null) {
                                        Box(
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(
                                                    if (isAdmin) Color(0xFFF59E0B).copy(alpha = 0.2f)
                                                    else Color(0xFF38BDF8).copy(alpha = 0.14f)
                                                )
                                                .padding(horizontal = 6.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                when {
                                                    isAdmin -> tr("Správce", "Admin")
                                                    // Review B-08: waits for its guardian; nothing is shared with it yet.
                                                    memberId in currentGroup.invited -> stringResource(R.string.consent_member_invited)
                                                    else -> tr("Člen", "Member")
                                                },
                                                style = MaterialTheme.typography.labelSmall,
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 10.sp,
                                                color = if (isAdmin) Color(0xFFF59E0B) else Color(0xFF94A3B8)
                                            )
                                        }
                                    }
                                }
                                Text(
                                    when {
                                        isMe -> tr("Toto zařízení", "This device")
                                        contact != null -> tr("Kontrolní kód: ${contact.fingerprint}", "Check code: ${contact.fingerprint}")
                                        // Review H2-V01: reachable through the admin, or not reachable at all yet.
                                        passedOnKey != null -> stringResource(
                                            R.string.circles_member_key_from_admin, nameOf(passedOnKey.vouchedBy),
                                            Pairing.fingerprint(passedOnKey.publicKeyB64),
                                        )
                                        else -> stringResource(R.string.circles_member_not_paired, name)
                                    },
                                    style = MaterialTheme.typography.labelSmall,
                                    fontFamily = JetBrainsMonoFamily,
                                    color = if (isMe || contact != null || passedOnKey != null) Color(0xFF94A3B8) else Color(0xFFF59E0B),
                                    fontSize = 10.sp
                                )
                            }
                        }
                        if (!isMe && currentGroup != null && isSelfAdmin) {
                            Row(
                                Modifier.fillMaxWidth().padding(start = 22.dp, top = 2.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                if (!isAdmin) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                notice = withContext(Dispatchers.IO) {
                                                    sl.shareService.promoteCircleAdmin(currentGroup.id, memberId).fold(
                                                        onSuccess = { tr("Člen '$name' jmenován správcem kruhu.", "Member '$name' is now a circle admin.") },
                                                        onFailure = { it.message ?: tr("Nepodařilo se jmenovat správce.", "The admin could not be appointed.") }
                                                    )
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.5f))
                                    ) {
                                        Text(stringResource(R.string.ui_jmenovat_spravcem), style = MaterialTheme.typography.labelSmall, color = Color(0xFFF59E0B))
                                    }
                                } else if (effectiveAdmins.size > 1) {
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                notice = withContext(Dispatchers.IO) {
                                                    sl.shareService.demoteCircleAdmin(currentGroup.id, memberId).fold(
                                                        onSuccess = { tr("Členu '$name' bylo odebráno správcovství.", "Admin rights were removed from '$name'.") },
                                                        onFailure = { it.message ?: tr("Nepodařilo se odebrat správcovství.", "The admin rights could not be removed.") }
                                                    )
                                                }
                                            }
                                        },
                                        shape = RoundedCornerShape(10.dp),
                                        border = BorderStroke(1.dp, Color(0xFF94A3B8).copy(alpha = 0.4f))
                                    ) {
                                        Text(stringResource(R.string.ui_odebrat_spravcovstvi), style = MaterialTheme.typography.labelSmall, color = Color(0xFFCBD5E1))
                                    }
                                }
                            }
                        }
                    }
                }

                if (isSelfAdmin && participantIds.size > 1) ButtonNote(stringResource(R.string.note_circle_roles))
                // Pokud jde o uživatelský kruh a máme kontakty, které ještě nejsou v kruhu, nabídneme jejich přidání
                if (currentGroup != null && isSelfAdmin) {
                    val nonMembers = contacts.filter { it.identity !in currentGroup.members }
                    if (nonMembers.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        Text(stringResource(R.string.ui_pridat_do_kruhu_z_vasich_kontaktu),
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF94A3B8)
                        )
                        FlowRow(Modifier.padding(top = 4.dp)) {
                            nonMembers.forEach { c ->
                                OutlinedButton(
                                    onClick = {
                                        scope.launch {
                                            notice = withContext(Dispatchers.IO) {
                                                sl.shareService.addMemberToGroup(currentGroup.id, c.identity).fold(
                                                    onSuccess = { tr(
                                                        "Kontakt '${c.displayName}' byl přidán do kruhu '${it.name}'.",
                                                        "Contact '${c.displayName}' was added to the circle '${it.name}'.",
                                                    ) },
                                                    onFailure = { it.message ?: tr("Kontakt se nepodařilo přidat.", "The contact could not be added.") },
                                                )
                                            }
                                        }
                                    },
                                    modifier = Modifier.padding(end = 6.dp, bottom = 4.dp)
                                ) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(Icons.Outlined.Add, contentDescription = null, modifier = Modifier.size(14.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text(c.displayName)
                                    }
                                }
                            }
                        }
                        ButtonNote(stringResource(R.string.note_circle_add_member))
                    }
                }

                if (currentGroup != null) {
                    Spacer(Modifier.height(16.dp))
                    OutlinedButton(
                        onClick = {
                            val isLastAdmin = isSelfAdmin && currentGroup.effectiveAdmins.size == 1
                            val otherMembers = currentGroup.members - meId
                            if (isLastAdmin && otherMembers.isNotEmpty()) {
                                showHandoverDialog = true
                            } else if (isLastAdmin && otherMembers.isEmpty()) {
                                showDissolveConfirmDialog = true
                            } else {
                                confirm.ask(
                                    tr("Opustit kruh '${currentGroup.name}'?", "Leave the circle '${currentGroup.name}'?"),
                                    tr(
                                        "Přestanete vidět data členů kruhu a oni vaše. Zpět se dostanete jen novou pozvánkou.",
                                        "You will stop seeing the circle members' data and they will stop seeing yours. You can return only with a new invitation.",
                                    ),
                                    tr("Opustit", "Leave"),
                                ) {
                                    scope.launch {
                                        val res = withContext(Dispatchers.IO) {
                                            sl.shareService.leaveCircle(currentGroup.id)
                                        }
                                        if (res.isSuccess) {
                                            onBackToTree()
                                        } else {
                                            notice = res.exceptionOrNull()?.message ?: tr("Kruh nelze opustit.", "The circle cannot be left.")
                                        }
                                    }
                                }
                            }
                        },
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF59E0B)),
                        border = BorderStroke(1.dp, Color(0xFFF59E0B).copy(alpha = 0.55f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text(stringResource(R.string.ui_opustit_kruh), fontWeight = FontWeight.Bold)
                    }
                    ButtonNote(stringResource(R.string.note_circle_leave))

                    if (isSelfAdmin) {
                        Spacer(Modifier.height(8.dp))
                        OutlinedButton(
                            onClick = { showDissolveConfirmDialog = true },
                            colors = ButtonDefaults.outlinedButtonColors(contentColor = Color(0xFFF43F5E)),
                            border = BorderStroke(1.dp, Color(0xFFF43F5E).copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(tr("Zrušit kruh '${currentGroup.name}'", "Dissolve circle '${currentGroup.name}'"), fontWeight = FontWeight.Bold)
                        }
                        ButtonNote(stringResource(R.string.note_circle_end))
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * Čistý modální dialog pro QR párování kontaktů (Můj QR kód / Přidat kontakt). Po uložení kontaktu se jednou zeptá,
 * kde si chce uživatel data posílat ([RelayChoice.afterPairing]); teprve pak ukáže krok 2 s vlastním kódem, který už
 * nese vybraný propojovací server.
 *
 * @param waitingForParent účet dítěte čeká na potvrzení rodiče (server vybírá rodič)
 */
@Composable
internal fun PairingModalDialog(
    sl: ServiceLocator,
    onDismiss: () -> Unit,
    waitingForParent: Boolean = false,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    // Stav dialogu přežije otočení obrazovky (rozpracovaný kód, zpráva, krok 2 po uložení kontaktu).
    var mode by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(0) } // 0 = Můj QR kód, 1 = Přidat kontakt
    val entry = androidx.compose.runtime.saveable.rememberSaveable(saver = PairingEntry.Saver) { PairingEntry() }
    var msg by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // H2-01: po uložení kontaktu krok 2 (ať druhá strana naskenuje náš kód).
    var savedName by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }

    // Otevřený výběr propojovacího serveru; `null` = žádná otázka.
    var relayChoice by androidx.compose.runtime.saveable.rememberSaveable(stateSaver = RelayChoiceEntry.Saver) { mutableStateOf<RelayChoiceEntry?>(null) }
    val askForRelay = { name: String, contactId: String?, offered: RelayAddress?, onReady: () -> Unit ->
        scope.launch {
            val question = withContext(Dispatchers.IO) {
                // Na serveru, který se s kontaktem už používá, není co řešit.
                val news = offered?.takeIf { contactId == null || sl.contactServers.serverOf(contactId) != it.toString() }
                runCatchingCancellable { RelayChoice.afterPairing(sl.relaySelection.state(waitingForParent), news) }.getOrDefault(RelayQuestion.NONE)
            }
            relayChoice = RelayChoiceEntry.forQuestion(question, name, offered, contactId)
            onReady()
        }
        Unit
    }

    // Kód nese pozvánku a vybraný server; po odmítnutí žádosti nebo výběru serveru se překreslí.
    val invite by sl.contactPairing.invite.collectAsStateWithLifecycle()
    val mine by io(invite to (relayChoice == null)) {
        val info = sl.bridge.ensureStarted()
        val text = Pairing.ownCode(
            info.publicKeyB64,
            sl.settings.displayName,
            invite,
            mailbox = sl.contactMailboxes.ownForPairingCode(),
            relay = sl.relaySelection.state().current,
        )
        Triple(text, Pairing.fingerprint(info.publicKeyB64), qrBitmap(text))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.QrCode, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_p2p_parovani_kontaktu), fontWeight = FontWeight.ExtraBold)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                relayChoice?.let { choice ->
                    RelayChoicePanel(sl, choice, onClose = { relayChoice = null })
                    return@Column
                }
                FitColumns(spacing = 6.dp, rowSpacing = 0.dp) {
                    FilterChip(
                        selected = mode == 0,
                        onClick = { mode = 0 },
                        label = { Text(stringResource(R.string.ui_muj_qr_kod)) }
                    )
                    FilterChip(
                        selected = mode == 1,
                        onClick = { mode = 1 },
                        label = { Text(stringResource(R.string.ui_pridat_kontakt)) }
                    )
                }

                Spacer(Modifier.height(8.dp))
                PairingRequestsSection(sl, Modifier.padding(bottom = 8.dp)) { name -> askForRelay(name, null, null) {} }

                if (mode == 0) {
                    savedName?.let { PairingStepTwoNotice(sl, it) }
                    mine?.let { (text, fp, bmp) ->
                        Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
                            androidx.compose.material3.Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = Color.White,
                                modifier = Modifier.padding(vertical = 4.dp)
                            ) {
                                Image(
                                    bmp.asImageBitmap(),
                                    stringResource(R.string.pairing_qr_code_description),
                                    Modifier.size(190.dp).padding(8.dp),
                                    filterQuality = FilterQuality.None,
                                )
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(
                                stringResource(R.string.pairing_request_fingerprint, fp),
                                style = MaterialTheme.typography.labelMedium.copy(fontFamily = JetBrainsMonoFamily),
                                fontWeight = FontWeight.ExtraBold,
                                color = Color(0xFF2DD4BF)
                            )
                            Text(stringResource(R.string.ui_nechte_pritele_naskenovat_tento_qr_kod),
                                style = MaterialTheme.typography.labelSmall,
                                color = Color(0xFF94A3B8)
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(
                                onClick = {
                                    msg = sensitiveCopyMessage(ctx, R.string.ui2_pairing_code_copied, copySensitiveToClipboard(ctx, tr("Pulse4 párovací kód", "Pulse4 pairing code"), text))
                                },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(stringResource(R.string.ui_kopirovat_muj_parovaci_kod), fontWeight = FontWeight.Bold)
                            }
                            ButtonNote(stringResource(R.string.note_pair_copy))
                            OutlinedButton(
                                onClick = { mode = 1; savedName = null; msg = null },
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Text(stringResource(R.string.pairing_step_scan_other), fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                } else {
                    AddContactSection(
                        sl = sl,
                        entry = entry,
                        onMessage = { msg = it },
                        onSaved = { saved, relay ->
                            msg = null
                            savedName = saved.name
                            // Vlastní kód až s otázkou na server: jinak by jen probliknul a byl by ještě bez serveru.
                            askForRelay(saved.name, saved.address, relay) { mode = 0 }
                        },
                    )
                }

                msg?.let {
                    Spacer(Modifier.height(6.dp))
                    Text(it, style = MaterialTheme.typography.bodySmall, color = Color(0xFF2DD4BF))
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_zavrit_2), color = Color(0xFF94A3B8))
            }
        }
    )
}

/**
 * Čistý modální dialog pro vytvoření nové skupiny a okamžité otevření jejího detailu.
 */
@Composable
private fun CreateGroupModalDialog(
    sl: ServiceLocator,
    contacts: List<ContactRow>,
    onCreated: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val resources = LocalResources.current
    // Rozepsaný kruh (název, vybraní členové, chyba) přežije otočení obrazovky.
    var name by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    var members by androidx.compose.runtime.saveable.rememberSaveable(stateSaver = AddressSetSaver) { mutableStateOf(setOf<String>()) }
    var errorMsg by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    val isMinorAccount by sl.settings.isMinorFlow.collectAsStateWithLifecycle()
    // H2-12: dvojí klepnutí nezaloží dva kruhy (a nepošle rodiči dvě žádosti). Dialog má označení uložené ve svém stavu:
    // zakládání přerušené otočením obrazovky nebo ukončením aplikace na pozadí se v obnoveném dialogu dokončí a druhý
    // kruh nevznikne ([CircleDrafts]).
    val draftId = androidx.compose.runtime.saveable.rememberSaveable { UUID.randomUUID().toString() }
    var creating by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    androidx.compose.runtime.LaunchedEffect(creating) {
        if (!creating) return@LaunchedEffect
        val groupName = name.trim()
        val created = withContext(Dispatchers.IO) {
            runCatchingCancellable {
                CircleDrafts(sl.settings).once(
                    draftId,
                    find = { sl.shareService.groups()[it] },
                    // Šestý audit (2): označení nového kruhu je svázané s identitou zakladatele.
                    create = { sl.shareService.newCircle(groupName, members).also { sl.shareService.saveAndBroadcastGroup(it) } },
                    idOf = { it.id },
                ) { g ->
                    // A non-ADULT sends no membership message until a guardian approves the new circle.
                    if (sl.shareService.ageState() != app.pulse4.sharing.AgeState.ADULT) {
                        sl.shareService.requestCircleMembership(g, app.pulse4.sharing.MembershipAction.CREATE)
                    }
                }.id
            }
        }
        created.onSuccess(onCreated).onFailure { e ->
            app.pulse4.domain.PLog.w("GroupsScreen", e) { "Creating a circle failed" }
            errorMsg = resources.getString(R.string.group_create_failed)
            creating = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.GroupAdd, contentDescription = null, tint = Color(0xFF38BDF8), modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_vytvorit_novy_kruh), fontWeight = FontWeight.ExtraBold)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text(stringResource(R.string.ui_nazev_kruhu_napr_bezci_rodina)) },
                    modifier = Modifier.fillMaxWidth()
                )
                Spacer(Modifier.height(8.dp))
                if (contacts.isEmpty()) {
                    Text(stringResource(R.string.ui_zatim_nemate_sparovane_kontakty_kruh_vytvorite),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8)
                    )
                } else {
                    Text(stringResource(R.string.ui_vyberte_cleny_kruhu), style = MaterialTheme.typography.labelMedium)
                    FlowRow(Modifier.padding(top = 4.dp)) {
                        contacts.forEach { c ->
                            FilterChip(
                                selected = c.identity in members,
                                onClick = {
                                    members = if (c.identity in members) members - c.identity else members + c.identity
                                },
                                leadingIcon = {
                                    Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                                },
                                label = { Text(c.displayName) },
                                modifier = Modifier.padding(end = 4.dp, bottom = 4.dp)
                            )
                        }
                    }
                }
                if (isMinorAccount) {
                    Text(stringResource(R.string.ui_kruh_se_zalozi_az_po_souhlasu),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFFDE68A),
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                errorMsg?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            Button(
                enabled = name.isNotBlank() && !creating,
                onClick = {
                    errorMsg = null
                    creating = true
                }
            ) {
                Text(
                    stringResource(if (isMinorAccount) R.string.group_create_and_ask_parent else R.string.group_create_and_open),
                    fontWeight = FontWeight.Bold,
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
            }
        }
    )
}

/** Text po odeslání žádosti o rodinné propojení; [again] = šlo o opakované odeslání žádosti, která už čeká. */
internal fun familyRequestSentText(again: Boolean): Int =
    if (again) R.string.family_request_resent else R.string.family_request_sent

/** Výběr spárovaného kontaktu, kterému žádost o rodinné propojení půjde. */
@Composable
private fun FamilyContactChips(contacts: List<ContactRow>, selectedId: String?, onSelect: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        contacts.forEach { c ->
            FilterChip(
                selected = selectedId == c.identity,
                onClick = { onSelect(c.identity) },
                leadingIcon = {
                    Icon(Icons.Outlined.Person, contentDescription = null, modifier = Modifier.size(16.dp))
                },
                label = { Text(c.displayName) }
            )
        }
    }
}

/** Věkový profil účtu v žádosti o rodinné propojení; [locked] = žádost už čeká a profil se nemění. */
@Composable
private fun AgeProfileChips(selected: AgeProfile, locked: Boolean, onSelect: (AgeProfile) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FilterChip(
            selected = selected == AgeProfile.MINOR,
            onClick = { onSelect(AgeProfile.MINOR) },
            enabled = !locked,
            label = { Text(stringResource(R.string.ui_dite_nezletily)) }
        )
        FilterChip(
            selected = selected == AgeProfile.ADULT,
            onClick = { onSelect(AgeProfile.ADULT) },
            enabled = !locked,
            label = { Text(stringResource(R.string.ui_dospely_clen)) }
        )
    }
    ButtonNote(stringResource(R.string.note_age_profile))
}

/**
 * Modální dialog pro přidání dítěte / rodinného člena z existujících P2P kontaktů.
 */
@Composable
private fun AddFamilyLinkModalDialog(
    sl: ServiceLocator,
    contacts: List<ContactRow>,
    onOpenPairing: () -> Unit,
    onDismiss: () -> Unit,
) {
    val scope = rememberCoroutineScope()
    val resources = LocalResources.current
    // Výběr i výsledek přežijí otočení obrazovky; kontakt se pamatuje adresou.
    var selectedId by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(contacts.firstOrNull()?.identity) }
    val selectedContact = contacts.firstOrNull { it.identity == selectedId }
    var selectedProfile by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(AgeProfile.MINOR) }
    var confirmationMessage by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var errorMsg by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    // H2-12: jedna žádost na kontakt; dvojí klepnutí ani pozdější odeslání nezakládá další vazbu.
    var sending by remember { mutableStateOf(false) }
    val parentRequest = rememberParentRequest(sl, selectedContact?.identity)
    val requestState = parentRequest?.state
    val lockedProfile = parentRequest?.lockedProfile

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = Color(0xFF0A101B),
        titleContentColor = Color.White,
        textContentColor = Color(0xFFCBD5E1),
        title = {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Outlined.FamilyRestroom, contentDescription = null, tint = Color(0xFFA855F7), modifier = Modifier.size(22.dp))
                Spacer(Modifier.width(8.dp))
                Text(stringResource(R.string.ui_pridat_dite_clena_rodiny), fontWeight = FontWeight.ExtraBold)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (confirmationMessage != null) {
                    Text(
                        confirmationMessage!!,
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFF10B981)
                    )
                } else if (contacts.isEmpty()) {
                    Text(stringResource(R.string.ui_zatim_nemate_zadny_sparovany_kontakt_nejprve),
                        style = MaterialTheme.typography.bodySmall,
                        color = Color(0xFFCBD5E1)
                    )
                    OutlinedButton(
                        onClick = onOpenPairing,
                        border = BorderStroke(1.dp, Color(0xFF2DD4BF).copy(alpha = 0.7f)),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Outlined.QrCode, contentDescription = null, tint = Color(0xFF2DD4BF), modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(stringResource(R.string.ui_sparovat_novy_kontakt), color = Color(0xFF2DD4BF))
                    }
                } else {
                    Text(stringResource(R.string.ui_t_1_vyberte_sparovany_kontakt), style = MaterialTheme.typography.labelMedium, color = Color.White)
                    FamilyContactChips(contacts, selectedContact?.identity) { selectedId = it }

                    Text(stringResource(R.string.ui_t_2_vekovy_profil_uctu), style = MaterialTheme.typography.labelMedium, color = Color.White)
                    AgeProfileChips(selected = lockedProfile ?: selectedProfile, locked = lockedProfile != null) { selectedProfile = it }

                    Text(stringResource(R.string.ui_po_potvrzeni_nevznikne_automaticke_sdileni_zdravotnich),
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFF94A3B8)
                    )
                    ParentRequestNotice(requestState)
                }
                errorMsg?.let {
                    Text(it, style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (confirmationMessage != null) {
                Button(onClick = onDismiss) {
                    Text(stringResource(R.string.ui_hotovo), fontWeight = FontWeight.Bold)
                }
            } else if (contacts.isNotEmpty()) {
                val again = requestState == app.pulse4.sharing.ParentRequestState.WAITING_FOR_THEM
                Button(
                    enabled = selectedContact != null && !sending && requestState.canSend,
                    onClick = {
                        val contact = selectedContact ?: return@Button
                        if (sending) return@Button
                        sending = true
                        scope.launch {
                            val sent = withContext(Dispatchers.IO) {
                                runCatchingCancellable { sl.shareService.sendFamilyLinkRequest(contact.identity, selectedProfile) }
                            }
                            sending = false
                            sent.onSuccess {
                                errorMsg = null
                                confirmationMessage = resources.getString(familyRequestSentText(again))
                            }.onFailure { e ->
                                app.pulse4.domain.PLog.w("GroupsScreen", e) { "Sending a family link request failed" }
                                errorMsg = resources.getString(R.string.family_request_failed)
                            }
                        }
                    }
                ) {
                    Text(stringResource(if (again) R.string.ui_odeslat_znovu else R.string.ui_odeslat_zadost), fontWeight = FontWeight.Bold)
                }
            }
        },
        dismissButton = {
            if (confirmationMessage == null) {
                TextButton(onClick = onDismiss) {
                    Text(stringResource(R.string.ui_zrusit), color = Color(0xFF94A3B8))
                }
            }
        }
    )
}
