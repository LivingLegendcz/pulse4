package app.pulse4.android.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.pulse4.android.R
import app.pulse4.android.di.ServiceLocator
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkPolicy
import app.pulse4.sharing.ParentRequestState
import app.pulse4.sync.Wire
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map

/** H2-12: stav žádosti rodiče vůči vybranému kontaktu a vazba, která už mezi nimi čeká nebo platí ([open]). */
internal class ParentRequest(val state: ParentRequestState, val open: FamilyLink?) {
    /** Věkový profil čekající vlastní žádosti: „Odeslat znovu“ posílá tutéž žádost, profil se proto nemění. */
    val lockedProfile: AgeProfile? get() = open?.childAgeProfile?.takeIf { state == ParentRequestState.WAITING_FOR_THEM }
}

/**
 * H2-12: žádost o rodinné propojení s kontaktem [childId] z pohledu tohoto telefonu (rodiče); `null`, dokud se
 * vazby načítají nebo není vybraný kontakt.
 */
@Composable
internal fun rememberParentRequest(sl: ServiceLocator, childId: String?): ParentRequest? {
    val links by remember(sl) { familyLinksFlow(sl) }.collectAsStateWithLifecycle(null)
    val self by io(Unit) { sl.bridge.ensureStarted().deliveryHash }
    return remember(links, self, childId) {
        val all = links
        val me = self
        if (all == null || me == null || childId == null) {
            null
        } else {
            ParentRequest(FamilyLinkPolicy.parentRequestState(all, me, childId), FamilyLinkPolicy.openLinkBetween(all, me, childId))
        }
    }
}

/** „Odeslat žádost“ má smysl jen bez vazby, nebo znovu pro vlastní čekající žádost (nová vazba nevznikne). */
internal val ParentRequestState?.canSend: Boolean
    get() = this == ParentRequestState.NEW || this == ParentRequestState.WAITING_FOR_THEM

/** Vysvětlení u vybraného kontaktu, se kterým už vazba čeká nebo platí. */
@Composable
internal fun ParentRequestNotice(state: ParentRequestState?) {
    val text = when (state) {
        ParentRequestState.WAITING_FOR_THEM -> R.string.family_request_waiting_for_them
        ParentRequestState.WAITING_FOR_ME -> R.string.family_request_waiting_for_me
        ParentRequestState.LINKED -> R.string.family_request_linked
        ParentRequestState.NEW, null -> return
    }
    Text(stringResource(text), style = MaterialTheme.typography.labelSmall, color = NoticeAmber)
}

private val NoticeAmber = Color(0xFFFDE68A)

private fun familyLinksFlow(sl: ServiceLocator): Flow<List<FamilyLink>?> =
    sl.db.familyLinks().all().map<_, List<FamilyLink>?> { rows ->
        rows.mapNotNull { runCatchingCancellable { Wire.json.decodeFromString(FamilyLink.serializer(), it.json) }.getOrNull() }
    }.flowOn(Dispatchers.IO)
