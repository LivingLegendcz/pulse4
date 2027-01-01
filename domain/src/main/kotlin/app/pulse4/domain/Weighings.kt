package app.pulse4.domain

import kotlin.math.abs

/**
 * Vážení, která uživatel potvrdil jako svá („Moje“). Stejně jako [MeasurementExclusions] přežije opakovaný
 * import: potvrzené vážení se při dalším čtení ze zdroje nevrací mezi nejednoznačná.
 */
fun interface MeasurementConfirmations { fun isConfirmed(weighingKey: String): Boolean }

/**
 * Jedno vážení = všechna měření, která vznikla jedním stoupnutím na váhu (váha, tuk, svaly, voda, kosti,
 * viscerální tuk, cévní věk …), případně i totéž vážení přijaté druhou cestou (Withings a Health Connect).
 *
 * Rozhodnutí uživatele („Moje“, „Cizí“, „Poslat dítěti“), nejednoznačnost od výrobce i ochranný váhový filtr
 * se vztahují k celému vážení, ne k jednotlivým řádkům. Jinak by v grafech zůstal cizí tuk k vyřazené váze
 * a každá obrazovka by si „platná“ měření počítala po svém. Tento objekt je jediné místo, které o tom rozhoduje:
 * používá ho trend, poslední hodnoty, detail metriky, historie i sdílení.
 */
object Weighings {
    /** Typy, které k vážení patří. EKG má vlastní identitu záznamu a k vážení se neváže. */
    val BODY_TYPES: Set<MetricType> = setOf(
        MetricType.WEIGHT,
        MetricType.BODY_FAT,
        MetricType.MUSCLE_MASS,
        MetricType.FAT_FREE_MASS,
        MetricType.BODY_WATER,
        MetricType.BONE_MASS,
        MetricType.VISCERAL_FAT,
        MetricType.VASCULAR_AGE,
        MetricType.PULSE_WAVE_VELOCITY,
        MetricType.BMR,
        MetricType.METABOLIC_AGE,
    )

    /**
     * Řádky téhož zdroje bez společné skupiny (Health Connect, CSV, měření přeposlaná rodičem, druhá skupina
     * Withings Body Scan s cévními hodnotami) patří k vážení, když leží do 5 minut od jeho váhy.
     */
    const val LINK_WINDOW_MS = 300_000L

    /** Hydratace mimo tento rozsah je chyba měření (ne cizí osoba) a do grafu nepatří ani u potvrzeného vážení. */
    val BODY_WATER_PLAUSIBLE_PCT: ClosedFloatingPointRange<Double> = 25.0..85.0

    /** Účet měření, která dítěti přeposlal rodič ze svého účtu Withings (`family:<začátek identity rodiče>`). */
    const val FAMILY_ACCOUNT_PREFIX = "family:"

    /** Starší verze ukládaly přeposlaná měření jako data Withings s tímto účtem. */
    const val LEGACY_FAMILY_ACCOUNT_PREFIX = "withings-family:"

    /** Účet ručně zapsaných hodnot. */
    const val MANUAL_ACCOUNT = "local"

    /**
     * Výchozí pořadí zdrojů u duplicit téhož vážení (první vyhrává). Platí pro vlastníkův trend i pro sdílení,
     * aby příjemce dostal stejnou hodnotu, jakou vidí vlastník.
     */
    val DEFAULT_PREFERENCE: List<Provider> = listOf(Provider.WITHINGS_API, Provider.MANUAL, Provider.GARMIN_PERSONAL)

    internal const val SYNTHETIC_WEIGHT_PREFIX = "garmin-hist-weight-"
    internal const val CSV_ACCOUNT = "withings-csv"
    private val WITHINGS_GROUP_ID = Regex("""^(WITHINGS_API\|[^|]+\|id:\d+):\d+$""")

    /** Táž váha opsaná ručně na jedno desetinné místo. */
    const val RETYPED_KG = 0.101

    enum class Status {
        /** Platné měření: vstupuje do trendu, karet i sdílení. */
        SHOWN,

        /** Čeká na rozhodnutí uživatele (nejednoznačná osoba nebo váha mimo ochranný filtr). */
        PENDING,

