package app.pulse4.android.di

import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.RoomPlanStore
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.TrackCodec
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.ZoneMode
import app.pulse4.android.data.ZoneModes
import app.pulse4.android.data.toRow
import app.pulse4.backup.BackupArchive
import app.pulse4.backup.BackupException
import app.pulse4.domain.Activity
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import app.pulse4.sharing.PrivacyZone
import app.pulse4.training.ExportRecord
import app.pulse4.training.PlanMerge
import app.pulse4.training.PlanOwnership
import app.pulse4.training.PlanRevision
import java.io.InputStream
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.jsonArray

/**
 * Obnova obsahu zálohy do databáze. Volající ji celou pouští v jedné transakci, takže neúspěch nezanechá nic napůl.
 * Pravidla:
 * 1. místní řádek má přednost: nic se nepřepisuje, doplňuje se jen to, co v telefonu chybí (a chybějící `origin`);
 * 2. co je v telefonu smazané nebo vyloučené, záloha nevrátí; vyloučení ze zálohy se přenáší a platí i pro místní řádky;
 * 3. položku, kterou tato verze aplikace neumí přečíst, obnova přeskočí a spočítá, nespadne kvůli ní celá;
 * 4. nastavení se obnovují jen z povoleného seznamu, takže archiv nemůže změnit věk, souhlasy ani stav migrací.
 */
internal class BackupRestorer(db: AppDatabase, private val selfId: String?, private val nowMs: Long, private val takeOverIdentity: Boolean = false) {
    private val dao = db.backup()

    /** Review G-01: the identity part; its rows are applied only when the phone takes the identity over. */
    val identity = IdentityBackupReader(db, takeOverIdentity)
    private val counts = RestoreCounts()
    private val rows = RowRestorer(db, counts)
    private val plans = PlanRestorer(db, nowMs) { counts.skipped++ }
    private val legacy = LegacyEntries(rows, plans, counts)
    private var manifest: BackupManifest? = null

    private val handlers: Map<String, (InputStream) -> Unit> = mapOf(
        BackupContent.MANIFEST to { data -> manifest = ManifestReader.read(data) },
        BackupContent.OBSERVATIONS to { data -> lines(data, ObservationLine.serializer(), ROW_BATCH, rows::observations) },
        BackupContent.EXCLUSIONS to { data -> lines(data, ExclusionLine.serializer(), ROW_BATCH, rows::exclusions) },
        BackupContent.ACTIVITIES to { data -> lines(data, ActivityLine.serializer(), 1) { rows.activity(it.single()) } },
        BackupContent.TRACKS to { data -> lines(data, TrackLine.serializer(), 1) { rows.track(it.single().toRow()) } },
        BackupContent.ACTIVITY_EDITS to { data -> lines(data, ActivityEditLine.serializer(), 1) { rows.activityEdit(it.single()) } },
        BackupContent.PLANS to { data -> lines(data, PlanRevisionLine.serializer(), 1) { plans.revision(it.single()) } },
        BackupContent.TEMPLATES to { data -> lines(data, TemplateLine.serializer(), 1) { rows.template(it.single()) } },
        BackupContent.EXPORTS to { data -> lines(data, ExportLine.serializer(), 1) { rows.exportRecord(it.single()) } },
        BackupContent.PREFERENCES to { data -> lines(data, SettingLine.serializer(), 1) { rows.preference(it.single()) } },
        BackupContent.V1_OBSERVATIONS to legacy::observations,
        BackupContent.V1_ACTIVITIES to legacy::activities,
        BackupContent.V1_PLANS to legacy::plans,
    )

    /** Zpracuje jednu položku archivu. Neznámou položku (z novější verze aplikace) nechá být. */
    fun entry(name: String, data: InputStream) {
        if (name.endsWith(BackupContent.LINES_SUFFIX) && manifest == null) throw BackupException(MISSING_MANIFEST)
        if (IdentityBackupContent.handles(name)) {
            identity.entry(name, data)
            return
        }
        val handler = handlers[name]
        when {
            handler != null -> handler(data)
            name.startsWith(BackupContent.V1_TRACK_PREFIX) -> legacy.track(name, data)
        }
    }

