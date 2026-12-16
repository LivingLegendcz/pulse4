package app.pulse4.android.di

import app.pulse4.android.data.AreaStateRow
import app.pulse4.android.data.toRow
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Weighings
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.Envelope
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.ReceiverStore
import app.pulse4.sync.RejectReason
import app.pulse4.sync.Wire

/**
 * Příjem váhy a složení těla, které dítěti přeposílá rodič (`family.weight.push`).
 *
 * - Každé měření rodiče je verzovaný objekt `own_weight/<id u rodiče>`: starší verze doručená později (např.
 *   z propagačního uzlu) novější hodnotu nepřepíše.
 * - Zpráva s `deleted = true` měření odvolá (rodičův zdroj ho smazal nebo přiřadil jinému profilu).
 * - Vážení, které dítě označilo za cizí, se dalším přeposláním nevrací.
 * - Řádky se ukládají jako vlastní zdroj ([Provider.MANUAL], účet [Weighings.FAMILY_ACCOUNT_PREFIX]) se stavem
 *   oblasti `family.<TYP>`; stav vlastního připojení Withings příjemce se nemění.
 */
internal object FamilyWeightReceiver {
    const val OBJECT_TYPE = "own_weight"
    const val AREA_PREFIX = "family."

    fun localId(author: String, type: MetricType, startUtcMs: Long): String {
        val prefix = if (type == MetricType.WEIGHT) "parent-weight" else "parent-${type.name.lowercase()}"
        return "$prefix:${author.take(16)}:$startUtcMs"
    }

    fun apply(
        data: PulseDataAccess,
        settings: ShareSettingsAccess,
        env: Envelope,
        payload: String,
        store: ReceiverStore,
        nowMs: Long,
    ): HandlerResult {
        val isVerifiedParent = data.familyLinks().allNow().any { row ->
            row.status == FamilyLinkStatus.VERIFIED.name && row.parentId == env.author && row.childId == env.recipient
        }
        if (!isVerifiedParent || !settings.acceptWeightFromParent) return HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
        val obs = runCatchingCancellable { Wire.json.decodeFromString(MetricObservation.serializer(), payload) }.getOrNull()
            ?: return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        if (!obs.deleted && (obs.type !in WithingsService.CHILD_ACCEPTED_TYPES || !isValidChildBodyComposition(obs.type, obs.value))) {
            return HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
        }
        val known = store.objectVersion(env.author, OBJECT_TYPE, env.objectId)
        if (known != null && env.objectVersion <= known) return HandlerResult.Stale

        // Kam jsme toto měření rodiče uložili minule (čas se u zdroje mohl opravit, místní ID z něj vychází).
        val previousLocalId = data.inbox().objectsNow(OBJECT_TYPE)
            .firstOrNull { it.author == env.author && it.objectId == env.objectId }?.payload?.takeIf { it.isNotBlank() }

        if (obs.deleted) {
            previousLocalId?.let { data.observations().markDeleted(listOf(it)) }
            store.removeObject(env.author, OBJECT_TYPE, env.objectId, env.objectVersion)
            return HandlerResult.Applied
        }

        val id = localId(env.author, obs.type, obs.startUtcMs)
        if (previousLocalId != null && previousLocalId != id) data.observations().markDeleted(listOf(previousLocalId))
        store.putObject(env.author, OBJECT_TYPE, env.objectId, env.objectVersion, id)

        // Rozhodnutí dítěte „Cizí“ platí pro celé vážení: vyřazená váha drží vyřazené i své složení těla.
        val excluded = data.excludedIds()
        val rejectedByChild = id in excluded || localId(env.author, MetricType.WEIGHT, obs.startUtcMs) in excluded
        if (!rejectedByChild) {
            val saved = obs.copy(
                id = id,
                provider = Provider.MANUAL,
                accountId = Weighings.FAMILY_ACCOUNT_PREFIX + env.author.take(8),
                deleted = false,
            )
            data.observations().upsert(listOf(saved.toRow()))
            val areaKey = AREA_PREFIX + obs.type.name
            data.areaStates().put(AreaStateRow(areaKey, data.areaStates().get(areaKey)?.cursorMs, nowMs, nowMs, null, null))
        }
        return HandlerResult.Applied
    }
}
