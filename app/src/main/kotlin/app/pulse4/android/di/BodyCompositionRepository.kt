package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.toDomain
import app.pulse4.domain.MeasurementConfirmations
import app.pulse4.domain.MeasurementExclusions
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.Weighings
import app.pulse4.domain.runCatchingCancellable
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/**
 * Referenční hodnoty pro přepočty složení těla (kg ↔ %). Obrazovka Metriky, detail metriky i historie je berou
 * odsud, takže stejný den nemá na dvou obrazovkách dvě různé hodnoty.
 */
data class BodyReference(
    val refWeightKg: Double?,
    val weightsByDate: Map<String, Double>,
    val latestMuscleKg: Double?,
    val latestFatPct: Double?,
    val latestBoneKg: Double?,
)

/**
 * Jediné místo, které z uložených řádků sestavuje vlastníkův pohled na váhu a složení těla: aktivní profil
 * Withings, ochranný váhový filtr, rozhodnutí „Moje“ / „Cizí“ nad celým vážením a pořadí zdrojů. Čte ho
 * obrazovka Dnes, Metriky, detail metriky, historie vážení i sdílení ([forSharing]) – pravidla jsou v
 * [Weighings], tady se jen načítají data a nastavení.
 */
class BodyCompositionRepository internal constructor(
    private val db: () -> AppDatabase,
    private val settings: Settings,
    private val activeWithingsAccount: () -> String?,
    private val withingsConnected: () -> Boolean,
) {
    private val verdictLock = Any()

    /** Vlastníkův pohled podle aktuálního nastavení a dosavadních rozhodnutí. */
    fun view(): Weighings.View = Weighings.View(
        activeWithingsAccount = activeWithingsAccount(),
        weightRangeKg = if (settings.weightFilterEnabled) settings.weightFilterMinKg..settings.weightFilterMaxKg else null,
        // Pořadí zdrojů je konstanta společná s projekcí pro sdílení (dřívější nastavení bez UI, H2-11).
        preference = app.pulse4.domain.Weighings.DEFAULT_PREFERENCE,
        confirmed = settings.confirmedWeighings.toHashSet(),
        rejected = db().exclusions().allIds().toHashSet(),
        withingsConnected = withingsConnected(),
        hiddenOrigins = settings.healthConnectHiddenOrigins,
    )

    /** Vyřazení pro import: platí pro celou skupinu měření, ne jen pro jeden řádek. */
    fun importExclusions(): MeasurementExclusions = Weighings.exclusions(db().exclusions().allIds())

    /** Potvrzení pro import: potvrzené vážení se dalším čtením ze zdroje nevrací mezi nejednoznačná. */
    fun importConfirmations(): MeasurementConfirmations = Weighings.confirmations(settings.confirmedWeighings)

    /**
     * Efektivní řádky složení těla (a EKG) za posledních [days] dní: jedno platné měření na vážení, bez cizích
     * profilů, bez vyřazených a nerozhodnutých vážení. Všechny obrazovky i sdílení vycházejí z této funkce.
     */
    fun effectiveRows(
        types: Collection<MetricType>,
        days: Int,
        includePending: Boolean = false,
    ): Map<MetricType, List<MetricObservation>> {
        val classified = classified(types, days)
        return types.distinct().associateWith { classified.effective(it, includePending) }
    }

    /** Poslední platná hodnota každého typu (z posledního dne s daty vyhrává preferovaný zdroj). */
    fun latest(types: Collection<MetricType>, days: Int): Map<MetricType, MetricObservation> {
        val result = LinkedHashMap<MetricType, MetricObservation>()
        var missing = types.distinct()
        // Poslední hodnoty bývají čerstvé: krátké okno stačí skoro vždy a nenačítá dva roky řádků.
        for (window in listOf(minOf(days, RECENT_DAYS), days).distinct()) {
            if (missing.isEmpty()) break
            val view = view()
            val classified = Weighings.classify(load(missing, window), view)
            for (type in missing) {
                Weighings.latestOfLastDay(classified.effective(type), view.preference)?.let { result[type] = it }
            }
            missing = missing.filter { it !in result }
        }
        return types.distinct().mapNotNull { t -> result[t]?.let { t to it } }.toMap(LinkedHashMap())
    }

    /** Vážení čekající na rozhodnutí uživatele (nejednoznačná osoba nebo váha mimo ochranný filtr). */
    fun pendingWeighings(days: Int): List<MetricObservation> =
        classified(listOf(MetricType.WEIGHT), days).pending()

    /**
     * Referenční váha a poslední složení těla z efektivních řádků – stejné pro Metriky i detail metriky.
     * Když v okně [days] hodnota chybí, použije se poslední platná starší (nikdy surový řádek z databáze).
     */
    fun reference(days: Int): BodyReference {
        val types = listOf(MetricType.WEIGHT, MetricType.MUSCLE_MASS, MetricType.BODY_FAT, MetricType.BONE_MASS)
        val rows = effectiveRows(types, days)
        val weights = rows[MetricType.WEIGHT].orEmpty().filter { it.value in REFERENCE_WEIGHT_KG }
        val missing = types.filter { t -> (if (t == MetricType.WEIGHT) weights else rows[t].orEmpty()).isEmpty() }
        val older = if (missing.isEmpty() || days >= LATEST_DAYS) emptyMap() else latest(missing, LATEST_DAYS)
        fun last(type: MetricType): Double? = rows[type].orEmpty().lastOrNull()?.value ?: older[type]?.value
        return BodyReference(
            refWeightKg = weights.lastOrNull()?.value
                ?: older[MetricType.WEIGHT]?.value?.takeIf { it in REFERENCE_WEIGHT_KG },
            weightsByDate = weights.filter { it.localDate != null }.associate { it.localDate!! to it.value },
            latestMuscleKg = last(MetricType.MUSCLE_MASS),
            latestFatPct = last(MetricType.BODY_FAT),
            latestBoneKg = last(MetricType.BONE_MASS),
        )
    }

    /**
     * Stav řádků pro seznam historie: `SHOWN` = započítává se, `PENDING` = čeká na rozhodnutí, `HIDDEN` =
     * nezapočítává se; řádek, který ve výsledku chybí, vlastníkovi nepatří (jiný profil Withings) a nezobrazuje se.
     */
    fun statuses(rows: List<MetricObservation>): Map<String, Weighings.Status> {
        if (rows.isEmpty()) return emptyMap()
        val days = rows.map(::dayOf)
        val from = days.min().minusDays(1)
        val to = days.max().plusDays(1)
        val types = rows.mapTo(LinkedHashSet()) { it.type }
        val classified = Weighings.classify(loadBetween(types, from, to), view())
        return rows.mapNotNull { r -> classified.status(r.id)?.let { r.id to it } }.toMap()
    }

    /**
     * Vlastníkův pohled na hranici sdílení: z řádků složení těla projdou jen ty, které vlastník vidí ve svých
     * grafech. Duplicity z více zdrojů zůstávají (o zdroji rozhoduje filtr zdrojů sdílení a pořadí zdrojů).
     */
    fun forSharing(observations: List<MetricObservation>, from: String, to: String): List<MetricObservation> {
        if (observations.none { it.type in Weighings.BODY_TYPES }) return observations
        val fromDate = runCatchingCancellable { LocalDate.parse(from) }.getOrNull() ?: return observations
        val toDate = runCatchingCancellable { LocalDate.parse(to) }.getOrNull() ?: return observations
        val classified = Weighings.classify(loadBetween(Weighings.BODY_TYPES, fromDate.minusDays(1), toDate.plusDays(1)), view())
        return observations.mapNotNull { o ->
            if (o.type !in Weighings.BODY_TYPES) return@mapNotNull o
            when (classified.status(o.id)) {
                Weighings.Status.SHOWN -> if (o.quality == Quality.SUSPECT) o.copy(quality = Quality.OK) else o
                else -> null
            }
        }
    }

    /**
     * Otisk nastavení, ze kterých [forSharing] vychází a jejichž změna se nepropíše do uložených měření: aktivní
     * profil Withings, ochranný váhový filtr a skryté aplikace Health Connect. Plánovač sdílení ho má ve svém otisku,
     * takže po takové změně porovná všechny dny znovu a příjemci dostanou opravu nebo odebrání.
     *
     * Rozhodnutí „Moje“ / „Cizí“ sem nepatří: vždy zapisují do dotčených měření, a jejich den se proto přepočítá sám.
     */
    fun sharingViewSignature(): String = listOf(
        activeWithingsAccount().orEmpty(),
        withingsConnected().toString(),
        if (settings.weightFilterEnabled) "${settings.weightFilterMinKg}..${settings.weightFilterMaxKg}" else "",
        settings.healthConnectHiddenOrigins.sorted().joinToString(","),
    ).joinToString("|")

    /**
     * „Moje“: potvrdí celé vážení (váhu i její sourozence ze všech zdrojů). Rozhodnutí se uloží, takže ho další
     * synchronizace nevrátí a platí i pro váhu mimo ochranný filtr.
     */
    fun confirm(observationId: String) {
        val weighing = weighingOf(observationId)
        val keys = weighing?.keys ?: setOf(observationId)
        synchronized(verdictLock) {
            settings.confirmedWeighings = (settings.confirmedWeighings + keys).distinct().takeLast(MAX_CONFIRMED)
        }
        val ids = weighing?.rows.orEmpty()
            .filter { !it.deleted && it.quality == Quality.SUSPECT && !Weighings.isImplausible(it) }
            .map { it.id }
            .ifEmpty { listOf(observationId) }
        db().runInTransaction { ids.forEach { db().observations().confirm(it) } }
    }

    /**
     * „Cizí“: vyřadí celé vážení – váhu, její sourozence (tuk, svaly, voda …) i kopie téhož vážení z jiných
     * zdrojů. Zdroj zůstane, ale do grafů ani sdílení už nevstoupí, ani po opakovaném importu.
     */
    fun reject(observationId: String, nowMs: Long) {
        val weighing = weighingOf(observationId)
        val ids = (weighing?.rows.orEmpty().map { it.id } + observationId).distinct()
        db().runInTransaction {
            ids.forEach { db().exclusions().put(ExcludedRow(it, nowMs)) }
            db().observations().markDeleted(ids)
        }
        val keys = weighing?.keys.orEmpty()
        if (keys.isNotEmpty()) {
            synchronized(verdictLock) {
                val current = settings.confirmedWeighings
                if (current.any { it in keys }) settings.confirmedWeighings = current.filterNot { it in keys }
            }
        }
    }

    /** Řádky vážení ze stejného zdroje jako [observationId] (váha a její sourozenci) – to, co se přeposílá dítěti. */
    fun sameSourceRows(observationId: String): List<MetricObservation> =
        classifiedAround(observationId)?.sameSourceRowsOf(observationId).orEmpty().filter { !it.deleted }

    private fun weighingOf(observationId: String): Weighings.Weighing? =
        classifiedAround(observationId)?.weighingOf(observationId)

    /** Roztřídění okolí jednoho měření bez omezení na aktivní profil (rozhodnout lze o jakémkoli řádku). */
    private fun classifiedAround(observationId: String): Weighings.Classified? {
        val row = db().observations().byIds(listOf(observationId)).firstOrNull()?.toDomain() ?: return null
        val day = dayOf(row)
        val rows = loadBetween(Weighings.BODY_TYPES + GROUP_COMPANION_TYPES + row.type, day.minusDays(1), day.plusDays(1))
        return Weighings.classify(rows, view().copy(activeWithingsAccount = null))
    }

    private fun classified(types: Collection<MetricType>, days: Int): Weighings.Classified =
        Weighings.classify(load(types, days), view())

    private fun load(types: Collection<MetricType>, days: Int): List<MetricObservation> {
        val today = LocalDate.now(zone())
        return loadBetween(types, today.minusDays(days.toLong()), today)
    }

    /** Řádky včetně smazaných; k typům složení těla se vždy přidá váha, podle které se vážení posuzuje. */
    private fun loadBetween(types: Collection<MetricType>, from: LocalDate, to: LocalDate): List<MetricObservation> {
        val wanted = LinkedHashSet(types)
        if (wanted.any { it in Weighings.BODY_TYPES }) wanted += MetricType.WEIGHT
        if (wanted.isEmpty()) return emptyList()
        return db().observations()
            .ofTypesIncludingDeleted(wanted.map { it.name }, from.toString(), to.toString())
            .map { it.toDomain() }
    }

    private fun dayOf(obs: MetricObservation): LocalDate =
        obs.localDate?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }
            ?: Instant.ofEpochMilli(obs.startUtcMs).atZone(zone()).toLocalDate()

    private fun zone(): ZoneId = runCatchingCancellable { ZoneId.of(settings.zoneId) }.getOrElse { ZoneId.systemDefault() }

    private companion object {
        const val RECENT_DAYS = 90
        const val LATEST_DAYS = 730
        const val MAX_CONFIRMED = 2_000
        val REFERENCE_WEIGHT_KG = 25.0..250.0

        /** Hodnoty, které váha měří ve stejné skupině jako váhu (tep ve stoje, SpO2) a patří ke stejné osobě. */
        val GROUP_COMPANION_TYPES = setOf(MetricType.HEART_RATE, MetricType.SPO2)
    }
}
