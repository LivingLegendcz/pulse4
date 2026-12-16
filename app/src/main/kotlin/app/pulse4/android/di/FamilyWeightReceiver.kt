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
    private const val LOCAL_ID_AUTHOR_CHARS = 16
    private const val ACCOUNT_ID_CHARS = 8

    fun localId(author: String, type: MetricType, startUtcMs: Long): String {
        val prefix = if (type == MetricType.WEIGHT) "parent-weight" else "parent-${type.name.lowercase()}"
        return "$prefix:${author.take(LOCAL_ID_AUTHOR_CHARS)}:$startUtcMs"
    }

    fun apply(
        data: PulseDataAccess,
        settings: ShareSettingsAccess,
        env: Envelope,
        payload: String,
        store: ReceiverStore,
        nowMs: Long,
    ): HandlerResult {
        val obs = runCatchingCancellable { Wire.json.decodeFromString(MetricObservation.serializer(), payload) }.getOrNull()
        val known = store.objectVersion(env.author, OBJECT_TYPE, env.objectId)
        return when {
            !isPermitted(data, settings, env) -> HandlerResult.Rejected(RejectReason.NOT_PERMITTED)
            obs == null || !isAcceptable(obs) -> HandlerResult.Rejected(RejectReason.INVALID_PAYLOAD)
            known != null && env.objectVersion <= known -> HandlerResult.Stale
            else -> {
                store(data, env, obs, store, nowMs)
                HandlerResult.Applied
            }
        }
    }

    private fun isPermitted(data: PulseDataAccess, settings: ShareSettingsAccess, env: Envelope): Boolean =
        settings.acceptWeightFromParent && data.familyLinks().allNow().any { row ->
            row.status == FamilyLinkStatus.VERIFIED.name && row.parentId == env.author && row.childId == env.recipient
        }

    /** Odvolání nenese hodnotu; živé měření musí být podporovaný typ s věrohodnou hodnotou. */
    private fun isAcceptable(obs: MetricObservation): Boolean =
        obs.deleted || (obs.type in WithingsService.CHILD_ACCEPTED_TYPES && isValidChildBodyComposition(obs.type, obs.value))

    private fun store(data: PulseDataAccess, env: Envelope, obs: MetricObservation, store: ReceiverStore, nowMs: Long) {
        // Kam jsme toto měření rodiče uložili minule (čas se u zdroje mohl opravit, místní ID z něj vychází).
        val previousLocalId = data.inbox().objectsNow(OBJECT_TYPE)
            .firstOrNull { it.author == env.author && it.objectId == env.objectId }?.payload?.takeIf { it.isNotBlank() }
        val id = if (obs.deleted) null else localId(env.author, obs.type, obs.startUtcMs)
        if (previousLocalId != null && previousLocalId != id) data.observations().markDeleted(listOf(previousLocalId))
        if (id == null) {
            store.removeObject(env.author, OBJECT_TYPE, env.objectId, env.objectVersion)
            return
        }
        store.putObject(env.author, OBJECT_TYPE, env.objectId, env.objectVersion, id)

        // Rozhodnutí dítěte „Cizí“ platí pro celé vážení: vyřazená váha drží vyřazené i své složení těla.
        val excluded = data.excludedIds()
        if (id in excluded || localId(env.author, MetricType.WEIGHT, obs.startUtcMs) in excluded) return
        val saved = obs.copy(
            id = id,
            provider = Provider.MANUAL,
            accountId = Weighings.FAMILY_ACCOUNT_PREFIX + env.author.take(ACCOUNT_ID_CHARS),
            deleted = false,
        )
        data.observations().upsert(listOf(saved.toRow()))
        val areaKey = AREA_PREFIX + obs.type.name
        data.areaStates().put(AreaStateRow(areaKey, data.areaStates().get(areaKey)?.cursorMs, nowMs, nowMs, null, null))
    }
}
