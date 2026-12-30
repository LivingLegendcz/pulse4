package app.pulse4.android.backup

import app.pulse4.android.backup.BackupFixtures.NOW
import app.pulse4.android.backup.BackupFixtures.OLD_IDENTITY
import app.pulse4.android.backup.BackupFixtures.activity
import app.pulse4.android.backup.BackupFixtures.activityJson
import app.pulse4.android.backup.BackupFixtures.obs
import app.pulse4.android.backup.BackupFixtures.pass
import app.pulse4.android.backup.BackupFixtures.putActivity
import app.pulse4.android.backup.BackupFixtures.restoreBlob
import app.pulse4.android.backup.BackupFixtures.service
import app.pulse4.android.backup.BackupFixtures.trackSerializer
import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.di.DeletedActivities
import app.pulse4.android.di.GarminDeletion
import app.pulse4.android.di.RoomActivityStore
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.ExportRow
import app.pulse4.android.data.GroupRow
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.PlanRevisionRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.TemplateRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.toRow
import app.pulse4.android.di.BackupContent
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.physio.MorningHrvRecord
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sync.Wire
import app.pulse4.training.ExportRecord
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.descriptors.elementNames
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Záloha je jediná cesta na nový telefon (G-02, I-02): co uživatel v aplikaci vidí jako svoje, musí cestu
 * záloha -> obnova do prázdné databáze přežít beze ztráty jediného sloupce.
 */
class BackupRoundTripTest {

    /** Obsah všech zálohovaných tabulek tak, jak je vidí databáze (u nastavení jen povolené klíče). */
    private fun dump(db: AppDatabase): Map<String, List<Any>> {
        val dao = db.backup()
        val tracks = dao.trackIdsAfter("", 1_000).mapNotNull { db.activities().trackStored(it) }
        return mapOf(
            "observation" to dao.observationsAfter("", 1_000),
            "excluded_measurement" to dao.exclusionsAfter("", 1_000),
            "activity" to dao.activitiesAfter("", 1_000),
            "track" to tracks,
            "activity_edit" to db.activityEdits().idsAfter("", 1_000).map { db.activityEdits().get(it)!! },
            "plan_revision" to db.plans().allRevisions(),
            "workout_template" to dao.templatesAfter("", 1_000),
            "export_record" to dao.exportsAfter("", 1_000),
            "setting" to dao.settings(BackupContent.preferenceKeys),
        )
    }

