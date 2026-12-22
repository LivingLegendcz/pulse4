package app.pulse4.sync

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.Provider
import app.pulse4.sharing.Field
import app.pulse4.sharing.Group
import app.pulse4.sharing.MembershipPolicy
import app.pulse4.sharing.OwnerDay
import app.pulse4.sharing.OwnerDayAssembler
import app.pulse4.sharing.Projector
import app.pulse4.sharing.ShareGrant
import app.pulse4.sharing.SharedProjection
import java.time.LocalDate
import kotlinx.serialization.json.JsonElement

data class PlannedSend(
    val message: WireMessage,
    val grantId: String,
    val objectKey: String,
    val contentHash: String,
    val grantIds: List<String> = listOf(grantId),
) {
    /** Odebrání objektu u příjemce: nepatří k žádnému grantu a v evidenci se zapisuje s prázdným otiskem. */
    val isRemoval: Boolean get() = message.envelope.kind == Kinds.PROJECTION_REMOVE
}

/**
 * Okolnosti jednoho běhu plánovače, které [ShareBuilder] sám nezná. Výchozí hodnoty odpovídají evidenci bez
 * potvrzení a bez fronty (testy, náhledy).
 */
class PlanContext(
    /** Lze příjemci vůbec něco poslat (máme jeho klíč)? Bez klíče se pro něj neplánuje nic. */
    val canSendTo: (recipient: String) -> Boolean = { true },
    /**
     * Smí příjemce dostávat data? Odebraný kontakt, po kterém se ještě uklízí, má klíč, ale data už ne: plánují se
     * pro něj jen odebrání.
     */
    val mayReceiveData: (recipient: String) -> Boolean = canSendTo,
    /**
     * Smí příjemce dostávat data právě tohoto grantu? Review H2-V01: člen kruhu, jehož klíč předal správce, není
     * kontakt a dostává jen data grantů svého kruhu.
     */
    val mayReceiveGrant: (grant: ShareGrant, recipient: String) -> Boolean = { _, r -> mayReceiveData(r) },
    /** Je verze objektu ještě ve frontě nebo na cestě? */
    val inFlight: (recipient: String, objectKey: String, version: Long) -> Boolean = { _, _, _ -> false },
    /** Smí se pro příjemce znovu vytvořit zpráva, která se ztratila? (Ne, když se příjemce dlouho neozval.) */
    val mayResendLost: (recipient: String) -> Boolean = { true },
)

/**
 * Plánovač projekcí: pro každý den a každého příjemce porovná, co má příjemce podle aktuálních grantů a dat mít,
 * s evidencí odeslaného. Změněný obsah pošle jako novou verzi; co už mít nemá (zúžený grant, smazaná nebo
 * vyřazená hodnota, odebraný člen), odebere zprávou `projection.remove`. Zrušené granty a odebraní členové
 * nedostanou žádná nová data.
 */
class ShareBuilder(private val selfId: String, private val builder: MessageBuilder = MessageBuilder(selfId)) {

    /** Co má příjemce u jednoho dne mít: obsah, jeho otisk a granty, které k němu přispěly. */
    private class DayProjection(
        val projection: SharedProjection,
        val primaryGrantId: String,
        val contributingIds: List<String>,
    ) {
        // Hash bez času vzniku: stejná data = stejný obsah, nic se neposílá znovu.
        val hash: String = Wire.sha256Hex(Projector.encode(projection.copy(producedAtMs = 0)))
    }

    private class Recipients(grants: List<ShareGrant>, groups: Map<String, Group>, context: PlanContext) {
        val activeGrants: List<ShareGrant> = grants.sortedBy { it.id }
        val grantsByRecipient: Map<String, List<ShareGrant>>

        init {
            val byRecipient = sortedMapOf<String, MutableList<ShareGrant>>()
            for (g in activeGrants) {
                for (r in MembershipPolicy.effectiveRecipients(g, g.groupId?.let(groups::get))) {
                    if (context.mayReceiveGrant(g, r)) byRecipient.getOrPut(r) { mutableListOf() } += g
                }
            }
            grantsByRecipient = byRecipient
        }
    }

