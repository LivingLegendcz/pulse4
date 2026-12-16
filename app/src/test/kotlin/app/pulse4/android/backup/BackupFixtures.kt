package app.pulse4.android.backup

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.toRow
import app.pulse4.android.di.BackupService
import app.pulse4.backup.BackupArchive
import app.pulse4.backup.BackupCodec
import app.pulse4.domain.Activity
import app.pulse4.domain.Provider
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sync.Wire
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** Společné pomůcky testů zálohy: rychlé odvození klíče, řádky měření, aktivity a archivy psané ručně. */
internal object BackupFixtures {
    val pass = "correct horse battery".toCharArray()
    const val NOW = 1_765_000_000_000L

    /** Jen pro rychlost testů; aplikace používá výchozí počet iterací. */
    const val FAST_ITERATIONS = 10_000
    const val OLD_IDENTITY = "a1b2c3d4e5f60718293a4b5c6d7e8f90"
    const val NEW_IDENTITY = "ffeeddccbbaa99887766554433221100"
    val trackSerializer = ListSerializer(TrackPoint.serializer())

    fun service(db: AppDatabase, selfId: String? = null, nowMs: Long = NOW) =
        BackupService(dbProvider = { db }, selfId = { selfId }, iterations = FAST_ITERATIONS, nowMs = { nowMs })

    fun BackupService.restoreBlob(blob: ByteArray, passphrase: CharArray = pass) = restore(ByteArrayInputStream(blob), passphrase)

    fun obs(
        id: String,
        type: String,
        value: Double,
        provider: String = "WITHINGS_API",
        origin: String? = null,
        deleted: Boolean = false,
    ) = ObservationRow(
        id = id, provider = provider, accountId = "12345", externalId = null, type = type,
        startUtcMs = NOW, endUtcMs = null, value = value, zoneId = "Europe/Prague", localDate = "2025-12-06",
        quality = "OK", sourceVersion = 1, deleted = deleted, origin = origin,
    )

    fun activity(id: String, startUtcMs: Long = NOW, sport: Sport = Sport.RUNNING) = Activity(
        id = id, provider = Provider.GARMIN_PERSONAL, accountId = "garmin-main", externalId = id.substringAfter('-'),
        sport = sport, startUtcMs = startUtcMs, zoneId = "Europe/Prague", totalTimeS = 3_600.0,
        movingTimeS = 3_550.0, distanceM = 11_800.0,
    )

    fun activityJson(a: Activity): String = Wire.json.encodeToString(Activity.serializer(), a)

    fun AppDatabase.putActivity(a: Activity) = activities().upsert(a.toRow(activityJson(a)))

    /** Archiv verze 2 s ručně zadanými položkami (pro podvržený nebo novější obsah). */
    fun archive(vararg entries: Pair<String, String>): ByteArray = ByteArrayOutputStream().also { out ->
        BackupArchive.write(out, pass, FAST_ITERATIONS) { w -> entries.forEach { (name, text) -> w.entry(name, text.toByteArray()) } }
    }.toByteArray()

    const val MANIFEST_V2 = """{"app":"pulse4","format":2,"schema":1,"minReaderSchema":1}"""

    /**
     * Záloha verze 1 přesně tak, jak ji psala aplikace před verzí 2: jen nesmazaná měření bez `origin`, aktivity
     * jako pole textů, trasy nekomprimovaně po souborech, plány, manifest jen s číslem formátu.
     */
    fun legacyArchive(db: AppDatabase): ByteArray {
        val entries = LinkedHashMap<String, ByteArray>()
        val observations = db.observations().forRange("0000-01-01", "9999-12-31")
        entries["observations.json"] = JsonArray(
            observations.map { o ->
                buildJsonObject {
                    put("id", o.id); put("provider", o.provider); put("accountId", o.accountId); o.externalId?.let { put("externalId", it) }
                    put("type", o.type); put("startUtcMs", o.startUtcMs); o.endUtcMs?.let { put("endUtcMs", it) }
                    put("value", o.value); put("zoneId", o.zoneId); o.localDate?.let { put("localDate", it) }
                    put("quality", o.quality); put("sourceVersion", o.sourceVersion); put("deleted", o.deleted)
                }
            },
        ).toString().toByteArray()
        val activities = db.activities().since(0)
        entries["activities.json"] = JsonArray(activities.map { JsonPrimitive(it.json) }).toString().toByteArray()
        activities.forEach { a -> db.activities().track(a.id)?.let { entries["tracks/${a.id}.json"] = it.json.toByteArray() } }
        entries["plans.json"] = Wire.json.encodeToString(ListSerializer(String.serializer()), db.plans().allRevisions().map { it.json }).toByteArray()
        entries["manifest.json"] = """{"app":"pulse4","format":1,"observations":${observations.size},"activities":${activities.size}}""".toByteArray()
        return BackupCodec.seal(entries, pass, FAST_ITERATIONS)
    }
}