    private fun seedEverything(db: AppDatabase) {
        db.observations().upsert(
            listOf(
                ObservationRow(
                    "obs-full", "BLE_HEART_RATE", "acc-1", "ext-77", "HRV_MORNING", NOW, NOW + 180_000, 62.345_678_901_234, "Europe/Prague",
                    "2025-12-06", "ESTIMATED", 3, false, "ble-hrs;device=Polar H10;meanHr=52.1",
                ),
                ObservationRow("obs-nulls", "MANUAL", "me", null, "WEIGHT", NOW - 5, null, -0.5, "UTC", null, "OK", 1, false, null),
                ObservationRow("obs-gone", "WITHINGS_API", "12345", "g2", "WEIGHT", NOW - 9, null, 24.6, "Europe/Prague", "2025-12-05", "SUSPECT", 2, true, "withings:measure"),
                ObservationRow("obs-tombstone", "GARMIN_PERSONAL", "garmin-main", null, "STEPS", NOW - 11, null, 9_000.0, "Europe/Prague", "2025-12-04", "OK", 1, true, null),
            ),
        )
        db.exclusions().put(ExcludedRow("obs-gone", NOW + 1))
        db.exclusions().put(ExcludedRow("never-imported-here", NOW + 2))

        val run = activity("garmin-1")
        db.putActivity(run)
        // Souhrnné sloupce se nesmí při obnově dopočítat znovu z JSON: nesou i ručně změněný název a pásmo.
        db.activities().upsert(
            activity("garmin-2", NOW + 86_400_000L, Sport.CYCLING).let { a ->
                a.toRow(activityJson(a)).copy(
                    title = "Vyjížďka s Honzou", distanceM = 42_195.5, movingTimeS = 5_400.25, ascentM = 612.0, avgHeartRate = 141,
                    maxHeartRate = 177, caloriesKcal = 1_234.5, aerobicTe = 3.4, anaerobicTe = 1.2, trainingLoad = 187.0,
                    avgPowerW = 201.5, avgCadence = 88.25, zoneId = "America/New_York",
                )
            },
        )
        val longTrack = (0 until 600).map { i -> TrackPoint(tMs = NOW + i * 1_000L, lat = 50.08 + i * 1e-5, lon = 14.42 + i * 1e-5, heartRate = 120 + i % 40) }
        db.activities().upsertTrack(TrackRow("garmin-1", Wire.json.encodeToString(trackSerializer, longTrack)))
        db.activities().upsertTrack(TrackRow("garmin-2", "[]"))
        db.activityEdits().save(ActivityEditRow("garmin-1", """{"title":"Kopce"}""", true, NOW - 60_000, """{"id":"garmin-1"}""", "gz1:trasa"))
        db.activityEdits().save(ActivityEditRow("garmin-2", """{"title":"Vyjížďka s Honzou"}""", false))
        assertTrue(db.activities().trackStored("garmin-1")!!.json.startsWith("gz1:"), "dlouhá trasa je v databázi komprimovaná")

        BackupPlans.seedPlan(db, "plan-a1b2c3d4", OLD_IDENTITY, revisions = 3)
        BackupPlans.seedPlan(db, "plan-zzzz0000", OLD_IDENTITY, revisions = 1)
        db.plans().putTemplate(TemplateRow("tpl-1", "Intervaly 6x800 m", """{"nodes":[],"note":"šablona"}"""))
        val export = ExportRecord("exp-1", "plan-a1b2c3d4", 3, "sw-2", "2026-12-15", garminWorkoutId = "998877")
        db.plans().putExport(ExportRow(export.exportId, export.planId, export.scheduledWorkoutId, Wire.json.encodeToString(ExportRecord.serializer(), export)))

        BackupContent.preferenceKeys.forEachIndexed { i, key -> db.settings().put(SettingRow(key, "value-$i")) }
        Settings(db).privacyZones = listOf(PrivacyZone(50.0875, 14.4213, 300.0), PrivacyZone(49.19, 16.61, 150.0))
        // Časové pásmo se zálohuje jen jako výslovná volba pevného pásma.
        Settings(db).fixZone("Asia/Tokyo")
    }

    @Test
    fun `every column of every exported table survives the round trip to a new phone`(): Unit = withJdbcRoomDb { src ->
        seedEverything(src)
        val expected = dump(src)
        assertEquals(BackupContent.exportedTables.keys, expected.keys, "test musí porovnat každou zálohovanou tabulku")
        expected.forEach { (table, rows) -> assertTrue(rows.isNotEmpty(), "tabulka $table je v testu prázdná") }

        val blob = service(src, OLD_IDENTITY).export(pass)

        withJdbcRoomDb { dst ->
            val summary = service(dst).restoreBlob(blob)
            val actual = dump(dst)
            for ((table, rows) in expected) assertEquals(rows, actual[table], "tabulka $table se po obnově liší")
            assertEquals(0, summary.skipped)
            assertEquals(4, summary.observations)
            assertEquals(2, summary.exclusions)
            assertEquals(2, summary.activities)
            assertEquals(2, summary.tracks)
            assertEquals(4, summary.planRevisions)
        }
    }

    @Test
    fun `a deleted activity stays deleted after a restore and the backup never deletes it in Garmin`(): Unit = withJdbcRoomDb { src ->
        seedEverything(src)
        val before = service(src, OLD_IDENTITY).export(pass)
        DeletedActivities.delete(RoomActivityStore(src), "garmin-2", inGarmin = true, NOW)
        val after = service(src, OLD_IDENTITY).export(pass)

        service(src, OLD_IDENTITY).restoreBlob(before)
        assertEquals(listOf("garmin-1"), src.activities().allIds(), "an older backup does not bring it back")

        withJdbcRoomDb { dst ->
            service(dst).restoreBlob(after)
            assertEquals(listOf("garmin-1"), dst.activities().allIds())
            assertEquals(GarminDeletion.NO, DeletedActivities.of(dst.activityEdits().get("garmin-2"))?.garmin)
            assertTrue("garmin-2" !in dst.activityEdits().waitingIds())
            assertTrue(DeletedActivities.restore(RoomActivityStore(dst, guarded = false), "garmin-2"))
        }
    }