    /** Dokončí obnovu: vyloučená měření, vlastní plán a opravy dat, které musí nad obnovenými řádky proběhnout znovu. */
    fun finish(archiveVersion: Int): RestoreSummary {
        if (archiveVersion >= BackupArchive.VERSION && manifest == null) throw BackupException(MISSING_MANIFEST)
        val hidden = dao.deleteExcludedObservations()
        if (takeOverIdentity && identity.bundle == null) throw IdentityTakeoverRefused(null)
        if (takeOverIdentity) identity.enforceAgeInvariant(nowMs)
        // A takeover keeps the identity that owned the plan, so nothing is adopted.
        val adopted = plans.finish(manifest?.owner, if (takeOverIdentity) identity.bundle?.identityId else selfId)
        rows.finishZoneChoice()
        rearmContentMigrations()
        return RestoreSummary(
            archiveVersion = archiveVersion,
            observations = counts.observations,
            exclusions = counts.exclusions,
            activities = counts.activities,
            tracks = counts.tracks,
            planRevisions = plans.inserted,
            templates = counts.templates,
            exportRecords = counts.exportRecords,
            preferences = counts.preferences,
            alreadyPresent = counts.alreadyPresent + plans.alreadyPresent,
            skipped = counts.skipped,
            planAdopted = adopted,
            hiddenLocally = hidden,
        )
    }

    private fun <T> lines(data: InputStream, serializer: DeserializationStrategy<T>, batch: Int, apply: (List<T>) -> Unit) {
        val pending = ArrayList<T>(batch)
        data.bufferedReader(Charsets.UTF_8).forEachLine { line ->
            val item = if (line.isBlank()) null else decodeBackupItem(serializer, line)
            if (item != null) pending += item else if (line.isNotBlank()) counts.skipped++
            if (pending.size >= batch) {
                apply(pending)
                pending.clear()
            }
        }
        if (pending.isNotEmpty()) apply(pending)
    }

    private fun rearmContentMigrations() {
        val done = manifest?.dataMigrations.orEmpty().toSet()
        val touched = buildSet {
            if (counts.observations > 0) add(BackupContent.OBSERVATIONS)
            if (counts.activities + counts.tracks > 0) add(BackupContent.ACTIVITIES)
        }
        val stale = ContentMigration.entries.filter { it.flag !in done && it.entry in touched }
        if (stale.isNotEmpty()) dao.deleteSettings(stale.flatMap { it.keys })
    }

    private companion object {
        const val ROW_BATCH = 400
        val MISSING_MANIFEST get() = tr("Archiv je poškozený (chybí manifest)", "The archive is damaged (manifest missing)")
    }
}

internal class RestoreCounts {
    var observations = 0
    var exclusions = 0
    var activities = 0
    var tracks = 0
    var templates = 0
    var exportRecords = 0
    var preferences = 0
    var alreadyPresent = 0
    var skipped = 0
}

/** Jeden řádek nebo položka zálohy; `null`, když ji tato verze neumí přečíst (neznámá hodnota výčtu, chybějící pole). */
internal fun <T> decodeBackupItem(serializer: DeserializationStrategy<T>, text: String): T? = try {
    BackupContent.json.decodeFromString(serializer, text)
} catch (e: IllegalArgumentException) {
    // SerializationException je IllegalArgumentException.
    app.pulse4.domain.PLog.w("BackupRestorer") { "Skipping unreadable backup item: ${e.javaClass.simpleName}" }
    null
}

/** Vkládání řádků ze zálohy: jen co v telefonu chybí, místní řádek se nikdy nepřepisuje. */
internal class RowRestorer(private val db: AppDatabase, private val counts: RestoreCounts) {
    private val dao = db.backup()
    private val json = BackupContent.json
    private val insertedActivities = HashSet<String>()

    /** Typ, poskytovatele i kvalitu musí tato verze znát, jinak by řádek při čtení shodil obrazovku. */
    private fun ObservationLine.isReadable(): Boolean = runCatchingCancellable {
        Provider.valueOf(provider)
        MetricType.valueOf(type)
        Quality.valueOf(quality)
    }.isSuccess

