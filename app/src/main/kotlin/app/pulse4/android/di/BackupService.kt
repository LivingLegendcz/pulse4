package app.pulse4.android.di

import app.pulse4.android.BuildConfig
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.Settings
import app.pulse4.android.security.SecretStore
import app.pulse4.backup.ArchiveWriter
import app.pulse4.backup.BackupArchive
import app.pulse4.backup.BackupCodec
import app.pulse4.backup.WrittenArchive
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.tr
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.Callable
import kotlinx.serialization.SerializationStrategy

/**
 * Záloha = všechno, co uživatel v aplikaci vidí jako svoje: měření včetně původu a smazaných/vyloučených záznamů,
 * aktivity s trasami, tréninkové plány, šablony, stav exportů a vybraná nastavení (zóny soukromí, jednotky, filtry).
 * Tokeny, osobní API klíč a vývojářská tajemství se NIKDY nepřenášejí. Soukromá Reticulum identita, věk, souhlasy,
 * rodinné vazby, kontakty, sdílení a kruhy jen tehdy, když uživatel výslovně zvolí přesun identity (review G-01,
 * [IdentityBackupContent]); jinak obnova na novém telefonu znamená novou identitu a sdílení se potvrzuje znovu.
 *
 * Zápis i čtení jsou proudové ([BackupArchive]): velikost zálohy neomezuje paměť telefonu. Obnova běží v jedné
 * transakci a místní data nikdy nepřepisuje ([BackupRestorer]). Volat mimo hlavní vlákno.
 */
