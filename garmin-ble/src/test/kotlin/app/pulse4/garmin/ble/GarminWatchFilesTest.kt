package app.pulse4.garmin.ble

import app.pulse4.domain.MetricObservation
import app.pulse4.domain.MetricType
import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class GarminWatchFilesTest {
    @Test fun `folder mapping is case-insensitive and ignores config folders`() {
        assertEquals(FitFileTypes.Kind.ACTIVITY, GarminWatchFiles.kindForFolder("Activity"))
        assertEquals(FitFileTypes.Kind.MONITORING, GarminWatchFiles.kindForFolder("MONITOR"))
        assertEquals(FitFileTypes.Kind.SLEEP, GarminWatchFiles.kindForFolder("Sleep"))
        assertEquals(FitFileTypes.Kind.HRV_STATUS, GarminWatchFiles.kindForFolder("HRVStatus"))
        assertEquals(FitFileTypes.Kind.METRICS, GarminWatchFiles.kindForFolder("Metrics"))
        assertNull(GarminWatchFiles.kindForFolder("Settings"))
    }

    @Test fun `selectToSync filters non-fit, old and already synced files`() {
        val ledger = InMemorySyncLedger()
        val f1 = GarminWatchFiles.WatchFileRef("Monitor", "m1.fit", 1024, 1_000_000L, FitFileTypes.Kind.MONITORING)
        val f2 = GarminWatchFiles.WatchFileRef("Sleep", "s1.FIT", 2048, 2_000_000L, FitFileTypes.Kind.SLEEP)
        val f3 = GarminWatchFiles.WatchFileRef("Activity", "old.fit", 512, 100_000L, FitFileTypes.Kind.ACTIVITY)
        val f4 = GarminWatchFiles.WatchFileRef("Monitor", "readme.txt", 100, 2_000_000L, FitFileTypes.Kind.MONITORING)
        ledger.markSynced(f1.ledgerKey, 1_500_000L)

        val sel = GarminWatchFiles.selectToSync(listOf(f1, f2, f3, f4), ledger, notBeforeMs = 500_000L)
        assertEquals(listOf(f2), sel.toImport)
        assertEquals(1, sel.skippedAlreadySynced)
        assertEquals(2, sel.skippedFiltered)
    }

    @Test fun `ingestFit parses health and activity files through shared mapper`() = runTest {
        val obs = ArrayList<MetricObservation>()
        val acts = ArrayList<ByteArray>()
        val sink = object : GarminDataSink {
            override suspend fun activityFit(entry: DirectoryEntry, bytes: ByteArray) { acts += bytes }
            override suspend fun observations(items: List<MetricObservation>) { obs += items }
        }
        val monRef = GarminWatchFiles.WatchFileRef("Monitor", "mon.fit", 100, 1_797_100_000_000L, FitFileTypes.Kind.MONITORING)
        val actRef = GarminWatchFiles.WatchFileRef("Activity", "run.fit", 100, 1_797_100_000_000L, FitFileTypes.Kind.ACTIVITY)
        val monOut = GarminWatchFiles.ingestFit(monRef, FitFixtures.monitoring(), "acc", "Europe/Prague", "Fenix 7 #1", sink)
        val actOut = GarminWatchFiles.ingestFit(actRef, FitFixtures.activity(), "acc", "Europe/Prague", "Fenix 7 #1", sink)
        assertNull(monOut.error)
        assertTrue(monOut.observations > 0)
        assertTrue(actOut.activity)
        assertEquals(1, acts.size)
        assertTrue(obs.any { it.type == MetricType.STEPS })
    }
}