    fun observations(batch: List<ObservationLine>) {
        val readable = batch.filter { it.isReadable() }.distinctBy { it.id }
        counts.skipped += batch.size - readable.size
        if (readable.isEmpty()) return
        val local = dao.observationOrigins(readable.map { it.id }).associate { it.id to it.origin }
        val missing = readable.filter { it.id !in local }
        if (missing.isNotEmpty()) counts.observations += dao.insertObservations(missing.map { it.toRow() }).count { it != NOT_INSERTED }
        counts.alreadyPresent += readable.size - missing.size
        for (line in readable) {
            val origin = line.origin
            if (origin != null && line.id in local && local[line.id] == null) dao.fillMissingOrigin(line.id, origin)
        }
    }

    fun exclusions(batch: List<ExclusionLine>) {
        counts.exclusions += dao.insertExclusions(batch.map { it.toRow() }).count { it != NOT_INSERTED }
    }

    fun activity(line: ActivityLine) = activity(line.toRow())

    fun activity(row: ActivityRow) {
        val isDeletedHere = DeletedActivities.of(db.activityEdits().get(row.id)) != null
        if (decodeBackupItem(Activity.serializer(), row.json) == null) {
            counts.skipped++
        } else if (isDeletedHere) {
            counts.alreadyPresent++
        } else {
            count(dao.insertActivity(row)) {
                counts.activities++
                insertedActivities += row.id
            }
        }
    }

    /** Úprava patří k podobě aktivity v záloze; k aktivitě, kterou telefon už měl, se nepřidává. */
    fun activityEdit(line: ActivityEditLine) {
        val edit = ActivityEditing.decode(line.toRow())
        if (edit.deletion != null) {
            // Mazání v účtu Garmin nejde vzít zpět, proto ho obnovená záloha nikdy sama nedokončí.
            val here = edit.copy(deletion = edit.deletion.copy(garmin = GarminDeletion.NO))
            val row = line.toRow().copy(json = json.encodeToString(ActivityEdit.serializer(), here), waiting = false)
            if (!db.activities().exists(line.activityId)) db.activityEdits().insertMissing(row)
        } else if (line.activityId in insertedActivities) db.activityEdits().insertMissing(line.toRow())
    }

    /** Trasa se vkládá v uloženém tvaru; bez aktivity nebo s nečitelnou kompresí se přeskočí. */
    fun track(row: TrackRow) {
        val readable = dao.activityExists(row.activityId) > 0 && runCatchingCancellable { TrackCodec.decode(row.json) }.isSuccess
        if (readable) count(dao.insertTrack(row)) { counts.tracks++ } else counts.skipped++
    }

    fun template(line: TemplateLine) = count(dao.insertTemplate(line.toRow())) { counts.templates++ }

    fun exportRecord(line: ExportLine) {
        if (decodeBackupItem(ExportRecord.serializer(), line.json) == null) {
            counts.skipped++
        } else {
            count(dao.insertExport(line.toRow())) { counts.exportRecords++ }
        }
    }

    fun preference(line: SettingLine) {
        when (line.key) {
            in BackupContent.retiredPreferenceKeys -> Unit
            !in BackupContent.preferenceKeys -> counts.skipped++
            BackupContent.PRIVACY_ZONES -> mergePrivacyZones(line.value)
            BackupContent.CONFIRMED_WEIGHINGS -> mergeConfirmedWeighings(line.value)
            BackupContent.ZONE_MODE, BackupContent.FIXED_ZONE -> zoneChoice[line.key] = line.value
            else -> count(dao.insertSetting(line.toRow())) { counts.preferences++ }
        }
    }