    @Test
    fun `every table and column of the database is either exported in full or excluded on purpose`() {
        val dir = File("schemas/app.pulse4.android.data.AppDatabase")
        val latest = requireNotNull(dir.listFiles { f -> f.name.endsWith(".json") }?.maxByOrNull { it.nameWithoutExtension.toInt() }) { "schéma Room nenalezeno v ${dir.absolutePath}" }
        val entities = Json.parseToJsonElement(latest.readText()).jsonObject.getValue("database").jsonObject.getValue("entities").jsonArray
        val schema = entities.associate { e ->
            e.jsonObject.getValue("tableName").jsonPrimitive.content to
                e.jsonObject.getValue("fields").jsonArray.map { it.jsonObject.getValue("columnName").jsonPrimitive.content }.toSet()
        }
        val unclassified = schema.keys - BackupContent.exportedTables.keys - BackupContent.excludedTables.keys
        assertTrue(
            unclassified.isEmpty(),
            "Nové tabulky $unclassified (schéma ${latest.name}) nejsou zařazené: přidejte je do BackupContent.exportedTables (i s řádkem a obnovou), nebo s důvodem do excludedTables.",
        )
        assertTrue((BackupContent.exportedTables.keys intersect BackupContent.excludedTables.keys).isEmpty())
        assertEquals(schema.keys, BackupContent.exportedTables.keys + BackupContent.excludedTables.keys, "seznam obsahuje tabulku, která ve schématu není")
        for ((table, line) in BackupContent.exportedTables) {
            assertEquals(
                schema.getValue(table), line.elementNames.toSet(),
                "Sloupce tabulky $table se liší od řádku zálohy: nový sloupec přidejte do řádku v BackupContent.kt (s výchozí hodnotou kvůli starším zálohám).",
            )
        }
    }

    @Test
    fun `backup round trip keeps observation origin - morning HRV details, ECG signal, segmental body composition`(): Unit =
        withJdbcRoomDb { src ->
            val hrvOrigin = "ble-hrs;device=Polar H10;meanHr=52.1;sdnn=71.0;pnn50=0.410;artifacts=0.010;beats=160;durationS=180"
            val ecgOrigin = "withings:ecg:sig=987654:afib=1:hr=88"
            val segOrigin = "withings:measure|segm:2=3.10,3=3.05,12=27.40,10=9.80,11=9.75"
            src.observations().upsert(
                listOf(
                    obs("hrv-1", "HRV_MORNING", 62.3, provider = "BLE_HEART_RATE", origin = hrvOrigin),
                    obs("ecg-1", "ECG_AFIB", 1.0, origin = ecgOrigin),
                    obs("muscle-1", "MUSCLE_MASS", 52.6, origin = segOrigin),
                ),
            )
            val blob = service(src).export(pass)
            withJdbcRoomDb { dst ->
                service(dst).restoreBlob(blob)
                val restored = dst.observations().byIds(listOf("hrv-1", "ecg-1", "muscle-1")).associateBy { it.id }
                assertEquals(3, restored.size, "all three rows are restored")
                assertEquals(
                    mapOf("hrv-1" to hrvOrigin, "ecg-1" to ecgOrigin, "muscle-1" to segOrigin),
                    restored.mapValues { it.value.origin },
                )
                assertEquals(MorningHrvRecord.parseOrigin(hrvOrigin), MorningHrvRecord.parseOrigin(restored.getValue("hrv-1").origin))
                assertNotNull(MorningHrvRecord.parseOrigin(restored.getValue("hrv-1").origin), "podrobnosti ranního HRV jdou po obnově přečíst")
            }
        }

    @Test
    fun `a weighing marked as not mine stays excluded after restoring the backup on a new phone`(): Unit = withJdbcRoomDb { src ->
        src.observations().upsert(listOf(obs("w-me", "WEIGHT", 81.2), obs("w-child", "WEIGHT", 24.6)))
        // WithingsService.markWrong(): vyloučení + měkké smazání; vyloučení brání dalšímu importu měření vrátit.
        src.runInTransaction {
            src.exclusions().put(ExcludedRow("w-child", NOW))
            src.observations().markDeleted(listOf("w-child"))
        }
        val blob = service(src).export(pass)
        withJdbcRoomDb { dst ->
            service(dst).restoreBlob(blob)
            assertEquals(1, dst.exclusions().count("w-child"), "vyloučení se musí přenést, jinak první import z Withings vážení dítěte vrátí")
            assertTrue(dst.observations().byIds(listOf("w-child")).single().deleted, "smazaný řádek se přenáší jako smazaný")
            assertEquals(listOf("w-me"), dst.observations().forRange("0000-01-01", "9999-12-31").map { it.id })
        }
    }