class BackupService internal constructor(
    private val dbProvider: () -> AppDatabase,
    private val selfId: () -> String? = { null },
    private val settings: () -> Settings? = { null },
    private val iterations: Int = BackupCodec.DEFAULT_ITERATIONS,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val onRestored: () -> Unit = {},
    /** Review G-01: the identity a backup can carry to a new phone, and where a taken-over seed waits. */
    private val identitySecrets: () -> IdentitySecrets? = { null },
) {
    internal constructor(db: AppDatabase) : this({ db })

    constructor(sl: ServiceLocator) : this(
        dbProvider = { sl.db },
        selfId = { ownIdentity(sl) },
        settings = { sl.settings },
        onRestored = {
            // Úklid dříve vymyšlených hodnot aktivit musí po obnově starší zálohy proběhnout znovu.
            if (sl.settings.getRaw(ServiceMigrations.KEY_FABRICATED_CLEANUP_V2) == null) {
                ServiceMigrations.scheduleFabricatedActivityCleanup(sl.context)
            }
            // Review G-01: převzatá identita platí až od dalšího spuštění; do té doby most stojí mimo síť.
            if (IdentityTransfer.suspended(sl.settings::getRaw)) runCatchingCancellable { sl.bridge.stop() }
        },
        identitySecrets = { sl.identitySecrets },
    )

    /**
     * Zapíše zálohu do [file], vynutí zápis na disk a celý soubor zpětně přečte a ověří. Vrací otisk souboru.
     * [identity] přidá část s identitou pro nový telefon (review G-01); o předání identity rozhoduje [BackupController].
     */
    fun exportTo(file: File, passphrase: CharArray, identity: IdentityExport = IdentityExport.NONE): WrittenArchive =
        BackupArchive.writeFile(file, passphrase, iterations) { exporter(identity).write(it) }

    /** Zapíše zálohu proudově do [out] (proud nezavírá). */
    fun export(out: OutputStream, passphrase: CharArray, identity: IdentityExport = IdentityExport.NONE): Int =
        BackupArchive.write(out, passphrase, iterations) { exporter(identity).write(it) }

    /** Záloha v paměti; jen pro malá data a testy, aplikace zapisuje do souboru přes [exportTo]. */
    internal fun export(passphrase: CharArray, identity: IdentityExport = IdentityExport.NONE): ByteArray =
        ByteArrayOutputStream().also { export(it, passphrase, identity) }.toByteArray()

    /**
     * Ověří heslo a celistvost celého archivu a vrátí, co obsahuje, aniž by sáhl do databáze. Vyvolá
     * `BackupException` při špatném hesle, poškození nebo archivu z novější verze aplikace.
     */
    fun inspect(input: InputStream, passphrase: CharArray): BackupInfo {
        var manifest: BackupManifest? = null
        var identity: IdentityBundle? = null
        val archive = BackupArchive.read(input, passphrase) { name, data ->
            if (name == BackupContent.MANIFEST) manifest = ManifestReader.read(data)
            if (name == IdentityBackupContent.BUNDLE) {
                identity = decodeBackupItem(IdentityBundle.serializer(), data.readBytes().toString(Charsets.UTF_8))
            }
        }
        return backupInfo(archive, manifest, identity)
    }


    /**
     * Obnoví zálohu verze 1 i 2 z proudu. Celá obnova je jedna transakce: při špatném hesle, poškozeném archivu nebo
     * chybě databáze se nezapíše nic. [takeover] převezme i identitu, kterou záloha nese (review G-01); když to nejde,
     * vyhodí [IdentityTakeoverRefused] a nezapíše se nic.
     */
    fun restore(input: InputStream, passphrase: CharArray, takeover: IdentityTakeover = IdentityTakeover.NONE): RestoreSummary =
        inTransaction(takeover) { restorer ->
            restorer.finish(BackupArchive.read(input, passphrase, restorer::entry).version)
        }

    /**
     * Šestý bezpečnostní audit, nález 15: co by [restore] téhož archivu udělala teď, bez jediného zápisu. Obnova
     * proběhne celá uvnitř transakce, která se pak zahodí, takže počty jsou přesné (ne odhad z manifestu) a platí i
     * pro zálohu verze 1. S [takeover] ověří i to, jestli telefon identitu ze zálohy převzít smí; klíč identity se
     * přitom nikam neukládá. Vyhazuje totéž co [restore].
     */
    fun preview(input: InputStream, passphrase: CharArray, takeover: Boolean = false): RestorePlan {
        val db = dbProvider()
        settings()?.flushPendingWrites()
        var manifest: BackupManifest? = null
        var bundle: IdentityBundle? = null
        var plan: RestorePlan? = null
        try {
            db.runInTransaction {
                val failed = if (takeover) IdentityTransfer.failedTakeover { key -> db.settings().get(key) } else null
                if (takeover && failed == null) refuseUnlessOk(IdentityTransfer.takeoverCheck(db) { key -> db.settings().get(key) })
                val restorer = BackupRestorer(db, selfId(), nowMs(), takeover)
                val archive = BackupArchive.read(input, passphrase) { name, data ->
                    // The two small entries are read once for the preview and handed on as they were.
                    val small = name == BackupContent.MANIFEST || name == IdentityBackupContent.BUNDLE
                    val bytes = if (small) readSmallEntry(data) else null
                    if (name == BackupContent.MANIFEST) manifest = ManifestReader.read(ByteArrayInputStream(checkNotNull(bytes)))
                    if (name == IdentityBackupContent.BUNDLE) {
                        bundle = decodeBackupItem(IdentityBundle.serializer(), checkNotNull(bytes).toString(Charsets.UTF_8))
                    }
                    restorer.entry(name, bytes?.let(::ByteArrayInputStream) ?: data)
                }
                val changes = restorer.finish(archive.version)
                val verdict = if (takeover) previewVerdict(restorer, failed) else null
                plan = RestorePlan(backupInfo(archive, manifest, bundle), changes, verdict)
                throw PreviewOnly()
            }
        } catch (_: PreviewOnly) {
            // The whole point: everything the restore wrote is rolled back.
        }
        settings()?.reloadFromDb()
        return checkNotNull(plan)
    }

    private class PreviewOnly : RuntimeException()

    /**
     * Audit 2026-12-22 (9, finding 9): the manifest and the identity bundle are small. An entry that unpacks to more
     * than [MAX_SMALL_ENTRY_BYTES] is refused before it is held in memory as a whole.
     */
    private fun readSmallEntry(data: InputStream): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(BUFFER_BYTES)
        while (true) {
            val n = data.read(buf)
            if (n < 0) break
            if (out.size() + n > MAX_SMALL_ENTRY_BYTES) throw app.pulse4.backup.BackupException(tr(
                "Archiv je poškozený (příliš velká položka)",
                "The archive is damaged (an item is too large)",
            ))
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    /** The verdict a takeover of this archive would get before the user confirmed anything; the key copy is wiped. */
    private fun previewVerdict(restorer: BackupRestorer, failed: String?): TakeoverCheck {
        val (bundle, seed) = restorer.identity.takenOver()
        seed.fill(0)
        val verdict = takeoverVerdict(bundle, failed, IdentityTakeover.MOVED)
        if (verdict != TakeoverCheck.OK && verdict != TakeoverCheck.OLD_PHONE_NOT_CONFIRMED) throw IdentityTakeoverRefused(verdict)
        return verdict
    }

    /** Rozbalí celý archiv do paměti; jen pro malá data a testy. */
    internal fun open(blob: ByteArray, passphrase: CharArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        BackupArchive.read(ByteArrayInputStream(blob), passphrase) { name, data -> out[name] = data.readBytes() }
        return out
    }

    /** Obnoví už rozbalené položky (viz [open]); manifest se zpracuje první bez ohledu na pořadí v mapě. */
    internal fun restore(
        entries: Map<String, ByteArray>,
        takeover: IdentityTakeover = IdentityTakeover.NONE,
    ): RestoreSummary = inTransaction(takeover) { restorer ->
        val manifest = entries[BackupContent.MANIFEST]
        manifest?.let { restorer.entry(BackupContent.MANIFEST, ByteArrayInputStream(it)) }
        for ((name, data) in entries) if (name != BackupContent.MANIFEST) restorer.entry(name, ByteArrayInputStream(data))
        val isStreamed = manifest != null && ManifestReader.read(ByteArrayInputStream(manifest)).format >= BackupArchive.VERSION
        restorer.finish(if (isStreamed) BackupArchive.VERSION else BackupCodec.VERSION)
    }

    private fun inTransaction(
        takeover: IdentityTakeover = IdentityTakeover.NONE,
        block: (BackupRestorer) -> RestoreSummary,
    ): RestoreSummary {
        val db = dbProvider()
        // Odložené zápisy nastavení z UI musí být v databázi dřív, než je obnova začne číst.
        settings()?.flushPendingWrites()
        val takeOver = takeover != IdentityTakeover.NONE
        val secrets = if (takeOver) identitySecrets() ?: error(tr(
            "Identitu tu nejde převzít: chybí úložiště klíče",
            "The identity cannot be taken over here: the key store is missing",
        )) else null
        val summary = db.runInTransaction(
            Callable {
                // A takeover that failed at the start (its kept key was lost) may run again from a backup of the same
                // identity: the phone holds only that identity's data, which the restore merges again.
                val failed = if (takeOver) IdentityTransfer.failedTakeover { key -> db.settings().get(key) } else null
                if (takeOver && failed == null) refuseUnlessOk(IdentityTransfer.takeoverCheck(db) { key -> db.settings().get(key) })
                val restorer = BackupRestorer(db, selfId(), nowMs(), takeOver)
                val restored = block(restorer)
                if (secrets == null) return@Callable restored
                // Review G-01: the seed waits aside; the identity switches at the next start of the app.
                val (bundle, seed) = restorer.identity.takenOver()
                refuseUnlessOk(takeoverVerdict(bundle, failed, takeover))
                IdentityTransfer.stageTakeover(db, secrets, bundle, seed, nowMs())
                restored.copy(identityTakenOver = bundle.identityId)
            },
        )
        settings()?.reloadFromDb()
        onRestored()
        return summary
    }

    private fun exporter(identity: IdentityExport = IdentityExport.NONE): BackupExporter {
        val seed = if (identity != IdentityExport.NONE) {
            requireNotNull(identitySecrets()?.seed()) { tr("Telefon nemá identitu, kterou by mohl přenést", "The phone has no identity it could transfer") }
        } else {
            null
        }
        return BackupExporter(dbProvider(), selfId(), nowMs(), seed, handedOver = identity == IdentityExport.MOVE)
    }

    private companion object {
        const val MAX_SMALL_ENTRY_BYTES = 8 * 1024 * 1024
        const val BUFFER_BYTES = 64 * 1024

        /** Vlastní adresa bez spouštění sítě: z běžícího mostu, jinak odvozená z uloženého klíče (pokud existuje). */
        fun ownIdentity(sl: ServiceLocator): String? = sl.bridge.info?.deliveryHash ?: runCatchingCancellable {
            if (sl.secrets.has(SecretStore.RETICULUM_IDENTITY)) ServiceMigrations.deriveSelfIdentityFromSecrets(sl.secrets)?.second else null
        }.getOrNull()
    }
}

/** What the archive says about itself, from the parts read without writing anything. */
private fun backupInfo(archive: app.pulse4.backup.ArchiveSummary, manifest: BackupManifest?, identity: IdentityBundle?): BackupInfo {
    val summary = identity?.let {
        IdentitySummary(
            it.identityId, it.displayName, it.createdAtMs, it.counts[IdentityBackupWriter.COUNT_CONTACTS] ?: 0,
            it.counts[IdentityBackupWriter.COUNT_FAMILY_LINKS] ?: 0, it.handedOver,
        )
    }
    return BackupInfo(
        archive.version, archive.entries, manifest?.createdAtMs?.takeIf { it > 0 }, manifest?.appVersion, manifest?.counts.orEmpty(), summary,
    )
}

/**
 * May the identity of [bundle] land here? After a failed takeover only the same identity; a backup the old phone
 * kept using only when the user confirmed that phone is gone.
 */
private fun takeoverVerdict(bundle: IdentityBundle, failed: String?, takeover: IdentityTakeover): TakeoverCheck = when {
    failed != null && failed != bundle.identityId -> TakeoverCheck.NOT_CLEAN
    !bundle.handedOver && takeover != IdentityTakeover.OLD_PHONE_GONE -> TakeoverCheck.OLD_PHONE_NOT_CONFIRMED
    else -> TakeoverCheck.OK
}

private fun refuseUnlessOk(check: TakeoverCheck) {
    if (check != TakeoverCheck.OK) throw IdentityTakeoverRefused(check)
}

/** Čtení a kontrola manifestu: cizí archiv a archiv, který potřebuje novější aplikaci, se odmítnou dřív, než se cokoli zapíše. */
internal object ManifestReader {
    fun read(data: InputStream): BackupManifest {
        val manifest = decodeBackupItem(BackupManifest.serializer(), data.readBytes().toString(Charsets.UTF_8))
        val problem = when {
            manifest == null -> tr("Archiv je poškozený (nečitelný manifest)", "The archive is damaged (unreadable manifest)")
            manifest.app != BackupContent.APP -> tr("Nejde o zálohu Pulse4", "This is not a Pulse4 backup")
            manifest.minReaderSchema > BackupContent.SCHEMA -> tr(
                "Záloha je z novější verze aplikace. Aktualizujte Pulse4 a obnovu zopakujte.",
                "The backup is from a newer version of the app. Update Pulse4 and restore again.",
            )
            else -> null
        }
        if (manifest == null || problem != null) throw app.pulse4.backup.BackupException(problem.orEmpty())
        return manifest
    }
}

/** Zápis obsahu zálohy: manifest a pak tabulky po stránkách, takže v paměti je vždy jen jedna stránka řádků. */
internal class BackupExporter(
    private val db: AppDatabase,
    private val selfId: String?,
    private val nowMs: Long,
    /** Review G-01: with a seed the archive also carries the identity part ([IdentityBackupWriter]). */
    private val identitySeed: ByteArray? = null,
    /** The identity part says the phone stopped using the identity ([IdentityExport.MOVE]). */
    private val handedOver: Boolean = false,
) {
    private val dao = db.backup()
    private val json = BackupContent.json

    fun write(archive: ArchiveWriter) {
        archive.entry(BackupContent.MANIFEST, json.encodeToString(BackupManifest.serializer(), manifest()).toByteArray(Charsets.UTF_8))
        archive.entry(BackupContent.OBSERVATIONS) { out ->
            pages(ROWS, { dao.observationsAfter(it, ROWS) }, { it.id }) { out.line(ObservationLine.serializer(), it.toLine()) }
        }
        archive.entry(BackupContent.EXCLUSIONS) { out ->
            pages(ROWS, { dao.exclusionsAfter(it, ROWS) }, { it.observationId }) { out.line(ExclusionLine.serializer(), it.toLine()) }
        }
        archive.entry(BackupContent.ACTIVITIES) { out ->
            pages(LARGE_ROWS, { dao.activitiesAfter(it, LARGE_ROWS) }, { it.id }) { out.line(ActivityLine.serializer(), it.toLine()) }
        }
        archive.entry(BackupContent.TRACKS) { out ->
            pages(ROWS, { dao.trackIdsAfter(it, ROWS) }, { it }) { id ->
                // Trasa se čte po jedné a v uloženém (komprimovaném) tvaru.
                db.activities().trackStored(id)?.let { out.line(TrackLine.serializer(), TrackLine(it.activityId, it.json)) }
            }
        }
        archive.entry(BackupContent.ACTIVITY_EDITS) { out ->
            pages(ROWS, { db.activityEdits().idsAfter(it, ROWS) }, { it }) { id ->
                db.activityEdits().get(id)?.let { out.line(ActivityEditLine.serializer(), it.toLine()) }
            }
        }
        archive.entry(BackupContent.PLANS, ::writePlans)
        archive.entry(BackupContent.TEMPLATES) { out ->
            pages(ROWS, { dao.templatesAfter(it, ROWS) }, { it.id }) { out.line(TemplateLine.serializer(), it.toLine()) }
        }
        archive.entry(BackupContent.EXPORTS) { out ->
            pages(ROWS, { dao.exportsAfter(it, ROWS) }, { it.exportId }) { out.line(ExportLine.serializer(), it.toLine()) }
        }
        archive.entry(BackupContent.PREFERENCES) { out ->
            BackupContent.exportable(dao.settings(BackupContent.preferenceKeys)).forEach { out.line(SettingLine.serializer(), it.toLine()) }
        }
        // Review G-01: one snapshot, so that what was received is in the backup together with its receipt.
        identitySeed?.let { seed -> db.runInTransaction { IdentityBackupWriter(db, seed, nowMs, handedOver).write(archive) } }
    }

    private fun manifest(): BackupManifest {
        val flags = dao.settings(ContentMigration.entries.map { it.flag }).associate { it.key to it.value }
        return BackupManifest(
            format = BackupArchive.VERSION,
            schema = BackupContent.SCHEMA,
            minReaderSchema = BackupContent.SCHEMA,
            createdAtMs = nowMs,
            appVersion = BuildConfig.VERSION_NAME,
            owner = BackupManifest.Owner(selfId, db.settings().get(Settings.KEY_OWN_PLAN_ID)?.takeIf { it.isNotBlank() }),
            dataMigrations = ContentMigration.entries.filter { it.isDone(flags[it.flag]) }.map { it.flag },
            counts = mapOf("observations" to dao.observationCount(), "activities" to dao.activityCount()),
        )
    }

    /** Revize plánu jsou úplné snímky a bývají velké, proto po několika; klíč stránky je (plán, revize). */
    private fun writePlans(out: OutputStream) {
        var planId = ""
        var revision = Long.MIN_VALUE
        do {
            val page = dao.planRevisionsAfter(planId, revision, LARGE_ROWS)
            page.forEach { out.line(PlanRevisionLine.serializer(), it.toLine()) }
            page.lastOrNull()?.let {
                planId = it.planId
                revision = it.revision
            }
        } while (page.size == LARGE_ROWS)
    }

    private inline fun <T> pages(size: Int, fetch: (after: String) -> List<T>, key: (T) -> String, each: (T) -> Unit) {
        var after = ""
        do {
            val page = fetch(after)
            page.forEach(each)
            page.lastOrNull()?.let { after = key(it) }
        } while (page.size == size)
    }

    private fun <T> OutputStream.line(serializer: SerializationStrategy<T>, value: T) {
        write(json.encodeToString(serializer, value).toByteArray(Charsets.UTF_8))
        write('\n'.code)
    }

    private companion object {
        const val ROWS = 500
        const val LARGE_ROWS = 20
    }
}

/** Review G-01: the phone may not take over the identity of the backup ([check] `null`: the backup carries none). */
internal class IdentityTakeoverRefused(val check: TakeoverCheck?) : IllegalStateException(check?.name ?: "NO_IDENTITY")