    /**
     * Zóny soukromí se sjednocují: obnova žádnou místní zónu neodebere a žádnou ze zálohy nevynechá. Totéž místo
     * (střed a poloměr) je jedna zóna, i když se liší tajným posunem: platí místní posun, a jen zóna, která ještě
     * žádný nemá, převezme posun ze zálohy. Posun téhož místa se tak mezi telefony nemění; z tras oříznutých dvěma
     * různými posuny by šel střed zóny odhadnout přesněji.
     */
    private fun mergePrivacyZones(backupValue: String) {
        val serializer = ListSerializer(PrivacyZone.serializer())
        val fromBackup = decodeBackupItem(serializer, backupValue)
        if (fromBackup == null) {
            counts.skipped++
            return
        }
        val local = db.settings().get(BackupContent.PRIVACY_ZONES)?.let { decodeBackupItem(serializer, it) }.orEmpty()
        val cloakedInBackup = fromBackup.filter { it.isCloaked }.associateBy { it.place }
        val localPlaces = local.mapTo(HashSet()) { it.place }
        val merged = local.map { zone -> if (zone.isCloaked) zone else cloakedInBackup[zone.place] ?: zone } +
            fromBackup.filter { it.place !in localPlaces }
        if (merged != local) {
            db.settings().put(SettingRow(BackupContent.PRIVACY_ZONES, json.encodeToString(serializer, merged)))
            counts.preferences++
        } else {
            counts.alreadyPresent++
        }
    }

    /** Totéž místo zadané uživatelem, bez ohledu na tajný posun. */
    private val PrivacyZone.place: List<Double> get() = listOf(lat, lon, radiusM)

    /**
     * Rozhodnutí „Moje“ nad váženími se sjednocují stejně jako vyloučení: místní zůstávají (jako novější na konci
     * seznamu) a ze zálohy přibudou ta, která v telefonu chybí. Vážení mezitím v telefonu označené jako cizí zůstává
     * vyřazené, protože vyloučení má před potvrzením přednost.
     */
    private fun mergeConfirmedWeighings(backupValue: String) {
        val local = Settings.decodeConfirmedWeighings(db.settings().get(BackupContent.CONFIRMED_WEIGHINGS))
        val known = local.toHashSet()
        val missing = Settings.decodeConfirmedWeighings(backupValue).filter { known.add(it) }
        if (missing.isNotEmpty()) {
            db.settings().put(SettingRow(BackupContent.CONFIRMED_WEIGHINGS, Settings.encodeConfirmedWeighings(missing + local)))
            counts.preferences++
        } else {
            counts.alreadyPresent++
        }
    }

    private val zoneChoice = HashMap<String, String>()

    /**
     * Pevné časové pásmo ze zálohy platí jen jako celek (režim i pásmo) a jen v telefonu, kde si uživatel režim pásma
     * ještě nezvolil; jinak by obnova proti jeho volbě změnila, do kterých dní se měření dělí.
     */
    fun finishZoneChoice() {
        if (zoneChoice.isEmpty()) return
        val isFixed = zoneChoice[BackupContent.ZONE_MODE] == ZoneMode.FIXED.name
        val zone = zoneChoice[BackupContent.FIXED_ZONE]?.takeIf { isFixed && ZoneModes.isValid(it) }
        when {
            zone == null -> counts.skipped++
            db.settings().get(BackupContent.ZONE_MODE) != null -> counts.alreadyPresent++
            else -> {
                db.settings().put(SettingRow(BackupContent.FIXED_ZONE, zone))
                db.settings().put(SettingRow(BackupContent.ZONE_MODE, ZoneMode.FIXED.name))
                counts.preferences++
            }
        }
    }

    private inline fun count(rowId: Long, inserted: () -> Unit) {
        if (rowId != NOT_INSERTED) inserted() else counts.alreadyPresent++
    }

    private companion object {
        const val NOT_INSERTED = -1L
    }
}

/** Položky zálohy verze 1: celé tabulky jako pole JSON, trasy nekomprimovaně po souborech. */
internal class LegacyEntries(private val rows: RowRestorer, private val plans: PlanRestorer, private val counts: RestoreCounts) {
    private val json = BackupContent.json

    private fun elements(data: InputStream): List<JsonElement> = runCatchingCancellable {
        json.parseToJsonElement(data.readBytes().toString(Charsets.UTF_8)).jsonArray.toList()
    }.getOrElse { throw BackupException(tr("Archiv je poškozený (nečitelná položka starší zálohy)", "The archive is damaged (unreadable item of an older backup)"), it) }

