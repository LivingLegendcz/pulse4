package app.pulse4.android.di

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.room.Room
import app.pulse4.android.TestJdbcSqliteDriver
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.FamilyLinkRow
import app.pulse4.android.data.NetworkMode
import app.pulse4.android.data.RoomOutboxStore
import app.pulse4.android.data.RoomReceiverStore
import app.pulse4.android.security.SecretRecoveryState
import app.pulse4.android.security.SecretSealer
import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import app.pulse4.domain.Provider
import app.pulse4.domain.Quality
import app.pulse4.provider.HttpGateway
import app.pulse4.provider.HttpResponse
import app.pulse4.sharing.AgeProfile
import app.pulse4.sharing.FamilyLink
import app.pulse4.sharing.FamilyLinkStatus
import app.pulse4.sync.HandlerResult
import app.pulse4.sync.OutboxManager
import app.pulse4.sync.Wire
import app.pulse4.withings.WithingsUserProfile
import app.pulse4.withings.WithingsWebSession
import java.io.File
import java.nio.file.Files
import java.time.Instant
import java.time.ZoneId

/**
 * Testovací prostředí pro produkční [WithingsService]: skutečný import, skutečná Room databáze (JDBC SQLite)
 * a skriptované webové API Withings. Každý test si vytvoří vlastní instanci a na konci zavolá [close].
 */
internal class WithingsTestEnv(selfId: String = "aa11aa11aa11aa11aa11aa11aa11aa11") : AutoCloseable {
    private val tempDir: File = Files.createTempDirectory("pulse4-withings-test-").toFile()
    private val openDbs = mutableListOf<Pair<AppDatabase, File>>()

    val db: AppDatabase = newDb()
    val sl: ServiceLocator = ServiceLocator(testContext(tempDir), dbOverride = db, sealerOverride = PlainSealer).also {
        it.settings.networkMode = NetworkMode.MANUAL
    }
    val http = ScriptedWithingsHttp()
    val withings: WithingsService = WithingsService(sl.context, sl, http) { selfId }

    /** Uloží připojenou webovou relaci hlavního profilu [OWNER_UID] (bez proaktivního prodlužování). */
    fun saveSession(children: List<WithingsUserProfile> = emptyList()) {
        val s = WithingsWebSession(
            cookies = "session_key=abc",
            primaryUserId = OWNER_UID,
            primaryUserName = "Owner",
            lastExtendedMs = Long.MAX_VALUE / 2,
            allProfiles = listOf(WithingsUserProfile(id = OWNER_UID, firstName = "Owner", lastName = "", isPrimary = true)) + children,
        )
        sl.secrets.putString(WithingsService.WEB_SESSION_KEY, Wire.json.encodeToString(WithingsWebSession.serializer(), s))
    }

    fun insertVerifiedLink(parent: String, child: String) {
        val link = FamilyLink(
            id = "fl-$child", parentId = parent, childId = child, status = FamilyLinkStatus.VERIFIED,
            childAgeProfile = AgeProfile.MINOR, createdAtMs = 1_000L, verifiedAtMs = 2_000L, version = 2L,
        )
        db.familyLinks().upsert(
            FamilyLinkRow(link.id, parent, child, link.status.name, link.version, Wire.json.encodeToString(FamilyLink.serializer(), link)),
        )
    }

    /**
     * Rodič sestaví přeposlání produkčním kódem ([WithingsService.forwardChildObservations]) a produkční handler
     * dítěte ho zpracuje. [version] > 1 simuluje pozdější úpravu téhož měření u rodiče.
     */
    fun deliverPush(
        parent: String,
        child: String,
        observation: MetricObservation,
        nowMs: Long,
        version: Long = 1L,
    ): HandlerResult {
        val parentOutbox = OutboxManager(RoomOutboxStore(newDb()))
        val queued = WithingsService.forwardChildObservations(
            observations = listOf(observation), childRecipient = child, selfId = parent, outbox = parentOutbox,
            lastSent = { _, _ -> if (version > 1L) app.pulse4.sync.SentRecord(version - 1L, "older") else null },
            recordSent = { _, _, _, _ -> }, nowMs = nowMs,
        )
        check(queued == 1) { "push was not queued" }
        val msg = Wire.decode(parentOutbox.due(nowMs).single().wire)!!
        val handlers = buildFamilyAndWeightHandlers(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(sl.settings),
        )
        return handlers.getValue(WithingsService.FAMILY_WEIGHT_PUSH_KIND)
            .handle(msg.envelope, msg.payload, RoomReceiverStore(db), nowMs)
    }