    fun plan(
        grants: List<ShareGrant>,
        groups: Map<String, Group>,
        days: List<OwnerDay>,
        ledger: SentLedger,
        nowMs: Long,
        context: PlanContext = PlanContext(),
    ): List<PlannedSend> {
        val recipients = Recipients(grants.filter { it.active && it.ownerId == selfId }, groups, context)
        val out = mutableListOf<PlannedSend>()
        for (day in days) {
            planDate(day.date, recipients, ledger, nowMs, context, out) { matching ->
                val merged = mergeGrantsForRecipient(matching)
                Projector.project(merged, day, nowMs)?.let { projection ->
                    val contributingIds = matching
                        .filter { g -> Projector.project(g, day, nowMs) != null }
                        .map { it.id }
                        .ifEmpty { listOf(merged.id) }
                    DayProjection(projection, merged.id, contributingIds)
                }
            }
        }
        return out
    }

    /**
     * Plánovač respektující zdrojový filtr `ShareGrant.sources`: den sestaví přímo z pozorování. Pozorování se
     * rozdělí podle dne jednou za běh a každá kombinace grantů se pro den sestaví jednou, ne pro každého příjemce
     * zvlášť, takže práce roste s počtem dní, ne s jeho druhou mocninou.
     */
    fun plan(
        grants: List<ShareGrant>,
        groups: Map<String, Group>,
        dates: List<LocalDate>,
        observations: List<MetricObservation>,
        ledger: SentLedger,
        nowMs: Long,
        context: PlanContext = PlanContext(),
    ): List<PlannedSend> {
        val recipients = Recipients(grants.filter { it.active && it.ownerId == selfId }, groups, context)
        val byDate = observations.groupBy { it.localDate }
        val out = mutableListOf<PlannedSend>()
        for (date in dates) {
            val dayObservations = byDate[date.toString()].orEmpty()
            planDate(date, recipients, ledger, nowMs, context, out) { matching -> projectDay(date, dayObservations, matching, nowMs) }
        }
        return out
    }

    private fun planDate(
        date: LocalDate,
        recipients: Recipients,
        ledger: SentLedger,
        nowMs: Long,
        context: PlanContext,
        out: MutableList<PlannedSend>,
        project: (matching: List<ShareGrant>) -> DayProjection?,
    ) {
        val key = "daily/$date"
        // Stejné granty = stejný obsah: členové jednoho kruhu sdílejí jednu sestavenou projekci.
        val cache = HashMap<List<String>, DayProjection?>()
        val candidates = (recipients.grantsByRecipient.keys + ledger.holders(key)).toSortedSet()
        for (r in candidates) {
            val matching = recipients.grantsByRecipient[r].orEmpty().filter { it.scope.covers(date) }
            val desired = if (matching.isEmpty()) null else cache.getOrPut(matching.map { it.id }) { project(matching) }
            if (desired == null && !context.canSendTo(r)) continue
            val last = ledger.last(r, key)
            val inFlight = last != null && context.inFlight(r, key, last.version)
            when (val decision = LedgerReconciler.decide(desired?.hash, last, inFlight, nowMs, context.mayResendLost(r))) {
                LedgerReconciler.Decision.Skip -> Unit
                is LedgerReconciler.Decision.Upsert -> if (desired != null) {
                    out += PlannedSend(
                        builder.build(
                            recipient = r, kind = Kinds.PROJECTION_UPSERT, objectType = "daily", objectId = date.toString(),
                            objectVersion = decision.version,
                            payload = String(Projector.encode(desired.projection), Charsets.UTF_8),
                            nowMs = nowMs, grantRef = desired.primaryGrantId,
                        ),
                        desired.primaryGrantId, key, desired.hash, desired.contributingIds,
                    )
                }
                is LedgerReconciler.Decision.Remove -> out += removal(r, "daily", date.toString(), decision.version, nowMs)
            }
        }
    }