    @Test
    fun `backup round trip to a new phone keeps everything the user can see and leaves circles to be set up again`() {
        val ecgOrigin = "withings:ecg:sig=4242:afib=1:hr=71"
        val segOrigin = "withings:12345|segm:1=3.1,2=3.0,3=24.5,4=9.8,5=9.9|segf:1=0.9,2=0.9,3=8.1,4=2.2,5=2.3"
        val blob = withJdbcRoomDb { src ->
            src.observations().upsert(
                listOf(
                    ObservationRow("ecg-1", "WITHINGS_API", "123", "4242", "ECG_AFIB", 1_000L, null, 1.0, "Europe/Prague", "2026-12-01", "OK", 1, false, origin = ecgOrigin),
                    ObservationRow("musc-1", "WITHINGS_API", "123", "g1", "MUSCLE_MASS", 2_000L, null, 55.2, "Europe/Prague", "2026-12-02", "OK", 1, false, origin = segOrigin),
                    // Vážení označené jako chybné (dítě na váze rodiče): měkce smazaný řádek + vyloučení.
                    ObservationRow("w-guest", "WITHINGS_API", "123", "g2", "WEIGHT", 3_000L, null, 24.0, "Europe/Prague", "2026-12-03", "OK", 1, true),
                ),
            )
            src.exclusions().put(ExcludedRow("w-guest", 3_500L))
            src.plans().putTemplate(TemplateRow("tpl-1", "Intervaly 6x400", "{}"))
            src.grants().upsertGroup(GroupRow("circle-1", 3L, "{}"))
            service(src).export(pass)
        }

        withJdbcRoomDb { dst ->
            service(dst).restoreBlob(blob)
            val restored = dst.observations().byIds(listOf("ecg-1", "musc-1", "w-guest")).associateBy { it.id }
            assertEquals(ecgOrigin, restored["ecg-1"]?.origin, "ECG origin (signal id / AFib flag / HR)")
            assertEquals(segOrigin, restored["musc-1"]?.origin, "segmental body composition in origin")
            assertEquals(1, dst.exclusions().count("w-guest"), "'wrong measurement' exclusion (re-import revives the weighing)")
            assertEquals(true, restored["w-guest"]?.deleted)
            assertNotNull(dst.plans().template("tpl-1"), "workout template")
            // Kruhy jsou vázané na identity členů, proto se záměrně nepřenášejí; text karty zálohy to říká.
            assertTrue(dst.grants().groupsNow().isEmpty(), "kruhy se po obnově zakládají znovu")
            assertTrue("grp" in BackupContent.excludedTables)
        }
    }

    @Test
    fun `backup carries the settings its description promises - privacy zones, profile, workout templates`(): Unit =
        withJdbcRoomDb { src ->
            val s = Settings(src)
            s.privacyZones = listOf(PrivacyZone(50.0875, 14.4213, 300.0))
            // Zóna se ukládá s tajným posunem skryté oblasti; ten se s místem přenáší, aby se mezi telefony nezměnil.
            val zones = s.privacyZones
            assertTrue(zones.single().isCloaked)
            s.displayName = "Jana"
            s.weightFilterMinKg = 52.5
            src.plans().putTemplate(TemplateRow("tpl-1", "Intervaly 6x800 m", "{}"))
            val svc = service(src)
            val entries = svc.open(svc.export(pass), pass)
            withJdbcRoomDb { dst ->
                service(dst).restore(entries)
                val d = Settings(dst)
                assertEquals(zones, d.privacyZones, "privacyZones (home hiding for shared GPS tracks) včetně tajného posunu")
                assertEquals(
                    listOf(PrivacyZone(50.0875, 14.4213, 300.0)),
                    d.privacyZones.map { it.copy(shiftNorthM = null, shiftEastM = null, radiusScale = null) },
                )
                assertEquals("Jana", d.displayName)
                assertEquals(52.5, d.weightFilterMinKg)
                assertNotNull(dst.plans().template("tpl-1"), "workout_template; archive entries = ${entries.keys}")
            }
        }