    /** Rodič odvolá dříve přeposlané měření skupiny [grpId] (produkční kód odesílatele i příjemce). */
    fun deliverRetraction(
        parent: String,
        child: String,
        observationId: String,
        grpId: Long,
        sentVersion: Long,
        nowMs: Long,
    ): HandlerResult {
        val parentOutbox = OutboxManager(RoomOutboxStore(newDb()))
        val queued = WithingsService.retractChildObservations(
            deletedGroupIds = setOf(grpId),
            sent = listOf("own_weight/$observationId" to app.pulse4.sync.SentRecord(sentVersion, "hash")),
            childRecipient = child, selfId = parent, outbox = parentOutbox,
            recordSent = { _, _, _, _ -> }, nowMs = nowMs,
        )
        check(queued == 1) { "retraction was not queued" }
        val msg = Wire.decode(parentOutbox.due(nowMs).single().wire)!!
        val handlers = buildFamilyAndWeightHandlers(
            data = RoomPulseDataAccess(db),
            settings = RealShareSettingsAccess(sl.settings),
        )
        return handlers.getValue(WithingsService.FAMILY_WEIGHT_PUSH_KIND)
            .handle(msg.envelope, msg.payload, RoomReceiverStore(db), nowMs)
    }

    /** Měření z dětského profilu Withings u rodiče (to, co rodič dítěti přeposílá). */
    fun childObservation(
        kg: Double,
        atMs: Long,
        type: MetricType = MetricType.WEIGHT,
        grpId: Long = 77,
        measType: Int = 1,
    ): MetricObservation {
        val zone = ZoneId.of(sl.settings.zoneId)
        return MetricObservation(
            id = "WITHINGS_API|$CHILD_UID|id:$grpId:$measType", provider = Provider.WITHINGS_API, accountId = CHILD_UID.toString(),
            externalId = "$grpId:$measType", type = type, startUtcMs = atMs, endUtcMs = null, value = kg, zoneId = zone.id,
            localDate = Instant.ofEpochMilli(atMs).atZone(zone).toLocalDate().toString(), quality = Quality.OK,
        )
    }

    fun newDb(): AppDatabase {
        val dbFile = File.createTempFile("pulse4-withings-test-db-", ".db")
        dbFile.delete()
        val ctx = object : ContextWrapper(null) {
            override fun getApplicationContext() = this
            override fun getDatabasePath(name: String): File = File(name)
        }
        val created = Room.databaseBuilder(ctx, AppDatabase::class.java, dbFile.absolutePath)
            .setDriver(TestJdbcSqliteDriver())
            .allowMainThreadQueries()
            .build()
        openDbs += created to dbFile
        return created
    }

    override fun close() {
        SecretRecoveryState.clear()
        openDbs.forEach { (d, f) ->
            runCatching { d.close() }
            f.delete()
            File("${f.absolutePath}-wal").delete()
            File("${f.absolutePath}-shm").delete()
        }
        openDbs.clear()
        tempDir.deleteRecursively()
    }

    /** Skriptované `scalews.withings.com`: skupiny měření pro hlavní profil, volitelně pro dětský profil, a výpadky. */
    class ScriptedWithingsHttp : HttpGateway {
        @Volatile var groupsJson: String = ""
        @Volatile var childGroupsJson: String = ""
        @Volatile var offline: Boolean = false
        /** Server odpovídá na všechno limitem požadavků (status 601). */
        @Volatile var rateLimited: Boolean = false
        /** Akce (`getsummary`, `getactivity`, `getworkouts`, `list` …), na které server odpoví chybovou stránkou. */
        @Volatile var failingActions: Set<String> = emptySet()
        val requests = java.util.concurrent.CopyOnWriteArrayList<Map<String, String>>()