    private fun <T> items(data: InputStream, serializer: DeserializationStrategy<T>): List<T> = elements(data).mapNotNull { element ->
        try {
            json.decodeFromJsonElement(serializer, element)
        } catch (e: IllegalArgumentException) {
            app.pulse4.domain.PLog.w("BackupRestorer") { "Skipping unreadable legacy backup item: ${e.javaClass.simpleName}" }
            counts.skipped++
            null
        }
    }

    fun observations(data: InputStream) =
        items(data, LegacyObservation.serializer()).chunked(LEGACY_BATCH).forEach { chunk -> rows.observations(chunk.map { it.toLine() }) }

    fun activities(data: InputStream) {
        for (text in items(data, String.serializer())) {
            val parsed = decodeBackupItem(Activity.serializer(), text)
            if (parsed == null) counts.skipped++ else rows.activity(parsed.toRow(text))
        }
    }

    fun plans(data: InputStream) {
        val revisions = items(data, String.serializer()).mapNotNull { text ->
            val parsed = decodeBackupItem(PlanRevision.serializer(), text)
            if (parsed == null) counts.skipped++
            parsed?.let { PlanRevisionLine(it.planId, it.revision, text) }
        }
        revisions.sortedWith(compareBy({ it.planId }, { it.revision })).forEach(plans::revision)
    }

    fun track(name: String, data: InputStream) {
        val activityId = name.removePrefix(BackupContent.V1_TRACK_PREFIX).removeSuffix(BackupContent.V1_TRACK_SUFFIX)
        rows.track(TrackRow(activityId, TrackCodec.encode(data.readBytes().toString(Charsets.UTF_8))))
    }

    private companion object {
        const val LEGACY_BATCH = 400
    }
}

/**
 * Obnova tréninkových plánů. Revize přicházejí seřazené podle plánu a čísla; chybějící se doplní, a když se místní
 * plán od zálohy rozešel, přidá se do něj jedna revize s tím, co v záloze přibylo ([PlanMerge]). Nakonec se vlastní
 * plán ze zálohy stane plánem, který aplikace otevírá, a převede se na současnou identitu ([PlanOwnership]), aby šel
 * po obnově na novém telefonu vidět i upravovat (H2-05).
 */
internal class PlanRestorer(private val db: AppDatabase, private val nowMs: Long, private val onSkipped: () -> Unit) {
    private val dao = db.backup()
    private val json = BackupContent.json
    private val restoredPlanIds = LinkedHashSet<String>()
    private var branch: Branch? = null

    var inserted = 0
        private set
    var alreadyPresent = 0
        private set

    private class Branch(val planId: String) {
        var lastRevision = Long.MIN_VALUE
        var ancestor: PlanRevision? = null
        var backupHead: PlanRevision? = null
        var diverged = false
        var broken = false

        fun accepts(revision: Long) = !broken && revision > lastRevision
    }

    fun revision(line: PlanRevisionLine) {
        val current = branchFor(line.planId)
        val parsed = decode(line.json)?.takeIf { it.planId == line.planId && it.revision == line.revision }
        if (current == null || parsed == null || !current.accepts(line.revision)) {
            // Nečitelná revize ukončí řetěz plánu: plán skončí poslední čitelnou revizí a zůstane použitelný.
            if (current != null && parsed == null) current.broken = true
            onSkipped()
            return
        }
        current.lastRevision = line.revision
        current.backupHead = parsed
        if (!current.diverged) place(current, line, parsed)
    }

    private fun place(current: Branch, line: PlanRevisionLine, parsed: PlanRevision) {
        val local = dao.planRevision(line.planId, line.revision)
        when {
            local == null -> {
                dao.insertPlanRevision(line.toRow())
                inserted++
                current.ancestor = parsed
            }
            local.json == line.json || decode(local.json)?.let { PlanMerge.sameRevision(it, parsed) } == true -> {
                alreadyPresent++
                current.ancestor = parsed
            }
            else -> current.diverged = true
        }
    }

    private fun branchFor(planId: String): Branch? {
        val current = branch
        return when {
            current != null && current.planId == planId -> current
            // Plán, který se v archivu objeví podruhé mimo pořadí, už nejde bezpečně navázat.
            planId in restoredPlanIds -> null
            else -> {
                current?.let(::close)
                restoredPlanIds += planId
                Branch(planId).also { branch = it }
            }
        }
    }