    @Test
    fun `backup never carries age consent tokens device pairing or migration state`(): Unit = withJdbcRoomDb { src ->
        val secretLooking = listOf(
            "ageProfile.v2", "consent.grandfatheredGrantIds", "migration.lxmf_identity_v1", "hcToken", "ble.hr.address",
            "childRecipientIdentity", "acceptWeightFromParent", "gatewayHost", "connection.relayServers", "connection.mailboxes",
            "connection.contactMailboxes", "mapStyleUrl", "withings.web.session", "map.esri.key",
            // Stav a volby vázané na zařízení, které přibyly s dalšími opravami: věk, zrušené živé doručování, síť, mapa,
            // evidence sdílení a mazání, účet Garmin, kurzory a příznaky.
            "age.birthDate", "age.birthDateCorrections", "liveDelivery.enabled", "liveDelivery.legacyNotice", "networkMode",
            "mapProvider", "share.planner.state", "share.pendingContactRemovals", "share.recipientSilence", "erasure.state",
            "garmin.accountFingerprint", "garmin.accountChangePending", "consent.legacyCircleBindings", "hcImportVersion", "hcTokenTypes", "hcDaily",
            "migration.garmin_night_key_v1", "migration.body_battery_day_peak_v1", "perm.unusedApp.asked", "update.declinedVersionCode",
        )
        // Pásmo, které jen kopíruje telefon, patří k zařízení: klíč je povolený jen pro výslovně zafixované pásmo.
        val phoneZone = listOf("zoneId")
        (secretLooking + phoneZone).forEach { src.settings().put(SettingRow(it, "MUST-NOT-LEAVE-$it")) }
        src.settings().put(SettingRow("displayName", "Jana"))
        val svc = service(src, OLD_IDENTITY)
        val entries = svc.open(svc.export(pass), pass)
        val all = entries.values.joinToString("\n") { String(it) }
        assertFalse(all.contains("MUST-NOT-LEAVE"), "do zálohy se dostalo nastavení mimo povolený seznam")
        assertTrue(all.contains("Jana"))
        assertTrue(secretLooking.none { it in BackupContent.preferenceKeys })
    }

    private enum class Shape(val label: String, val stepS: Int, val dynamics: Boolean) {
        GPS_1S("1 s recording, GPS + HR + cadence (8 fields)", 1, false),
        GPS_1S_DYNAMICS("1 s recording with power and running dynamics (14 fields)", 1, true),
        GPS_SMART("smart recording (one point per ~4 s), 8 fields", 4, false),
    }

    /** Hodina bodů trasy ve tvaru, jaký dává FitImporter (plná přesnost souřadnic, Float rozšířený na Double). */
    private fun oneHourTrack(start: Long, shape: Shape): List<TrackPoint> {
        val semi = 180.0 / 2147483648.0
        return (0 until 3_600 step shape.stepS).map { i ->
            TrackPoint(
                tMs = start + i * 1_000L,
                lat = (597_563_211 + i * 147) * semi,
                lon = (172_046_873 + i * 211) * semi,
                elevationM = (251.4f + (i % 97) * 0.2f).toDouble(),
                heartRate = 120 + i % 50,
                speedMps = (3.0f + (i % 13) * 0.037f).toDouble(),
                cadence = 82 + i % 7,
                powerW = if (shape.dynamics) 280 + i % 40 else null,
                distanceM = (i * 3.28f).toDouble(),
                strideLengthM = if (shape.dynamics) (1_100 + i % 90).toFloat().toDouble() / 1000.0 else null,
                verticalOscillationCm = if (shape.dynamics) (85.5f + i % 20).toDouble() / 10.0 else null,
                verticalRatioPct = if (shape.dynamics) (7.5f + (i % 10) * 0.07f).toDouble() else null,
                groundContactTimeMs = if (shape.dynamics) (240f + i % 30).toDouble() else null,
                groundContactBalancePct = if (shape.dynamics) (49.5f + (i % 10) * 0.13f).toDouble() else null,
            )
        }
    }

    private class Measured(val backupBytesPerHour: Long, val storedCharsPerHour: Long, val plainCharsPerHour: Long)

