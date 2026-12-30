package app.pulse4.android.di

import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.domain.MetricType
import app.pulse4.provider.SyncArea
import app.pulse4.withings.HcChange
import app.pulse4.withings.HcRecord
import app.pulse4.withings.HealthConnectMapper
import java.io.IOException
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.coroutines.runBlocking

/**
 * Import z Health Connect: produkční jádro [HealthConnectSource.importFrom] nad skutečnou databází (JDBC SQLite)
 * a skriptovaným obsahem Health Connect. Ověřuje, že se načítají záznamy všech aplikací, že po vypršení tokenu
 * nevznikne díra v historii a že uživatelova rozhodnutí import nepřepíše.
 */
class HealthConnectImportTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv() = WithingsTestEnv().also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    /** Skriptovaný Health Connect: obsah úložiště, fronta změn a stav tokenu. */
    private class FakeHealthConnect : HcReader {
        val records = LinkedHashMap<String, HcRecord>()
        val changeQueue = ArrayList<HcChange>()
        val reads = ArrayList<LongRange>()
        var tokenExpired = false
        var refuseReadsBefore: Long? = null
        var readFailure: Exception? = null
        private var tokens = 0

        fun put(record: HcRecord) { records[record.id] = record }

        override suspend fun newToken(): String = "token-${++tokens}"

        override suspend fun changes(token: String): HcChangesPage {
            if (tokenExpired) return HcChangesPage(emptyList(), token, hasMore = false, expired = true)
            val page = changeQueue.toList()
            changeQueue.clear()
            return HcChangesPage(page, "$token+", hasMore = false, expired = false)
        }

        override suspend fun read(fromMs: Long, toMs: Long): List<HcRecord> {
            reads += fromMs..toMs
            readFailure?.let { throw it }
            refuseReadsBefore?.let { if (fromMs < it) throw SecurityException("history permission not granted") }
            return records.values.filter { it.timeMs in fromMs..toMs }
        }
    }

    private fun weight(id: String, kg: Double, atMs: Long, origin: String = SCALE_APP) =
        HcRecord(id, MetricType.WEIGHT, atMs, 3600, kg, origin, atMs)

    private fun fat(id: String, pct: Double, atMs: Long, origin: String = SCALE_APP) =
        HcRecord(id, MetricType.BODY_FAT, atMs, 3600, pct, origin, atMs)

    private fun WithingsTestEnv.import(hc: FakeHealthConnect, nowMs: Long): HcResult.Done =
        runBlocking { sl.healthConnect.importFrom(hc, nowMs) }

    private fun WithingsTestEnv.weights() = withings.trend(MetricType.WEIGHT).map { it.value }

    @Test
    fun `with untouched settings the first read imports weight and body fat written by any app`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val hc = FakeHealthConnect().apply {
            put(weight("r-samsung", 72.4, now - HOUR, origin = "com.sec.android.app.shealth"))
            put(fat("r-fat", 18.5, now - HOUR, origin = "com.sec.android.app.shealth"))
            put(weight("r-fit", 72.6, now - 3 * HOUR, origin = "com.google.android.apps.fitness"))
        }

        val result = env.import(hc, now)

        assertEquals(3, result.upserts, "records of every app must be imported, result=$result")
        assertEquals(0, result.skipped)
        assertEquals(listOf(72.6, 72.4), env.weights())
        assertEquals(listOf(18.5), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertEquals(
            mapOf("com.google.android.apps.fitness" to 1, "com.sec.android.app.shealth" to 2),
            env.sl.healthConnect.origins().associate { it.packageName to it.records },
        )
        assertTrue(env.sl.healthConnect.origins().all { it.counted }, "every app counts until the user says otherwise")
    }

    @Test
    fun `an app the user switched off does not count and switching it back on restores its records`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val hc = FakeHealthConnect().apply {
            put(weight("mine", 72.4, now - HOUR))
            put(weight("other-app", 55.0, now - 5 * HOUR, origin = "com.example.partner"))
        }
        env.import(hc, now)
        assertEquals(listOf(55.0, 72.4), env.weights())

        runBlocking { env.sl.healthConnect.setOriginCounted("com.example.partner", counted = false) }

        assertEquals(listOf(72.4), env.weights())
        assertEquals(72.4, env.withings.latestBodyComposition()[MetricType.WEIGHT]?.value)
        assertEquals(listOf(false), env.sl.healthConnect.origins().filter { it.packageName == "com.example.partner" }.map { it.counted })

        runBlocking { env.sl.healthConnect.setOriginCounted("com.example.partner", counted = true) }
        assertEquals(listOf(55.0, 72.4), env.weights())
    }

    @Test
    fun `one weighing written to Health Connect by two apps counts once`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val hc = FakeHealthConnect().apply {
            put(weight("scale-app", 72.4, now - HOUR))
            put(weight("mirror", 72.4, now - HOUR + 20_000L, origin = "com.fitbit.FitbitMobile"))
            // Dvě vážení téže aplikace krátce po sobě zůstávají dvěma váženími.
            put(weight("scale-app-2", 72.5, now - HOUR + 120_000L))
        }
        env.import(hc, now)

        assertEquals(listOf(72.4, 72.5), env.weights())
    }

    @Test
    fun `after the changes token expires the read starts at the last successful read`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val firstSync = now - 45 * DAY
        val hc = FakeHealthConnect().apply { put(weight("before", 80.0, firstSync - DAY)) }
        env.import(hc, firstSync)

        // Šest týdnů bez otevření aplikace: vážení z prvních dvou týdnů leží mimo posledních 30 dní.
        hc.put(weight("week-1", 79.5, firstSync + 5 * DAY))
        hc.put(weight("week-5", 78.8, now - 3 * DAY))
        hc.tokenExpired = true
        val result = env.import(hc, now)

        assertEquals(HealthConnectMapper.Plan.FULL_REREAD_AFTER_TOKEN_EXPIRY, result.mode)
        assertTrue(hc.reads.last().first <= firstSync, "re-read must reach back to the last successful read, was ${hc.reads.last()}")
        assertEquals(listOf(80.0, 79.5, 78.8), env.weights())
        assertEquals("token-2", env.sl.settings.healthConnectToken)
    }

    @Test
    fun `a re-read tombstones deleted records only where Health Connect provably returned data`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val firstSync = now - 45 * DAY
        val hc = FakeHealthConnect().apply {
            put(weight("old", 80.0, firstSync - 3 * DAY))
            put(weight("deleted-old", 81.0, firstSync - 2 * DAY))
        }
        env.import(hc, firstSync)

        // Health Connect po novém udělení oprávnění vrací jen data mladší než 30 dní a starší mlčky vynechá.
        hc.records.clear()
        hc.put(weight("recent", 78.8, now - 3 * DAY))
        hc.put(weight("recent-2", 78.6, now - 10 * DAY))
        hc.tokenExpired = true
        env.import(hc, now)
        // Starší uložená měření Health Connect nevrátil, ale to neznamená, že je uživatel smazal.
        assertEquals(listOf(80.0, 81.0, 78.6, 78.8), env.weights())

        // V okně, které je čitelné vždy, chybějící záznam smazaný je.
        hc.records.remove("recent")
        hc.tokenExpired = true
        env.import(hc, now + HOUR)
        assertEquals(listOf(80.0, 81.0, 78.6), env.weights())
    }

    @Test
    fun `a refused long read falls back to the last 30 days instead of failing forever`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val firstSync = now - 45 * DAY
        val hc = FakeHealthConnect().apply { put(weight("before", 80.0, firstSync - DAY)) }
        env.import(hc, firstSync)

        hc.put(weight("week-5", 78.8, now - 3 * DAY))
        hc.tokenExpired = true
        hc.refuseReadsBefore = now - HealthConnectMapper.DEFAULT_WINDOW_MS
        val result = env.import(hc, now)

        assertEquals(1, result.upserts)
        assertEquals(listOf(80.0, 78.8), env.weights())
        assertEquals(now - HealthConnectMapper.DEFAULT_WINDOW_MS, hc.reads.last().first)
    }

    @Test
    fun `a transient read error keeps the old token so nothing is skipped next time`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val firstSync = now - 45 * DAY
        val hc = FakeHealthConnect().apply { put(weight("before", 80.0, firstSync - DAY)) }
        env.import(hc, firstSync)
        val tokenBefore = env.sl.settings.healthConnectToken

        hc.put(weight("week-1", 79.5, firstSync + 5 * DAY))
        hc.tokenExpired = true
        hc.readFailure = IOException("binder died")
        assertFailsWith<IOException> { env.import(hc, now) }

        assertEquals(tokenBefore, env.sl.settings.healthConnectToken)
        val area = RoomAreaStateStore(env.db, "hc.").get(SyncArea.WEIGHT)
        assertEquals(firstSync, area.lastSuccessMs)
        assertNotNull(area.lastError)

        hc.readFailure = null
        env.import(hc, now + HOUR)
        assertEquals(listOf(80.0, 79.5), env.weights())
    }

    @Test
    fun `a weighing marked as foreign stays removed when its record changes or the window is read again`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val hc = FakeHealthConnect().apply {
            put(weight("mine", 80.0, now - DAY))
            put(weight("partner", 61.0, now - 2 * HOUR))
            put(fat("partner-fat", 31.0, now - 2 * HOUR))
        }
        env.import(hc, now)
        val partner = env.db.observations().byIds(listOf(HealthConnectMapper.observationId("partner"))).single()
        env.withings.markWrong(partner.id, now)
        assertEquals(listOf(80.0), env.weights())

        // Zdrojová aplikace záznam upraví: Health Connect ho pošle znovu jako změnu.
        hc.changeQueue += HcChange.Upsert(weight("partner", 61.0, now - 2 * HOUR).copy(lastModifiedMs = now))
        hc.changeQueue += HcChange.Upsert(fat("partner-fat", 31.0, now - 2 * HOUR).copy(lastModifiedMs = now))
        val afterChange = env.import(hc, now + HOUR)
        assertEquals(0, afterChange.upserts, "a rejected weighing must not be reported as new data")
        assertEquals(listOf(80.0), env.weights())
        assertTrue(env.withings.trend(MetricType.BODY_FAT).isEmpty(), "body fat of the rejected weighing must stay out")

        // Token vyprší a okno se čte celé znovu.
        hc.tokenExpired = true
        env.import(hc, now + 2 * HOUR)
        assertEquals(listOf(80.0), env.weights())
        assertTrue(env.withings.trend(MetricType.BODY_FAT).isEmpty())
    }

    @Test
    fun `an installation that imported only Withings records reads the other apps once after the update`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        // Stav po starší verzi: platný token, poslední úspěch včera, záznamy jiných aplikací zahozené.
        env.sl.settings.healthConnectToken = "old-token"
        RoomAreaStateStore(env.db, "hc.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState(null, now - DAY, now - DAY, null, null))
        val hc = FakeHealthConnect().apply {
            put(weight("renpho-old", 73.0, now - 200 * DAY, origin = "com.qingniu.renpho"))
            put(weight("renpho-new", 72.4, now - 2 * DAY, origin = "com.qingniu.renpho"))
        }

        val result = env.import(hc, now)

        assertEquals(2, result.upserts, "records skipped by the old origin filter must be recovered as far back as Health Connect allows")
        assertEquals(listOf(73.0, 72.4), env.weights())
        assertEquals(1, env.sl.settings.healthConnectImportVersion)

        // Další synchronizace už čte jen změny.
        hc.changeQueue += HcChange.Upsert(weight("renpho-today", 72.1, now + HOUR, origin = "com.qingniu.renpho"))
        val readsBefore = hc.reads.size
        val next = env.import(hc, now + 2 * HOUR)
        assertEquals(HealthConnectMapper.Plan.USE_CHANGES, next.mode)
        assertEquals(readsBefore, hc.reads.size, "no further window read is expected")
    }

    @Test
    fun `records with impossible values are reported as skipped`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val hc = FakeHealthConnect().apply {
            put(weight("ok", 72.4, now - HOUR))
            put(weight("grams", 72_400.0, now - 2 * HOUR))
        }

        val result = env.import(hc, now)

        assertEquals(1, result.upserts)
        assertEquals(1, result.skipped)
    }

    private companion object {
        const val HOUR = 3_600_000L
        const val DAY = 24 * HOUR
        const val SCALE_APP = "com.example.scale"
    }
}
