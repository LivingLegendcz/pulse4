package app.pulse4.android.di

import app.pulse4.android.di.WithingsTestEnv.Companion.group
import app.pulse4.domain.MetricType
import app.pulse4.domain.Quality
import app.pulse4.provider.AreaResult
import app.pulse4.provider.SyncArea
import app.pulse4.android.data.RoomAreaStateStore
import app.pulse4.sync.HandlerResult
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * Rozhodnutí o vážení platí pro celé vážení (váhu i tuk, svaly … z téže skupiny Withings) a jsou trvalá.
 * Testy pohánějí produkční [WithingsService] (skutečný import, skutečný zápis do Room) proti skriptovanému API.
 */
class WithingsWeighingDecisionsTest {
    private val envs = mutableListOf<WithingsTestEnv>()
    private fun newEnv(selfId: String = "aa11aa11aa11aa11aa11aa11aa11aa11") = WithingsTestEnv(selfId).also { envs += it }

    @AfterTest
    fun tearDown() {
        envs.forEach { it.close() }
        envs.clear()
    }

    /** Moje vážení včera (80 kg, 20 % tuku) a nejednoznačné vážení někoho jiného před dvěma hodinami. */
    private fun WithingsTestEnv.importMineAndAmbiguous(nowMs: Long) {
        saveSession()
        http.groupsJson = listOf(
            group(grpId = 111, attrib = 0, dateSec = nowMs / 1000L - 26 * 3600L, weightG = 80_000, fatMilliPct = 20_000, muscleG = 60_000),
            group(grpId = 222, attrib = 1, dateSec = nowMs / 1000L - 2 * 3600L, weightG = 62_000, fatMilliPct = 33_000, muscleG = 39_000),
        ).joinToString(",")
        val res = withings.runWebImport(nowMs)
        assertTrue(res is AreaResult.Success, "import result=$res")
    }