    private fun measure(shape: Shape): Measured {
        fun backupSize(activities: Int): Triple<Int, Long, Long> = withJdbcRoomDb { db ->
            var stored = 0L
            var plain = 0L
            for (a in 0 until activities) {
                val start = NOW + a * 86_400_000L
                val act = activity("garmin-$a", start)
                db.putActivity(act)
                val json = Wire.json.encodeToString(trackSerializer, oneHourTrack(start, shape))
                db.activities().upsertTrack(TrackRow(act.id, json))
                stored += db.activities().trackStored(act.id)!!.json.length
                plain += json.length
            }
            Triple(service(db).export(pass).size, stored, plain)
        }
        val (two, _, _) = backupSize(2)
        val (four, storedFour, plainFour) = backupSize(4)
        return Measured((four - two) / 2L, storedFour / 4L, plainFour / 4L)
    }

    /**
     * G-03: trasy se do zálohy ukládají komprimované (dříve nekomprimovaný JSON: 650 až 1250 KiB za hodinu záznamu,
     * takže rok tréninku přesáhl tehdejší strop obnovy 64 MiB). Obnova už žádný strop velikosti nemá.
     */
    @Test
    fun `one year of three hours of GPS activity per week fits in a backup that can be restored`() {
        val hoursPerYear = 3 * 52
        val formerRestoreCap = 64L * 1024 * 1024
        for (shape in Shape.entries) {
            val m = measure(shape)
            val year = m.backupBytesPerHour * hoursPerYear
            val report = "${shape.label}: ${m.backupBytesPerHour / 1024} KiB per recorded hour in the backup, " +
                "${m.storedCharsPerHour / 1024} KiB as stored gz1 in the database, ${m.plainCharsPerHour / 1024} KiB as plain JSON; " +
                "$hoursPerYear h -> ${year / (1024 * 1024)} MiB"
            assertTrue(m.backupBytesPerHour <= m.storedCharsPerHour, "záloha nesmí trasu zvětšit proti uložené podobě: $report")
            assertTrue(m.backupBytesPerHour * 3 < m.plainCharsPerHour, "trasa je v záloze komprimovaná: $report")
            assertTrue(year < formerRestoreCap / 2, "rok tréninku je hluboko pod dřívějším stropem obnovy: $report")
        }
    }

    @Test
    fun `tracks restored from a backup can be read back point for point`(): Unit = withJdbcRoomDb { src ->
        val act = activity("garmin-1")
        src.putActivity(act)
        val track = oneHourTrack(NOW, Shape.GPS_1S_DYNAMICS)
        src.activities().upsertTrack(TrackRow(act.id, Wire.json.encodeToString(trackSerializer, track)))
        val blob = service(src).export(pass)
        withJdbcRoomDb { dst ->
            service(dst).restoreBlob(blob)
            val restored = Wire.json.decodeFromString(trackSerializer, dst.activities().track(act.id)!!.json)
            assertEquals(track, restored)
            assertEquals(src.activities().trackStored(act.id), dst.activities().trackStored(act.id))
        }
    }
}

/** Plány pro testy zálohy. */
internal object BackupPlans {
    fun seedPlan(db: AppDatabase, planId: String, owner: String, revisions: Int) {
        var workouts = emptyList<app.pulse4.training.ScheduledWorkout>()
        for (n in 1..revisions) {
            if (n > 1) workouts = workouts + scheduled("sw-$n", owner)
            val rev = app.pulse4.training.PlanRevision(planId, owner, n.toLong(), if (n == 1) null else n - 1L, owner, NOW + n, workouts, setOf("sw-$n"))
            db.plans().insertRevision(PlanRevisionRow(planId, n.toLong(), Wire.json.encodeToString(app.pulse4.training.PlanRevision.serializer(), rev)))
        }
    }

    fun workout(id: String, owner: String) = app.pulse4.training.Workout(
        id = id,
        name = "Tempo",
        sport = Sport.RUNNING,
        nodes = listOf(
            app.pulse4.training.WorkoutNode.Step(
                app.pulse4.training.StepType.WORK,
                app.pulse4.training.DurationSpec.Time(1200),
                app.pulse4.training.TargetSpec.HeartRate(150, 165),
            ),
        ),
        ownerId = owner,
    )

    fun scheduled(id: String, owner: String, date: String = "2026-12-14") =
        app.pulse4.training.ScheduledWorkout(id, workout("w-$id", owner), owner, date)
}
