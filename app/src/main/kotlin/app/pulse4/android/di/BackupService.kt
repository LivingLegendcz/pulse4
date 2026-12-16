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
 * Tokeny, osobní API klíč, vývojářská tajemství a soukromá Reticulum identita se NIKDY nepřenášejí; věk, souhlasy,
 * rodinné vazby, kontakty, sdílení ani kruhy také ne (viz [BackupContent.excludedTables]). Obnova na novém telefonu
 * proto znamená novou identitu a sdílení se potvrzuje znovu.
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
        },
    )

    /** Zapíše zálohu do [file], vynutí zápis na disk a celý soubor zpětně přečte a ověří. Vrací otisk souboru. */
    fun exportTo(file: File, passphrase: CharArray): WrittenArchive =
        BackupArchive.writeFile(file, passphrase, iterations) { exporter().write(it) }

    /** Zapíše zálohu proudově do [out] (proud nezavírá). */
    fun export(out: OutputStream, passphrase: CharArray): Int =
        BackupArchive.write(out, passphrase, iterations) { exporter().write(it) }

    /** Záloha v paměti; jen pro malá data a testy, aplikace zapisuje do souboru přes [exportTo]. */
    internal fun export(passphrase: CharArray): ByteArray =
        ByteArrayOutputStream().also { export(it, passphrase) }.toByteArray()

    /**
     * Ověří heslo a celistvost celého archivu a vrátí, co obsahuje, aniž by sáhl do databáze. Vyvolá
     * `BackupException` při špatném hesle, poškození nebo archivu z novější verze aplikace.
     */
    fun inspect(input: InputStream, passphrase: CharArray): BackupInfo {
        var manifest: BackupManifest? = null
        val archive = BackupArchive.read(input, passphrase) { name, data ->
            if (name == BackupContent.MANIFEST) manifest = ManifestReader.read(data)
        }
        return BackupInfo(archive.version, archive.entries, manifest?.createdAtMs?.takeIf { it > 0 }, manifest?.appVersion, manifest?.counts.orEmpty())
    }

    /**
     * Obnoví zálohu verze 1 i 2 z proudu. Celá obnova je jedna transakce: při špatném hesle, poškozeném archivu nebo
     * chybě databáze se nezapíše nic.
     */
    fun restore(input: InputStream, passphrase: CharArray): RestoreSummary = inTransaction { restorer ->
        restorer.finish(BackupArchive.read(input, passphrase, restorer::entry).version)
    }

    /** Rozbalí celý archiv do paměti; jen pro malá data a testy. */
    internal fun open(blob: ByteArray, passphrase: CharArray): Map<String, ByteArray> {
        val out = LinkedHashMap<String, ByteArray>()
        BackupArchive.read(ByteArrayInputStream(blob), passphrase) { name, data -> out[name] = data.readBytes() }
        return out
    }

    /** Obnoví už rozbalené položky (viz [open]); manifest se zpracuje první bez ohledu na pořadí v mapě. */
    internal fun restore(entries: Map<String, ByteArray>): RestoreSummary = inTransaction { restorer ->
        val manifest = entries[BackupContent.MANIFEST]
        manifest?.let { restorer.entry(BackupContent.MANIFEST, ByteArrayInputStream(it)) }
        for ((name, data) in entries) if (name != BackupContent.MANIFEST) restorer.entry(name, ByteArrayInputStream(data))
        val isStreamed = manifest != null && ManifestReader.read(ByteArrayInputStream(manifest)).format >= BackupArchive.VERSION
        restorer.finish(if (isStreamed) BackupArchive.VERSION else BackupCodec.VERSION)
    }

    private fun inTransaction(block: (BackupRestorer) -> RestoreSummary): RestoreSummary {
        val db = dbProvider()
        // Odložené zápisy nastavení z UI musí být v databázi dřív, než je obnova začne číst.
        settings()?.flushPendingWrites()
        val summary = db.runInTransaction(Callable { block(BackupRestorer(db, selfId(), nowMs())) })
        settings()?.reloadFromDb()
        onRestored()
        return summary
    }

    private fun exporter() = BackupExporter(dbProvider(), selfId(), nowMs())

    private companion object {
        /** Vlastní adresa bez spouštění sítě: z běžícího mostu, jinak odvozená z uloženého klíče (pokud existuje). */
        fun ownIdentity(sl: ServiceLocator): String? = sl.bridge.info?.deliveryHash ?: runCatchingCancellable {
            if (sl.secrets.has(SecretStore.RETICULUM_IDENTITY)) ServiceMigrations.deriveSelfIdentityFromSecrets(sl.secrets)?.second else null
        }.getOrNull()
    }
}

/** Čtení a kontrola manifestu: cizí archiv a archiv, který potřebuje novější aplikaci, se odmítnou dřív, než se cokoli zapíše. */
internal object ManifestReader {
    fun read(data: InputStream): BackupManifest {
        val manifest = decodeBackupItem(BackupManifest.serializer(), data.readBytes().toString(Charsets.UTF_8))
        val problem = when {
            manifest == null -> "Archiv je poškozený (nečitelný manifest)"
            manifest.app != BackupContent.APP -> "Nejde o zálohu Pulse4"
            manifest.minReaderSchema > BackupContent.SCHEMA -> "Záloha je z novější verze aplikace. Aktualizujte Pulse4 a obnovu zopakujte."
            else -> null
        }
        if (manifest == null || problem != null) throw app.pulse4.backup.BackupException(problem.orEmpty())
        return manifest
    }
}

/** Zápis obsahu zálohy: manifest a pak tabulky po stránkách, takže v paměti je vždy jen jedna stránka řádků. */
internal class BackupExporter(private val db: AppDatabase, private val selfId: String?, private val nowMs: Long) {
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