    @Test
    fun `body composition of an ambiguous weighing stays out of every trend`() {
        val env = newEnv()
        env.importMineAndAmbiguous(System.currentTimeMillis())

        assertEquals(listOf(80.0), env.withings.trend(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertEquals(listOf(60.0), env.withings.trend(MetricType.MUSCLE_MASS).map { it.value })
    }

    @Test
    fun `latest body composition does not come from an ambiguous weighing`() {
        val env = newEnv()
        env.importMineAndAmbiguous(System.currentTimeMillis())

        val latest = env.withings.latestBodyComposition()
        assertEquals(80.0, latest[MetricType.WEIGHT]?.value)
        assertEquals(20.0, latest[MetricType.BODY_FAT]?.value)
        assertEquals(60.0, latest[MetricType.MUSCLE_MASS]?.value)
    }

    @Test
    fun `marking a weighing as foreign removes its body composition from every view`() {
        val env = newEnv()
        val nowMs = System.currentTimeMillis()
        env.importMineAndAmbiguous(nowMs)

        val foreign = env.withings.suspectMeasurements().single()
        assertEquals(62.0, foreign.value)
        env.withings.markWrong(foreign.id, nowMs)

        assertEquals(listOf(20.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertEquals(20.0, env.withings.latestBodyComposition()[MetricType.BODY_FAT]?.value)
        // Ani surové čtení z databáze (starší obrazovky, export) už cizí hodnoty nevidí.
        assertEquals(20.0, env.db.observations().latest(MetricType.BODY_FAT.name)?.value)
        assertEquals(60.0, env.db.observations().latest(MetricType.MUSCLE_MASS.name)?.value)
        assertTrue(env.withings.suspectMeasurements().isEmpty())
    }

    @Test
    fun `foreign weighing stays removed after a full re-import`() {
        val env = newEnv()
        val nowMs = System.currentTimeMillis()
        env.importMineAndAmbiguous(nowMs)
        env.withings.markWrong(env.withings.suspectMeasurements().single().id, nowMs)

        // Plný re-import (reset kurzoru, např. po novém přihlášení) vrátí ze zdroje celou skupinu znovu.
        RoomAreaStateStore(env.db, "withings.").put(SyncArea.WEIGHT, app.pulse4.provider.AreaState())
        assertTrue(env.withings.runWebImport(nowMs + 3_600_000L) is AreaResult.Success)

        assertEquals(listOf(80.0), env.withings.trend(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(20.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertEquals(listOf(60.0), env.withings.trend(MetricType.MUSCLE_MASS).map { it.value })
        assertTrue(env.withings.suspectMeasurements().isEmpty(), "the rejected weighing is not offered again")
    }

    @Test
    fun `confirmed weighing stays confirmed after the next sync and shows its body composition`() {
        val env = newEnv()
        val nowMs = System.currentTimeMillis()
        env.saveSession()
        env.http.groupsJson = group(grpId = 222, attrib = 1, dateSec = nowMs / 1000L - 2 * 3600L, weightG = 81_000, fatMilliPct = 21_000)
        assertTrue(env.withings.runWebImport(nowMs) is AreaResult.Success)
        assertTrue(env.withings.trend(MetricType.BODY_FAT).isEmpty(), "held back until the user decides")

        env.withings.confirm(env.withings.suspectMeasurements().single().id) // "Moje"
        assertEquals(listOf(81.0), env.withings.trend(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(21.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })

        // Další automatická synchronizace o hodinu později vrátí skupinu ze zdroje znovu jako nejednoznačnou.
        val res = env.withings.runWebImport(nowMs + 3_600_000L)
        assertTrue(res is AreaResult.Success, "second import result=$res")

        assertEquals(listOf(81.0), env.withings.trend(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(21.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertTrue(env.withings.suspectMeasurements().isEmpty())
        assertEquals(
            Quality.OK.name, env.db.observations().latest(MetricType.WEIGHT.name)?.quality,
            "the stored row keeps the confirmation too",
        )
    }

    @Test
    fun `confirming a weighing outside the weight filter puts it into the chart`() {
        val env = newEnv()
        val nowMs = System.currentTimeMillis()
        env.saveSession()
        // Uživatel opravdu váží 134 kg; výchozí filtr je 45–130 kg.
        env.http.groupsJson = group(grpId = 333, attrib = 0, dateSec = nowMs / 1000L - 2 * 3600L, weightG = 134_000, fatMilliPct = 41_000)
        assertTrue(env.withings.runWebImport(nowMs) is AreaResult.Success)

        val listed = env.withings.suspectMeasurements()
        assertEquals(listOf(134.0), listed.map { it.value })
        assertTrue(env.withings.trend(MetricType.BODY_FAT).isEmpty(), "body fat waits together with its weight")
        env.withings.confirm(listed.single().id) // "Moje"

        assertEquals(listOf(134.0), env.withings.trend(MetricType.WEIGHT).map { it.value })
        assertEquals(listOf(41.0), env.withings.trend(MetricType.BODY_FAT).map { it.value })
        assertTrue(env.withings.suspectMeasurements().isEmpty())
    }

    @Test
    fun `sending a weighing to the child forwards the whole weighing and removes it from the parent`() {
        val parent = "bb00bb00bb00bb00bb00bb00bb00bb00"
        val child = "ca11ca11ca11ca11ca11ca11ca11ca11"
        val env = newEnv(selfId = parent)
        val nowMs = System.currentTimeMillis()
        env.importMineAndAmbiguous(nowMs)
        env.sl.settings.childRecipientIdentity = child
        // Audit 2026-12 (8): body data goes only to a child with a VERIFIED family link to this device.
        env.insertVerifiedLink(parent, child)

        val foreign = env.withings.suspectMeasurements().single()
        assertTrue(env.withings.forwardSingleWeightToChild(foreign, nowMs, excludeFromParent = true))

        val pushed = env.db.outbox().all()
            .filter { it.recipient == child && it.kind == WithingsService.FAMILY_WEIGHT_PUSH_KIND }
            .map {
                app.pulse4.sync.Wire.json.decodeFromString(
                    app.pulse4.domain.MetricObservation.serializer(),
                    app.pulse4.sync.Wire.decode(it.wire)!!.payload,
                )
            }
        assertEquals(
            mapOf(MetricType.WEIGHT to 62.0, MetricType.BODY_FAT to 33.0, MetricType.MUSCLE_MASS to 39.0),
            pushed.associate { it.type to it.value },
            "the child receives the weight together with its body composition",
        )
        assertTrue(pushed.all { it.quality == Quality.OK })
        assertEquals(listOf(20.0), env.withings.trend(MetricType.BODY_FAT).map { it.value }, "nothing of it stays with the parent")
        assertEquals(listOf(60.0), env.withings.trend(MetricType.MUSCLE_MASS).map { it.value })
    }

    @Test
    fun `weight forwarded by the parent appears in the child's trend with default settings`() {
        val parent = "bb00bb00bb00bb00bb00bb00bb00bb00"
        val child = "ca11ca11ca11ca11ca11ca11ca11ca11"
        val env = newEnv(selfId = child) // telefon dítěte, nastavení výchozí kromě souhlasu níže
        val nowMs = System.currentTimeMillis()
        env.sl.settings.acceptWeightFromParent = true
        env.insertVerifiedLink(parent, child)

        val push = env.childObservation(kg = 30.4, atMs = nowMs - 2 * 3_600_000L)
        assertEquals(HandlerResult.Applied, env.deliverPush(parent, child, push, nowMs))

        assertEquals(
            listOf(30.4), env.withings.trend(MetricType.WEIGHT).map { it.value },
            "the child's own weight must not be held back by the adult default filter (45-130 kg)",
        )
        assertTrue(env.withings.suspectMeasurements().isEmpty())
        assertEquals(30.4, env.withings.latestEffective(MetricType.WEIGHT)?.value)
    }

    @Test
    fun `latest value never falls back to a weighing that is still waiting for a decision`() {
        val env = newEnv()
        val nowMs = System.currentTimeMillis()
        env.saveSession()
        env.http.groupsJson = group(grpId = 222, attrib = 1, dateSec = nowMs / 1000L - 2 * 3600L, weightG = 62_000, fatMilliPct = 33_000)
        assertTrue(env.withings.runWebImport(nowMs) is AreaResult.Success)

        assertNull(env.withings.latestEffective(MetricType.WEIGHT))
        assertNull(env.withings.latestEffective(MetricType.BODY_FAT))
        assertNull(env.withings.bodyReference(30).refWeightKg)
    }
}
