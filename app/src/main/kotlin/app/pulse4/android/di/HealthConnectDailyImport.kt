package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.HealthConnectPrecedence
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.toDomain
import app.pulse4.android.data.toRow
import app.pulse4.domain.Activity
import app.pulse4.domain.ActivityCopies
import app.pulse4.domain.PLog
import app.pulse4.domain.Provider
import app.pulse4.domain.TimeRules
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.sync.Wire
import app.pulse4.withings.HcDaySteps
import app.pulse4.withings.HcDirectDay
import app.pulse4.withings.HcExercise
import app.pulse4.withings.HcHeartWindows
import app.pulse4.withings.HcKind
import app.pulse4.withings.HcPoint
import app.pulse4.withings.HcSleep
import app.pulse4.withings.HealthConnectActivities
import app.pulse4.withings.HealthConnectDaily
import app.pulse4.withings.HealthConnectOverlap
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable

/** Které dny změnily zápisy v Health Connect. Smazaný záznam nese jen ID, den z něj poznat nejde. */
internal class HcDailyChanges(val days: Set<LocalDate>, val deletions: Boolean, val nextToken: String, val hasMore: Boolean, val expired: Boolean)

/** Čtení denních údajů z Health Connect oddělené od Androidu. Časy jsou v ms UTC, konec se nepočítá. */
internal interface HcDailyReader {
    suspend fun newToken(kinds: Set<HcKind>): String
    suspend fun changes(token: String, zone: String): HcDailyChanges
    suspend fun sleep(fromMs: Long, toMs: Long): List<HcSleep>
    suspend fun heartRate(fromMs: Long, toMs: Long): HcHeartWindows
    suspend fun resting(fromMs: Long, toMs: Long): List<HcPoint>
    suspend fun hrv(fromMs: Long, toMs: Long): List<HcPoint>

    /** Součty po dnech a aplikacích. [known] = aplikace, které už dřív kroky zapsaly. */
    suspend fun steps(from: LocalDate, to: LocalDate, known: Set<String>): List<HcDaySteps>
    suspend fun exercise(fromMs: Long, toMs: Long): List<HcExercise>
}

/** Pokračování čtení: token změn a dny, které z prvního (nebo nového) čtení ještě zbývají. */
@Serializable
internal data class HcDailyState(val kinds: Set<HcKind>, val token: String, val pendingFrom: String? = null, val pendingTo: String? = null)

/**
 * Spánek, tep, klidový tep, HRV, kroky a aktivity z Health Connect.
 *
 * Na rozdíl od vážení se nepřebírají jednotlivé záznamy (těch bývají tisíce denně), ale celé dny: změny jen řeknou,
 * které dny se mají přečíst znovu. První čtení jde po týdnech od nejnovějšího a po přerušení pokračuje, kde skončilo.
 * Řádky, které se kvůli přednosti jiného zdroje nezapočítají, zůstávají uložené s `deleted = 1`.
 */
internal class HealthConnectDailyImport(private val sl: ServiceLocator) {
    private val json = Wire.json
    private val db get() = sl.db
    private val zone get() = sl.settings.zoneId

    private var state: HcDailyState?
        get() = sl.settings.healthConnectDailyState?.let { runCatchingCancellable { json.decodeFromString(HcDailyState.serializer(), it) }.getOrNull() }
        set(v) { sl.settings.healthConnectDailyState = v?.let { json.encodeToString(HcDailyState.serializer(), it) } }

    /** Vrací počet nových nebo změněných údajů, které se započítávají. */
    suspend fun sync(reader: HcDailyReader, kinds: Set<HcKind>, nowMs: Long): Int {
        HealthConnectPrecedence.install(db)
        val today = TimeRules.localDate(nowMs, zone)
        var current = state?.takeIf { it.kinds == kinds } ?: restart(reader, kinds, today)
        val changed = sortedSetOf<LocalDate>()
        var token = current.token
        var deletions = false
        var pages = 0
        while (true) {
            val page = reader.changes(token, zone)
            if (page.expired || ++pages > MAX_CHANGE_PAGES) {
                current = restart(reader, kinds, today)
                token = current.token
                changed.clear()
                break
            }
            changed += page.days
            deletions = deletions || page.deletions
            token = page.nextToken
            if (!page.hasMore) break
        }
        if (deletions) changed += (0L..DELETION_DAYS).map(today::minusDays)
        var saved = 0
        for ((from, to) in runs(changed.filter { it <= today }.toSortedSet())) saved += readDays(reader, kinds, from, to, today)
        current = current.copy(token = token).also { state = it }
        while (true) {
            val from = current.pendingFrom?.let(LocalDate::parse) ?: break
            val to = LocalDate.parse(current.pendingTo)
            val start = maxOf(from, to.minusDays(CHUNK_DAYS - 1))
            saved += readDays(reader, kinds, start, to, today)
            current = (if (start == from) current.copy(pendingFrom = null, pendingTo = null) else current.copy(pendingTo = start.minusDays(1).toString()))
                .also { state = it }
        }
        return saved
    }