    /** Žádost o odebrání objektu u příjemce; verze navazuje na poslední zařazenou, takže ji příjemce nezahodí. */
    fun removal(recipient: String, objectType: String, objectId: String, version: Long, nowMs: Long): PlannedSend =
        PlannedSend(
            builder.build(recipient, Kinds.PROJECTION_REMOVE, objectType, objectId, version, "{}", nowMs),
            grantId = "", objectKey = "$objectType/$objectId", contentHash = SentMarkers.REMOVED, grantIds = emptyList(),
        )

    private fun projectDay(
        date: LocalDate,
        dayObservations: List<MetricObservation>,
        matching: List<ShareGrant>,
        nowMs: Long,
    ): DayProjection? {
        val primaryGrant = matching.first()
        val contributingIds = matching.filter { g ->
            Projector.project(g, assembleDay(date, dayObservations, g), nowMs) != null
        }.map { it.id }.ifEmpty { listOf(primaryGrant.id) }
        val fieldsBySources = groupFieldsByEffectiveSources(matching)
        if (fieldsBySources.size == 1) {
            val (sourcesGroup, fieldsGroup) = fieldsBySources.entries.single()
            val merged = primaryGrant.copy(fields = fieldsGroup, sources = sourcesGroup)
            return Projector.project(merged, assembleDay(date, dayObservations, merged), nowMs)
                ?.let { DayProjection(it, merged.id, contributingIds) }
        }
        val combinedFields = LinkedHashMap<Field, JsonElement>()
        var maxMeasuredAt: Long? = null
        for ((sourcesGroup, fieldsGroup) in fieldsBySources) {
            val subGrant = primaryGrant.copy(fields = fieldsGroup, sources = sourcesGroup)
            val subProj = Projector.project(subGrant, assembleDay(date, dayObservations, subGrant), nowMs) ?: continue
            combinedFields.putAll(subProj.fields)
            val ts = subProj.measuredAtUtcMs
            if (ts != null && (maxMeasuredAt == null || ts > maxMeasuredAt)) {
                maxMeasuredAt = ts
            }
        }
        val orderedFields = LinkedHashMap<Field, JsonElement>()
        for (f in Field.entries) {
            combinedFields[f]?.let { orderedFields[f] = it }
        }
        val projection = SharedProjection(
            ownerId = primaryGrant.ownerId,
            grantId = primaryGrant.id,
            date = date.toString(),
            fields = orderedFields,
            measuredAtUtcMs = maxMeasuredAt,
            producedAtMs = nowMs,
        )
        return DayProjection(projection, primaryGrant.id, contributingIds).takeIf { combinedFields.isNotEmpty() }
    }

    /** Jediné místo, kde plánovač sestavuje den vlastníka pro grant (zdrojový filtr a výběr hodnot řeší sestavovač). */
    private fun assembleDay(date: LocalDate, dayObservations: List<MetricObservation>, grant: ShareGrant): OwnerDay =
        OwnerDayAssembler.assembleForGrant(date, dayObservations, grant)

    private fun groupFieldsByEffectiveSources(matching: List<ShareGrant>): Map<Set<Provider>?, Set<Field>> {
        val sourcesByField = LinkedHashMap<Field, Set<Provider>?>()
        for (g in matching) {
            for (f in g.fields) {
                if (f !in sourcesByField) {
                    sourcesByField[f] = g.sources
                } else {
                    val existing = sourcesByField[f]
                    sourcesByField[f] = if (existing == null || g.sources == null) null else existing + g.sources!!
                }
            }
        }
        val fieldsBySources = LinkedHashMap<Set<Provider>?, MutableSet<Field>>()
        for ((field, sources) in sourcesByField) {
            fieldsBySources.getOrPut(sources) { LinkedHashSet() }.add(field)
        }
        return fieldsBySources
    }

    private fun mergeGrantsForRecipient(matching: List<ShareGrant>): ShareGrant {
        if (matching.size == 1) return matching.first()
        val mergedFields = matching.flatMap { it.fields }.toSet()
        val mergedSources = if (matching.any { it.sources == null }) null else {
            matching.flatMap { it.sources.orEmpty() }.toSet()
        }
        return matching.first().copy(fields = mergedFields, sources = mergedSources)
    }
}
