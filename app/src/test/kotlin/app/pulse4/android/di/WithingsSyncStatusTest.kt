package app.pulse4.android.di

import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.android.di.WithingsTestEnv.Companion.group
import app.pulse4.domain.MetricType
import app.pulse4.provider.AreaResult
import app.pulse4.provider.SyncArea
import app.pulse4.android.R
import app.pulse4.android.ui.withingsSyncNotice
import app.pulse4.withings.WithingsSubArea
import app.pulse4.withings.WithingsSyncOutcome
import kotlin.test.AfterTest
import app.pulse4.sync.Wire
import app.pulse4.withings.watch.WithingsWatchKey
import app.pulse4.withings.watch.WppChannel
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Co se uživatel o synchronizaci Withings dozví: stav uložený produkční [WithingsService] po skutečném importu
 * proti skriptovanému API (částečný výpadek, výpadek sítě, odložení).
 */
class WithingsSyncStatusTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv() = WithingsTestEnv().also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    private fun WithingsTestEnv.oneWeighing(nowMs: Long) {
        saveSession()
        http.groupsJson = group(grpId = 111, attrib = 0, dateSec = nowMs / 1000L - 3600L, weightG = 80_000, fatMilliPct = 20_000)
    }

    private fun WithingsTestEnv.weightState() = RoomAreaStateStore(db, "withings.").get(SyncArea.WEIGHT)

    @Test
    fun `a failing sleep endpoint is stored as a partial sync and the area keeps its own last good time`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.oneWeighing(now)
        val subAreas = RoomWithingsSubAreaStore(env.db)

        assertTrue(env.withings.runWebImport(now) is AreaResult.Success)
        assertNull(env.weightState().lastError)
        assertEquals(now, subAreas.lastGoodMs(WithingsSubArea.SLEEP))

        // Spánkový endpoint přestane fungovat; váha se dál importuje.
        env.http.failingActions = setOf("getbyuserid")
        val later = now + 3_600_000L
        assertTrue(env.withings.runWebImport(later) is AreaResult.Success)

        val state = env.weightState()
        assertEquals("Partial:SLEEP=Server,WORKOUTS=Server", state.lastError)
        assertEquals(later, state.lastSuccessMs, "the weight itself is fresh")
        assertEquals(now, subAreas.lastGoodMs(WithingsSubArea.SLEEP), "sleep was last read before the outage")
        assertEquals(later, subAreas.lastGoodMs(WithingsSubArea.DAILY_ACTIVITY))
        assertEquals(listOf(WithingsSubArea.SLEEP, WithingsSubArea.WORKOUTS), WithingsSubArea.failedIn(state.lastError))
        assertNotNull(env.db.observations().latest(MetricType.WEIGHT.name))
        // Kód chyby musí jít přečíst z telefonu, jinak se z „Chyba serveru“ příčina nepozná.
        assertTrue("WEIGHT=1,ECG=0,STEPS=0,SLEEP=err503,WORKOUTS=err503,DROPPED=0" in env.withings.authDiagnosticsText())
    }

    @Test
    fun `the periodic check only looks at the session and leaves its age and the import interval in the diagnostics`() {
        val env = newEnv()
        env.saveSession()

        assertTrue(env.withings.renewSession(forceCheck = true, mayLogin = false))
        env.http.sessionDead = true
        assertTrue(!env.withings.renewSession(forceCheck = true, mayLogin = false))

        assertEquals(listOf("getmeas", "getmeas"), env.http.requests.map { it["action"] })
        val text = env.withings.authDiagnosticsText()
        assertTrue("SESSION alive(age=" in text && "SESSION dead(age=" in text, text)
        assertTrue("interval=1 h" in text, text)
        assertTrue("verze=" in text && "Hodinky:" !in text, text)

        // Čtení hodinek na pozadí píše řádek jen při změně, kdy proběhlo naposledy, proto musí být poznat z hlavičky.
        val watch = WithingsWatchState(WithingsWatchKey("tajny-klic"), lastReadMs = 1_798_905_138_000L, lastTryMs = 1_798_912_780_000L, channel = WppChannel.BONDED)
        env.sl.secrets.putString("withings.watch", Wire.json.encodeToString(WithingsWatchState.serializer(), watch))
        val withWatch = env.withings.authDiagnosticsText()
        assertTrue(Regex("Hodinky: čteno=2027-01-02T\\S+, pokus=2027-01-02T\\S+, čte se=ne, kanál=BONDED, upozornění=OFF").containsMatchIn(withWatch), withWatch)
        assertTrue("tajny" !in withWatch)
        assertTrue("REAUTH" !in text, text)
    }

    private fun WithingsTestEnv.checkFindsNews(): Boolean {
        http.requests.clear()
        assertTrue(withings.renewSession(forceCheck = true, mayLogin = false))
        return withings.newDataWaiting
    }

    @Test
    fun `the check notices a new weighing once and costs a scale-only account a single request`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.oneWeighing(now)
        assertTrue(!env.checkFindsNews(), "nothing to compare with before the first import")
        // Vážení těsně před importem, které import stáhl, novinkou není.
        env.http.groupsJson += "," + group(grpId = 112, attrib = 0, dateSec = now / 1000L - 60L, weightG = 80_100)
        env.withings.runWebImport(now)
        assertTrue(!env.checkFindsNews())
        assertEquals(1, env.http.requests.size)

        env.http.groupsJson += "," + group(grpId = 113, attrib = 0, dateSec = now / 1000L + 60L, weightG = 80_200)
        assertTrue(env.checkFindsNews())
        assertTrue("SESSION alive_new(age=" in env.withings.authDiagnosticsText())
        assertEquals(1, env.http.requests.size)

        env.withings.runWebImport(now + 120_000L)
        assertTrue(!env.withings.newDataWaiting)
        assertTrue(!env.checkFindsNews())
    }

    @Test
    fun `the check notices what a watch has uploaded and an outage of the watch endpoints is not news`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        val today = java.time.LocalDate.now()
        env.saveSession()
        env.http.daysJson = """{"date":"$today","steps":1200}"""
        env.withings.runWebImport(now)
        assertTrue(!env.checkFindsNews())

        env.http.failingActions = setOf("getactivity", "getbyuserid")
        assertTrue(!env.checkFindsNews())
        env.http.failingActions = emptySet()
        env.http.daysJson = """{"date":"$today","steps":3400}"""
        assertTrue(env.checkFindsNews())

        // Import, kterému hodinky selžou, si pamatuje, že je účet má; po obnovení se data dočtou.
        env.http.failingActions = setOf("getactivity")
        env.withings.runWebImport(now + 60_000L)
        env.http.failingActions = emptySet()
        assertTrue(env.checkFindsNews())

        env.withings.runWebImport(now + 120_000L)
        assertTrue(!env.checkFindsNews())
        val end = now / 1000L
        env.http.seriesJson = """{"id":9,"subcategory":37,"completed":true,"date":"$today","startdate":${end - 28_800},"enddate":$end,"data":{"totalsleeptime":27000}}"""
        assertTrue(env.checkFindsNews(), "a finished night")
    }

    @Test
    fun `the diagnostics count weighings and dropped values once although two queries return them`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.oneWeighing(now)
        env.withings.runWebImport(now)
        env.http.groupsJson += "," + group(grpId = 112, attrib = 0, dateSec = now / 1000L - 1800L, weightG = 600_000)

        assertIs<AreaResult.Success>(env.withings.runWebImport(now + 60_000L))

        val text = env.withings.authDiagnosticsText()
        assertTrue("WEIGHT=1,ECG=0,STEPS=0,SLEEP=0,WORKOUTS=0,DROPPED=1" in text, text)
    }

    @Test
    fun `an offline sync is not reported as an expired session and does not start the renewal`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.saveSession()
        env.http.offline = true

        val res = env.withings.runWebImport(now)

        assertIs<AreaResult.NeedsUser>(res, "offline import result=$res")
        val outcome = env.withings.describeSync(res)
        assertEquals(WithingsSyncOutcome.Offline, outcome)
        assertEquals(R.string.withings_sync_offline, withingsSyncNotice(outcome) { "" }.textRes)
        assertNull(env.sl.secrets.getString(WithingsSessionCoordinator.KEY_NET_FAILURES), "no keepalive was attempted while offline")
        assertTrue(!env.withings.isAutoReloginPaused())
        val text = env.withings.authDiagnosticsText()
        assertTrue("SYNC web_offline" in text && "web_needs_user" !in text, text)
    }

    @Test
    fun `a connection lost during the ECG part is logged as partial and is worth an early retry`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.oneWeighing(now)
        env.http.offlineActions = setOf("list")

        val lost = env.withings.runWebImport(now)

        assertIs<AreaResult.Success>(lost)
        assertTrue("web_partial(saved=${lost.saved},ECG=Network)" in env.withings.authDiagnosticsText(), env.withings.authDiagnosticsText())
        assertTrue(env.withings.lostToNetwork(lost))

        env.http.offlineActions = emptySet()
        val whole = env.withings.runWebImport(now + 60_000L)
        assertTrue("web_ok(saved=" in env.withings.authDiagnosticsText())
        assertTrue(!env.withings.lostToNetwork(whole))
    }

    @Test
    fun `a rate-limited sync and a tap during the waiting time both say when the next attempt is possible`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.saveSession()
        env.http.rateLimited = true

        val first = env.withings.runWebImport(now)
        assertIs<AreaResult.Deferred>(first)
        val limited = env.withings.describeSync(first, now)
        assertEquals(WithingsSyncOutcome.RateLimited(first.untilMs), limited)
        val notice = withingsSyncNotice(limited) { "T$it" }
        assertEquals(R.string.withings_sync_rate_limited_until, notice.textRes)
        assertEquals(listOf<Any>("T${first.untilMs}"), notice.args)

        val tap = env.withings.runWebImport(now + 1_000L)
        assertEquals(AreaResult.Skipped, tap)
        assertEquals(WithingsSyncOutcome.RateLimited(first.untilMs), env.withings.describeSync(tap, now + 1_000L))
    }

    @Test
    fun `a server error page is reported as server trouble and not as a finished sync`() {
        val env = newEnv()
        val now = System.currentTimeMillis()
        env.saveSession()
        env.http.failingActions = setOf("getmeas")

        val res = env.withings.runWebImport(now)

        assertIs<AreaResult.Deferred>(res)
        assertEquals(WithingsSyncOutcome.ServerTrouble(res.untilMs), env.withings.describeSync(res, now))
    }
}