        /** Nezapočítává se: smazané, vyřazené uživatelem, nebo zjevně chybná hodnota. */
        HIDDEN,
    }

    /** Vlastníkův pohled na data: aktivní účet, ochranný filtr, pořadí zdrojů a jeho dosavadní rozhodnutí. */
    data class View(
        /** Aktivní profil Withings; řádky jiných profilů Withings se nezobrazují. `null` = bez omezení. */
        val activeWithingsAccount: String? = null,
        /** Ochranný váhový filtr sdílené váhy; `null` = vypnutý. */
        val weightRangeKg: ClosedFloatingPointRange<Double>? = null,
        /** Pořadí zdrojů u duplicit (první vyhrává). */
        val preference: List<Provider> = emptyList(),
        /** Klíče vážení ([weighingKey]), která uživatel potvrdil jako svá. */
        val confirmed: Set<String> = emptySet(),
        /** ID měření, která uživatel vyřadil („Cizí“, „Poslat dítěti“). */
        val rejected: Set<String> = emptySet(),
        /** Je připojen Withings: syntetické záložní váhy z historie Garminu se pak nepoužijí nikdy. */
        val withingsConnected: Boolean = false,
        /**
         * Aplikace (data origin), jejichž záznamy z Health Connect uživatel nechce započítat. Výchozí stav je
         * prázdný: započítává se vše, co v Health Connect je. Skrytí je vratné – řádky zůstávají uložené.
         */
        val hiddenOrigins: Set<String> = emptySet(),
    )

    /** Všechny řádky jednoho vážení: váhy (ze všech zdrojů, které je nesou) a jejich sourozenci. */
    class Weighing(
        val anchors: List<MetricObservation>,
        val rows: List<MetricObservation>,
    ) {
        /** Klíče, pod kterými se ukládá potvrzení „Moje“. */
        val keys: Set<String> get() = anchors.ifEmpty { rows }.mapTo(LinkedHashSet()) { weighingKey(it) }
    }

    /** Klíč skupiny měření zdroje (Withings `grpId`); `null` u zdrojů bez skupin, u EKG a u dat z hodinek. */
    fun groupKeyOfId(observationId: String): String? =
        WITHINGS_GROUP_ID.matchEntire(observationId)?.groupValues?.get(1)

    /** Klíč vážení pro uložená rozhodnutí: skupina zdroje, jinak ID samotného měření. */
    fun weighingKey(obs: MetricObservation): String = groupKeyOfId(obs.id) ?: obs.id

    fun isFamilyPush(obs: MetricObservation): Boolean =
        obs.accountId.startsWith(FAMILY_ACCOUNT_PREFIX) || obs.accountId.startsWith(LEGACY_FAMILY_ACCOUNT_PREFIX)

    /**
     * Měření, která nemohou patřit nikomu jinému: uživatel je zapsal ručně, nebo mu je výslovně poslal rodič.
     * Ochranný filtr sdílené váhy (výchozí rozsah pro dospělého) se na ně nevztahuje.
     */
    fun isExplicitlyMine(obs: MetricObservation): Boolean =
        isFamilyPush(obs) || (obs.provider == Provider.MANUAL && obs.accountId == MANUAL_ACCOUNT)

    /** Zjevně chybná hodnota (ne cizí osoba): potvrzení vážení ji do grafu nevrací. */
    fun isImplausible(obs: MetricObservation): Boolean =
        obs.type == MetricType.BODY_WATER && obs.value !in BODY_WATER_PLAUSIBLE_PCT

    /**
     * Vyřazení platná pro celou skupinu měření: vyřazené ID vyřadí i ostatní řádky téže skupiny Withings,
     * takže opakovaný import nevrátí do grafu tuk k váze označené jako cizí.
     */
    fun exclusions(excludedIds: Collection<String>): MeasurementExclusions {
        val ids = excludedIds.toHashSet()
        val groups = ids.mapNotNullTo(HashSet()) { groupKeyOfId(it) }
        return MeasurementExclusions { id -> id in ids || groupKeyOfId(id)?.let { it in groups } == true }
    }

