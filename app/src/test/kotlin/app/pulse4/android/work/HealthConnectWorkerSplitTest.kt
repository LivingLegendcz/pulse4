package app.pulse4.android.work

import androidx.work.NetworkType
import app.pulse4.android.di.ImportScope
import app.pulse4.ui.SyncProvider
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Health Connect je úložiště v telefonu: jeho čtení na pozadí nesmí čekat na internet. Má vlastní worker bez
 * podmínky sítě a importní worker (s podmínkou připojení) ho už neprovádí.
 */
class HealthConnectWorkerSplitTest {
    private val min = 60_000L

    private class Env(var now: Long = 1_000_000_000L) : AutoSyncRunner.Env {
        val calls = mutableListOf<String>()
        val last = mutableMapOf<SyncProvider, Long?>()
        var hcLast: Long? = null
        var keepaliveLast: Long? = null

        override fun nowMs() = now
        override fun intervalMin(p: SyncProvider) = 15
        override fun lastSyncMs(p: SyncProvider) = last[p]
        override fun markSynced(p: SyncProvider, atMs: Long) { last[p] = atMs }
        override fun keepaliveLastMs() = keepaliveLast
        override fun markKeepalive(atMs: Long) { keepaliveLast = atMs }
        override fun keepaliveEnabled() = true
        override fun withingsKeepalive() { calls += "withingsKeepalive" }
        override fun garminKeepalive() { calls += "garminKeepalive" }
        override fun runImport(nowMs: Long, scope: ImportScope): Boolean { calls += "import:$scope"; return true }
        override fun healthConnectEnabled() = true
        override fun healthConnectSync(nowMs: Long) { calls += "hc" }
        override fun healthConnectLastMs() = hcLast
        override fun markHealthConnect(atMs: Long) { hcLast = atMs }
    }

    @Test
    fun theLocalTickReadsHealthConnectWithoutTouchingTheNetworkProviders() {
        val env = Env()
        val r = AutoSyncRunner(env).tick(processStartMs = null, toleranceMs = 0L, tasks = AutoSyncRunner.LOCAL_TASKS)

        assertEquals(listOf("hc"), env.calls)
        assertEquals(setOf(SyncTask.HEALTH_CONNECT_IMPORT), r.ran)
        assertNull(env.last[SyncProvider.GARMIN], "the Garmin interval is not consumed by the local worker")
        assertNull(env.keepaliveLast)
        assertEquals(AutoSyncPlanner.HEALTH_CONNECT_INTERVAL_MIN * min, r.nextWakeMs, "next wake only for its own task")
    }

    @Test
    fun theNetworkTickNoLongerReadsHealthConnect() {
        val env = Env()
        val r = AutoSyncRunner(env).tick(processStartMs = null, toleranceMs = 0L, tasks = AutoSyncRunner.NETWORK_TASKS)

        assertTrue("hc" !in env.calls, "${env.calls}")
        assertNull(env.hcLast, "the Health Connect cadence is left to its own worker")
        assertTrue(SyncTask.HEALTH_CONNECT_IMPORT !in r.ran)
        assertEquals(15 * min, r.nextWakeMs)
    }

    @Test
    fun bothSubsetsTogetherCoverEveryTask() {
        assertEquals(AutoSyncRunner.ALL_TASKS, AutoSyncRunner.NETWORK_TASKS + AutoSyncRunner.LOCAL_TASKS)
        assertTrue((AutoSyncRunner.NETWORK_TASKS intersect AutoSyncRunner.LOCAL_TASKS).isEmpty())
    }

    @Test
    fun onlyTheImportWorkerWaitsForAConnection() {
        assertEquals(NetworkType.CONNECTED, Scheduler.periodicImportRequest().workSpec.constraints.requiredNetworkType)
        assertEquals(NetworkType.NOT_REQUIRED, Scheduler.periodicHealthConnectRequest().workSpec.constraints.requiredNetworkType)
        assertEquals(HealthConnectWorker::class.java.name, Scheduler.periodicHealthConnectRequest().workSpec.workerClassName)
    }
}