    private fun close(done: Branch) {
        val backupHead = done.backupHead
        val localHead = if (done.diverged && backupHead != null) head(done.planId) else null
        if (localHead != null && backupHead != null) PlanMerge.merge(localHead, backupHead, done.ancestor, nowMs)?.let(::save)
    }

    /** Vrací `true`, když se vlastní plán převedl na [selfId]. Bez známé identity převzetí počká na obrazovku Tréninky. */
    fun finish(owner: BackupManifest.Owner?, selfId: String?): Boolean {
        branch?.let(::close)
        branch = null
        val backupOwn = owner?.ownPlanId?.takeIf { it in restoredPlanIds } ?: latestRestoredPlan()
        val own = backupOwn?.let(::settle)
        return own != null && selfId != null && PlanOwnership.adopt(RoomPlanStore(db), own, selfId, nowMs) != null
    }

    /** Záloha verze 1 neříká, který plán je vlastní: tabulka nese jen plány vlastníka, bere se naposledy měněný. */
    private fun latestRestoredPlan(): String? = restoredPlanIds.mapNotNull(::head).maxByOrNull { it.createdAtMs }?.planId

    /**
     * Určí plán, který aplikace po obnově otevírá. Když v telefonu žádný vlastní plán s revizemi není, stane se jím
     * plán ze zálohy; jinak se jednotky ze zálohy přenesou do místního plánu a ten zůstane.
     */
    private fun settle(backupOwn: String): String {
        val localOwn = db.settings().get(Settings.KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }
        val localHead = localOwn?.takeIf { it != backupOwn }?.let(::head)
        if (localHead == null) {
            if (localOwn != backupOwn) db.settings().put(SettingRow(Settings.KEY_OWN_PLAN_ID, backupOwn))
            return backupOwn
        }
        importInto(localHead, backupOwn)
        return localHead.planId
    }

    private fun importInto(localHead: PlanRevision, backupOwn: String) {
        val backupHead = head(backupOwn) ?: return
        val markerKey = BackupContent.importedPlanKey(backupOwn)
        val imported = db.settings().get(markerKey)?.toLongOrNull()
        if (imported != null && imported >= backupHead.revision) return
        // Co už jednou přenesené bylo a uživatel to mezitím smazal, se podle předchozí přenesené revize nevrátí.
        val ancestor = imported?.let { dao.planRevision(backupOwn, it) }?.let { decode(it.json) }
        PlanMerge.merge(localHead, backupHead, ancestor, nowMs)?.let(::save)
        db.settings().put(SettingRow(markerKey, backupHead.revision.toString()))
        for (row in db.plans().exports(backupOwn)) {
            val record = runCatchingCancellable { json.decodeFromString(ExportRecord.serializer(), row.json) }.getOrNull() ?: continue
            val moved = json.encodeToString(ExportRecord.serializer(), record.copy(planId = localHead.planId))
            dao.moveExport(row.exportId, localHead.planId, moved)
        }
    }

    private fun head(planId: String): PlanRevision? = db.plans().head(planId)?.let { decode(it.json) }

    private fun decode(text: String): PlanRevision? =
        runCatchingCancellable { json.decodeFromString(PlanRevision.serializer(), text) }.getOrNull()

    private fun save(revision: PlanRevision) {
        val row = PlanRevisionLine(revision.planId, revision.revision, json.encodeToString(PlanRevision.serializer(), revision)).toRow()
        if (dao.insertPlanRevision(row) != -1L) inserted++
    }
}

/**
 * Vlastní tréninkový plán tohoto zařízení: určí jeho ID a zajistí, že patří současné identitě. Plán obnovený ze
 * zálohy dřív, než byla identita známá, nebo plán po založení nové identity by jinak zůstal jen ke čtení (H2-05).
 */
internal object OwnPlan {
    fun open(db: AppDatabase, settings: Settings, selfId: String, legacyId: String?, nowMs: Long): String {
        val planId = settings.ownPlanId(selfId, legacyId)
        PlanOwnership.adopt(RoomPlanStore(db), planId, selfId, nowMs)
        return planId
    }
}