    fun confirmations(confirmedKeys: Collection<String>): MeasurementConfirmations {
        val keys = confirmedKeys.toHashSet()
        return MeasurementConfirmations { it in keys }
    }

    /** Roztřídí řádky podle vlastníkova pohledu. [rows] musí obsahovat i váhy (včetně smazaných) daného období. */
    fun classify(rows: List<MetricObservation>, view: View): Classified {
        val usable = usableRows(rows, view)
        val anchors = AnchorIndex(usable.filter { it.type == MetricType.WEIGHT })

        // Smazané váhy do shluků patří také: vyřazené vážení musí skrýt i svou kopii z jiného zdroje.
        val clusters = DuplicateLinker.cluster(anchors.all.map { if (it.deleted) it.copy(deleted = false) else it })
            .map { c -> c.members.mapNotNull { anchors.byId[it.id] } }
        val clusterOfAnchor = HashMap<String, List<MetricObservation>>()
        val statusOfCluster = HashMap<String, Status>()
        for (members in clusters) {
            val status = clusterStatus(members, view)
            for (m in members) {
                clusterOfAnchor[m.id] = members
                statusOfCluster[m.id] = status
            }
        }

        val anchorOfRow = HashMap<String, MetricObservation>()
        val statusOfRow = HashMap<String, Status>()
        for (row in usable) {
            val anchor = anchors.anchorFor(row)
            if (anchor != null) anchorOfRow[row.id] = anchor
            statusOfRow[row.id] = rowStatus(row, anchor, statusOfCluster)
        }
        return Classified(view, usable, statusOfRow, anchorOfRow, clusters, clusterOfAnchor)
    }

    /**
     * Poslední platná hodnota: z posledního dne s daty vyhrává preferovaný zdroj (i když nejde o duplicitu),
     * při shodě novější měření.
     */
    fun latestOfLastDay(effective: List<MetricObservation>, preference: List<Provider>): MetricObservation? {
        if (effective.isEmpty()) return null
        fun day(o: MetricObservation) = o.localDate ?: TimeRules.localDate(o.startUtcMs, o.zoneId).toString()
        val lastDay = effective.maxOf(::day)
        return effective.filter { day(it) == lastDay }
            .sortedWith(
                compareBy<MetricObservation> { o -> preference.indexOf(o.provider).let { if (it < 0) Int.MAX_VALUE else it } }
                    .thenByDescending { it.startUtcMs },
            )
            .first()
    }