    /** Token se bere PŘED čtením: co se zapíše během čtení, přijde v dalších změnách. */
    private suspend fun restart(reader: HcDailyReader, kinds: Set<HcKind>, today: LocalDate): HcDailyState =
        HcDailyState(kinds, reader.newToken(kinds), today.minusDays(FIRST_DAYS).toString(), today.toString()).also { state = it }

    /** Souvislé úseky změněných dnů, nejvýš po týdnu; den předtím se čte také, protože úprava mohla spánek přesunout. */
    private fun runs(days: Set<LocalDate>): List<Pair<LocalDate, LocalDate>> {
        val out = ArrayList<Pair<LocalDate, LocalDate>>()
        for (day in days.flatMapTo(sortedSetOf()) { listOf(it.minusDays(1), it) }) {
            val last = out.lastOrNull()
            if (last != null && last.second.plusDays(1) == day && ChronoUnit.DAYS.between(last.first, day) < CHUNK_DAYS) {
                out[out.lastIndex] = last.first to day
            } else {
                out += day to day
            }
        }
        return out
    }

    /** Dny starší, než dovoluje oprávnění, Health Connect odmítne; nové čtení by dopadlo stejně, proto se přeskočí. */
    private suspend fun readDays(reader: HcDailyReader, kinds: Set<HcKind>, from: LocalDate, to: LocalDate, today: LocalDate): Int = try {
        store(reader, kinds, from, to)
    } catch (e: SecurityException) {
        if (from >= today.minusDays(FIRST_DAYS)) throw e
        PLog.w("HealthConnect", e) { "days before the readable window skipped" }
        0
    }

    private fun startMs(day: LocalDate) = day.atStartOfDay(ZoneId.of(zone)).toInstant().toEpochMilli()

    private suspend fun store(reader: HcDailyReader, kinds: Set<HcKind>, from: LocalDate, to: LocalDate): Int {
        val days = from.toString()..to.toString()
        val fromMs = startMs(from)
        val toMs = startMs(to.plusDays(1))
        val sleep = if (HcKind.SLEEP in kinds) reader.sleep(fromMs - NIGHT_BEFORE_MS, toMs) else emptyList()
        val measured = kinds.associateWith { kind ->
            when (kind) {
                HcKind.SLEEP -> HealthConnectDaily.sleep(sleep, zone)
                HcKind.HEART_RATE -> HealthConnectDaily.heartRate(reader.heartRate(fromMs, toMs), zone)
                HcKind.RESTING_HEART_RATE -> HealthConnectDaily.resting(reader.resting(fromMs, toMs), zone)
                HcKind.HRV -> HealthConnectDaily.hrv(reader.hrv(fromMs - NIGHT_BEFORE_MS, toMs), sleep, zone)
                HcKind.STEPS -> HealthConnectDaily.steps(reader.steps(from, to, knownOrigins()), zone)
                HcKind.ACTIVITIES -> emptyList()
            }.filter { it.localDate!! in days }
        }
        val exercises = if (HcKind.ACTIVITIES in kinds) reader.exercise(fromMs, toMs) else null
        var saved = 0
        db.runInTransaction {
            // Prázdná odpověď nic nemaže: nejde odlišit od výpadku a historie by zmizela.
            val read = measured.filterValues { it.isNotEmpty() }
            saved += settle(days.start, days.endInclusive, read.keys, read.values.flatten().associate { it.id to it.toRow() })
            exercises?.let { saved += storeActivities(it, fromMs, toMs) }
        }
        return saved
    }

    private fun knownOrigins(): Set<String> =
        db.observations().originsOf(Provider.HEALTH_CONNECT.name).filter { HcKind.STEPS.types.first().name == it.type }.map { it.source }.toSet()

    /**
     * Uloží [fresh] místo dosavadních řádků druhů [replaced] a ve všech druzích znovu rozhodne, které řádky se započítají.
     * Zapisuje jen rozdíly, aby nezměněné dny nebudily přepočty ani sdílení.
     */
    private fun settle(
        from: String, to: String, replaced: Set<HcKind> = emptySet(), fresh: Map<String, ObservationRow> = emptyMap(),
    ): Int {
        val dao = db.observations()
        val types = HcKind.DAILY_TYPES.map { it.name }
        val stored = dao.ofProvider(Provider.HEALTH_CONNECT.name, types, from, to).associateBy { it.id }
        val replacedTypes = replaced.flatMap { it.types }.mapTo(HashSet()) { it.name }
        val gone = stored.values.filter { it.type in replacedTypes && it.id !in fresh }.map { it.id }
        val rows = (stored - gone.toSet()) + fresh
        val direct = dao.directDays(types, from, to).mapNotNullTo(HashSet()) { d ->
            HcKind.entries.firstOrNull { k -> k.types.firstOrNull()?.name == d.type }?.let { HcDirectDay(it, d.localDate) }
        }
        val visible = HealthConnectOverlap.visible(rows.values.map { it.copy(deleted = false).toDomain() }, direct, sl.settings.healthConnectHiddenOrigins) -
            db.exclusions().allIds().toSet()
        val changed = rows.values.map { it.copy(deleted = it.id !in visible) }.filter { it != stored[it.id] }
        gone.chunked(ID_BATCH).forEach(dao::remove)
        if (changed.isNotEmpty()) dao.upsert(changed)
        return changed.count { !it.deleted }
    }