        override fun get(url: String, headers: Map<String, String>): HttpResponse = HttpResponse(404, emptyMap(), "")
        override fun postForm(url: String, form: Map<String, String>, headers: Map<String, String>): HttpResponse {
            if (offline) throw java.io.IOException("Unable to resolve host scalews.withings.com")
            requests += form
            if (rateLimited) return HttpResponse(200, emptyMap(), """{"status":601,"error":"Too Many Requests"}""")
            if (form["action"] in failingActions) return HttpResponse(503, emptyMap(), "<html>Service Unavailable</html>")
            return when (form["action"]) {
                "getmeas" -> {
                    val groups = if (form["userid"] == CHILD_UID.toString()) childGroupsJson else groupsJson
                    HttpResponse(
                        200, emptyMap(),
                        """{"status":0,"body":{"updatetime":1,"more":0,"offset":0,"timezone":"Europe/Prague","measuregrps":[$groups]}}""",
                    )
                }
                else -> HttpResponse(200, emptyMap(), """{"status":0,"body":{"more":0,"series":[],"activities":[]}}""")
            }
        }
    }

    private object PlainSealer : SecretSealer {
        override fun seal(plain: ByteArray): ByteArray = ByteArray(12) { 1 } + plain + ByteArray(16) { 2 }
        override fun open(sealed: ByteArray): ByteArray = sealed.copyOfRange(12, sealed.size - 16)
        override fun hasMasterKey(): Boolean = true
    }

    private fun testContext(dir: File): Context {
        val prefs = InMemorySharedPrefs()
        return object : ContextWrapper(null) {
            override fun getApplicationContext(): Context = this
            override fun getNoBackupFilesDir(): File = dir
            override fun getFilesDir(): File = dir
            override fun getDatabasePath(name: String): File = File(dir, name)
            override fun getSharedPreferences(name: String?, mode: Int): SharedPreferences = prefs
        }
    }

    private class InMemorySharedPrefs : SharedPreferences {
        private val data = LinkedHashMap<String, Any?>()
        override fun getAll(): MutableMap<String, *> = data.toMutableMap()
        override fun getString(key: String?, defValue: String?): String? = data[key] as? String ?: defValue
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = defValues
        override fun getInt(key: String?, defValue: Int): Int = data[key] as? Int ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = data[key] as? Long ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = data[key] as? Float ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = data[key] as? Boolean ?: defValue
        override fun contains(key: String?): Boolean = data.containsKey(key)
        override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
            private val pending = LinkedHashMap<String, Any?>()
            private val removals = LinkedHashSet<String>()
            private var clearAll = false
            override fun putString(key: String?, value: String?) = apply { if (key != null) pending[key] = value }
            override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { if (key != null) pending[key] = values }
            override fun putInt(key: String?, value: Int) = apply { if (key != null) pending[key] = value }
            override fun putLong(key: String?, value: Long) = apply { if (key != null) pending[key] = value }
            override fun putFloat(key: String?, value: Float) = apply { if (key != null) pending[key] = value }
            override fun putBoolean(key: String?, value: Boolean) = apply { if (key != null) pending[key] = value }
            override fun remove(key: String?) = apply { if (key != null) removals.add(key) }
            override fun clear() = apply { clearAll = true }
            override fun commit(): Boolean { apply(); return true }
            override fun apply() {
                if (clearAll) data.clear()
                removals.forEach { data.remove(it) }
                data.putAll(pending)
            }
        }
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) {}
    }

    companion object {
        const val OWNER_UID = 1001L
        const val CHILD_UID = 2002L

        /** Jedna skupina měření Withings (váha + tuk, volitelně svaly) ve tvaru odpovědi `getmeas`. */
        fun group(
            grpId: Long,
            attrib: Int,
            dateSec: Long,
            weightG: Int,
            fatMilliPct: Int? = null,
            muscleG: Int? = null,
            deleted: Boolean = false,
        ): String {
            val measures = buildList {
                add("""{"value":$weightG,"unit":-3,"type":1}""")
                fatMilliPct?.let { add("""{"value":$it,"unit":-3,"type":6}""") }
                muscleG?.let { add("""{"value":$it,"unit":-3,"type":76}""") }
            }.joinToString(",")
            val del = if (deleted) ""","deleted":true""" else ""
            return """{"grpid":$grpId,"attrib":$attrib,"date":$dateSec,"created":$dateSec,"modified":$dateSec,"category":1,
               "deviceid":"scale-1","measures":[$measures]$del}"""
        }
    }
}