    /** Výsledek [classify]: odpovídá na všechny otázky obrazovek nad stejným roztříděním. */
    class Classified internal constructor(
        private val view: View,
        private val rows: List<MetricObservation>,
        private val statusOfRow: Map<String, Status>,
        private val anchorOfRow: Map<String, MetricObservation>,
        private val clusters: List<List<MetricObservation>>,
        private val clusterOfAnchor: Map<String, List<MetricObservation>>,
    ) {
        private fun rank(provider: Provider): Int =
            view.preference.indexOf(provider).let { if (it < 0) Int.MAX_VALUE else it }

        /** Stav řádku; `null` = řádek se vlastníkovi nepočítá (jiný profil Withings, skrytá aplikace, syntetická záloha). */
        fun status(observationId: String): Status? = statusOfRow[observationId]

        /**
         * Platné řádky daného typu: jedno měření na shluk duplicit podle pořadí zdrojů, seřazené podle času.
         * S [includePending] i vážení čekající na rozhodnutí (označená jako `SUSPECT`).
         */
        fun effective(type: MetricType, includePending: Boolean = false): List<MetricObservation> {
            val wanted = rows.mapNotNull { row ->
                if (row.type != type) return@mapNotNull null
                when (statusOfRow[row.id]) {
                    Status.SHOWN -> if (row.quality == Quality.SUSPECT) row.copy(quality = Quality.OK) else row
                    Status.PENDING -> if (includePending) row.copy(quality = Quality.SUSPECT) else null
                    else -> null
                }
            }
            return TrendSelector.points(wanted, view.preference, includeSuspect = true).sortedBy { it.startUtcMs }
        }

        /** Vážení čekající na rozhodnutí: jedna váha na vážení (preferovaný zdroj), nejnovější první. */
        fun pending(): List<MetricObservation> =
            clusters.mapNotNull { members ->
                members.filter { statusOfRow[it.id] == Status.PENDING }
                    .minByOrNull { rank(it.provider) }
                    ?.copy(quality = Quality.SUSPECT)
            }.sortedByDescending { it.startUtcMs }

        /** Celé vážení, ke kterému [observationId] patří; `null`, když řádek mezi roztříděnými není. */
        fun weighingOf(observationId: String): Weighing? =
            rows.firstOrNull { it.id == observationId }?.let { row ->
                anchorOfRow[row.id]?.let(::weighingAround) ?: Weighing(emptyList(), listOf(row))
            }

        private fun weighingAround(anchor: MetricObservation): Weighing {
            val anchors = clusterOfAnchor[anchor.id] ?: listOf(anchor)
            val anchorIds = anchors.mapTo(HashSet()) { it.id }
            val groups = anchors.mapNotNullTo(HashSet()) { groupKeyOfId(it.id) }
            val members = rows.filter { r ->
                r.id in anchorIds ||
                    anchorOfRow[r.id]?.id in anchorIds ||
                    groupKeyOfId(r.id)?.let { it in groups } == true
            }
            return Weighing(anchors, members)
        }

        /** Řádky vážení pocházející ze stejného zdroje jako [observationId] (to, co se přeposílá dítěti). */
        fun sameSourceRowsOf(observationId: String): List<MetricObservation> {
            val row = rows.firstOrNull { it.id == observationId }
            val anchor = row?.let { anchorOfRow[it.id] } ?: return listOfNotNull(row)
            val group = groupKeyOfId(anchor.id)
            return rows.filter { r ->
                r.id == anchor.id ||
                    (anchorOfRow[r.id]?.id == anchor.id && DuplicateLinker.sameSource(r, anchor)) ||
                    (group != null && groupKeyOfId(r.id) == group)
            }
        }
    }
}

/**
 * Řádky, které se vlastníkovi počítají: jeho profil, neskryté aplikace, bez syntetické zálohy vedle skutečných vah a bez
 * vážení z Withings, které je v účtu Garmin opsané (ručně bývá zapsané v jinou hodinu, takže ho čas nespojí).
 */
private fun usableRows(rows: List<MetricObservation>, view: Weighings.View): List<MetricObservation> {
    val owned = rows.filter { isOwned(it, view) }
    val hasRealWeights = view.withingsConnected ||
        owned.any { it.type == MetricType.WEIGHT && !it.deleted && !isSynthetic(it) }
    val real = if (hasRealWeights) owned.filterNot { it.type == MetricType.WEIGHT && isSynthetic(it) } else owned
    val weights = real.filter { it.type == MetricType.WEIGHT && !it.deleted }
    val scale = weights.filter { it.provider == Provider.WITHINGS_API && it.quality != Quality.SUSPECT }.groupBy(::localDay)
    // Kopii ze stejné chvíle spojí shlukování, a ta pak sdílí i rozhodnutí „Cizí“.
    val retyped = weights.filter { w ->
        val same = if (w.provider == Provider.GARMIN_PERSONAL) scale[localDay(w)].orEmpty().filter { abs(it.value - w.value) <= Weighings.RETYPED_KG } else emptyList()
        same.isNotEmpty() && same.none { abs(it.startUtcMs - w.startUtcMs) <= Weighings.LINK_WINDOW_MS }
    }.mapTo(HashSet()) { it.startUtcMs }
    return if (retyped.isEmpty()) real else real.filterNot { it.provider == Provider.GARMIN_PERSONAL && it.type in Weighings.BODY_TYPES && it.startUtcMs in retyped }
}

private fun localDay(o: MetricObservation): String = o.localDate ?: TimeRules.localDate(o.startUtcMs, o.zoneId).toString()