    private fun storeActivities(found: List<HcExercise>, fromMs: Long, toMs: Long): Int {
        val store = RoomActivityStore(db)
        val hidden = sl.settings.healthConnectHiddenOrigins
        val mine = found.filter { it.origin !in hidden }.mapNotNull { HealthConnectDaily.activity(it, zone) }
        val direct = if (mine.isEmpty()) emptyList() else {
            store.between(fromMs - WeakerCopies.LONGEST_MS, toMs).filterNot { it.id.startsWith(HealthConnectActivities.ID_PREFIX) }
                .mapNotNull { ActivityEditing.activity(it.json) } + store.deleted().mapNotNull(ActivityEditing::original)
        }
        val keep = HealthConnectActivities.keep(mine, direct)
        val stored = db.activities().fromHealthConnect(fromMs, toMs - 1).associateBy { it.id }
        if (found.isNotEmpty()) (stored.keys - keep.map { it.id }.toSet()).forEach(store::delete)
        val changed = keep.filter { a ->
            val shown = store.edit(a.id)?.let { ActivityEditing.decode(it).applyTo(a) } ?: a
            stored[a.id]?.json != json.encodeToString(Activity.serializer(), shown)
        }
        changed.forEach { ActivityEditing.put(store, it) }
        return changed.count { it.id !in stored }
    }

    /** Po změně volby, které aplikace se započítávají. Tréninky vypnuté aplikace zmizí a po zapnutí se načtou znovu. */
    fun originsChanged(nowMs: Long, hiddenPackage: String?) = db.runInTransaction {
        settle(FIRST_DATE, LAST_DATE)
        val store = RoomActivityStore(db)
        if (hiddenPackage != null) {
            db.activities().fromHealthConnect(0, Long.MAX_VALUE).filter { ActivityEditing.activity(it.json)?.accountId == hiddenPackage }.forEach { store.delete(it.id) }
        }
        // I po vypnutí: trénink, který dosud zastupovala vypnutá aplikace, může mít kopii z jiné.
        val today = TimeRules.localDate(nowMs, zone)
        state = state?.copy(pendingFrom = today.minusDays(FIRST_DAYS).toString(), pendingTo = today.toString())
    }

    private companion object {
        /** Bez oprávnění k historii je čitelných 30 dní; spánek prvního dne začíná o den a půl dřív. */
        const val FIRST_DAYS = 28L
        const val CHUNK_DAYS = 7L
        const val DELETION_DAYS = 6L
        const val MAX_CHANGE_PAGES = 60
        const val NIGHT_BEFORE_MS = 36 * 3_600_000L
        const val ID_BATCH = 500
        const val FIRST_DATE = "0000-01-01"
        const val LAST_DATE = "9999-12-31"
    }
}

/** Kopie tréninku ze slabšího zdroje ([ActivityCopies]) ustoupí, jakmile týž trénink přinese lepší. */
internal object WeakerCopies {
    const val LONGEST_MS = 2 * 86_400_000L

    fun absorb(store: ActivityImportStore, row: ActivityRow, copies: (Long, Long) -> List<ActivityRow>) {
        val rank = ActivityCopies.rank(row.id)
        if (rank == 0) return
        val near = copies(row.startUtcMs - LONGEST_MS, row.startUtcMs + LONGEST_MS).filter { ActivityCopies.rank(it.id) < rank }
        if (near.isEmpty()) return
        val direct = ActivityEditing.activity(row.json) ?: return
        for (copy in near) {
            if (ActivityEditing.activity(copy.json)?.let { HealthConnectActivities.same(it, direct) } != true) continue
            store.renamed(copy.id, row.id)
            // Název, poznámka a hodnocení, které uživatel ke kopii napsal, přejdou na trénink z přímého zdroje.
            store.edit(copy.id)?.takeIf { store.edit(row.id) == null }?.let { edit ->
                store.saveEdit(edit.copy(activityId = row.id))
                store.delete(copy.id)
                ActivityEditing.put(store, direct)
            } ?: store.delete(copy.id)
        }
    }
}