/** Váhy (kotvy vážení) dohledatelné podle ID, skupiny zdroje a času v rámci téhož zdroje. */
private class AnchorIndex(val all: List<MetricObservation>) {
    val byId: Map<String, MetricObservation> = all.associateBy { it.id }
    private val byGroup = HashMap<String, MetricObservation>().also { map ->
        for (a in all) Weighings.groupKeyOfId(a.id)?.let { map[it] = a }
    }
    private val bySource = all.groupBy(::sourceKey).mapValues { (_, list) -> list.sortedBy { it.startUtcMs } }

    fun anchorFor(row: MetricObservation): MetricObservation? =
        if (row.type == MetricType.WEIGHT) {
            byId[row.id]
        } else {
            Weighings.groupKeyOfId(row.id)?.let { byGroup[it] }
                ?: bySource[sourceKey(row)].orEmpty().takeIf { row.type in Weighings.BODY_TYPES }
                    ?.let { nearestAnchor(it, row.startUtcMs) }
        }
}

private fun rowStatus(
    row: MetricObservation,
    anchor: MetricObservation?,
    statusOfCluster: Map<String, Weighings.Status>,
): Weighings.Status = when {
    row.deleted -> Weighings.Status.HIDDEN
    anchor == null -> if (row.quality == Quality.SUSPECT) Weighings.Status.PENDING else Weighings.Status.SHOWN
    anchor.deleted -> Weighings.Status.HIDDEN
    else -> {
        val weighing = statusOfCluster[anchor.id] ?: Weighings.Status.SHOWN
        if (weighing == Weighings.Status.SHOWN && Weighings.isImplausible(row)) Weighings.Status.HIDDEN else weighing
    }
}

private fun isOwned(obs: MetricObservation, view: Weighings.View): Boolean = when (obs.provider) {
    Provider.WITHINGS_API ->
        view.activeWithingsAccount == null || obs.accountId in setOf(view.activeWithingsAccount, Weighings.CSV_ACCOUNT) ||
            Weighings.isFamilyPush(obs)
    Provider.HEALTH_CONNECT -> obs.origin == null || obs.origin !in view.hiddenOrigins
    else -> true
}

private fun isSynthetic(obs: MetricObservation): Boolean = obs.id.startsWith(Weighings.SYNTHETIC_WEIGHT_PREFIX)

/** Klíč zdroje ve shodě s [DuplicateLinker.sameSource]. */
private fun sourceKey(obs: MetricObservation): Triple<Provider, String, String?> =
    Triple(obs.provider, obs.accountId, if (obs.provider == Provider.HEALTH_CONNECT) obs.origin else null)

private fun clusterStatus(members: List<MetricObservation>, view: Weighings.View): Weighings.Status {
    val live = members.filter { !it.deleted }
    val range = view.weightRangeKg
    val outOfRange = range != null && live.any { it.value !in range } && live.none(Weighings::isExplicitlyMine)
    return when {
        live.isEmpty() || members.any { it.id in view.rejected } -> Weighings.Status.HIDDEN
        members.any { Weighings.weighingKey(it) in view.confirmed } -> Weighings.Status.SHOWN
        outOfRange || live.any { it.quality == Quality.SUSPECT } -> Weighings.Status.PENDING
        else -> Weighings.Status.SHOWN
    }
}

/** Nejbližší váha téhož zdroje do [Weighings.LINK_WINDOW_MS]; při stejné vzdálenosti má přednost nesmazaná. */
private fun nearestAnchor(sorted: List<MetricObservation>, atMs: Long): MetricObservation? {
    var lo = 0
    var hi = sorted.size
    while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid].startUtcMs < atMs - Weighings.LINK_WINDOW_MS) lo = mid + 1 else hi = mid
    }
    var best: MetricObservation? = null
    var i = lo
    while (i < sorted.size && sorted[i].startUtcMs <= atMs + Weighings.LINK_WINDOW_MS) {
        val current = best
        if (current == null || isCloser(sorted[i], current, atMs)) best = sorted[i]
        i++
    }
    return best
}

private fun isCloser(candidate: MetricObservation, current: MetricObservation, atMs: Long): Boolean {
    val dc = abs(candidate.startUtcMs - atMs)
    val db = abs(current.startUtcMs - atMs)
    val liveInsteadOfDeleted = current.deleted && !candidate.deleted
    return dc < db || (dc == db && liveInsteadOfDeleted)
}
