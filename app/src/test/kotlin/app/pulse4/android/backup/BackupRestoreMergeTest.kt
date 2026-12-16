package app.pulse4.android.backup

import app.pulse4.android.backup.BackupFixtures.MANIFEST_V2
import app.pulse4.android.backup.BackupFixtures.NOW
import app.pulse4.android.backup.BackupFixtures.activity
import app.pulse4.android.backup.BackupFixtures.activityJson
import app.pulse4.android.backup.BackupFixtures.archive
import app.pulse4.android.backup.BackupFixtures.legacyArchive
import app.pulse4.android.backup.BackupFixtures.obs
import app.pulse4.android.backup.BackupFixtures.pass
import app.pulse4.android.backup.BackupFixtures.putActivity
import app.pulse4.android.backup.BackupFixtures.restoreBlob
import app.pulse4.android.backup.BackupFixtures.service
import app.pulse4.android.backup.BackupFixtures.trackSerializer
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.ZoneMode
import app.pulse4.android.data.toRow
import app.pulse4.android.di.BackupContent
import app.pulse4.android.di.ContentMigration
import app.pulse4.android.di.SettingLine
import app.pulse4.android.withJdbcRoomDb
import app.pulse4.backup.BackupException
import app.pulse4.domain.Sport
import app.pulse4.domain.TrackPoint
import app.pulse4.sharing.PrivacyZone
import app.pulse4.sync.Wire
import java.io.ByteArrayInputStream
import java.util.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.builtins.ListSerializer

/**
 * Obnova do databáze, ve které už data jsou (Nastavení -> Obnovit ze souboru, obnovovací obrazovka): záloha smí jen
 * doplnit, co chybí. Nesmí vrátit smazané ani vyloučené měření, přepsat novější řádek ani smazat `origin` (G-02).
 */
class BackupRestoreMergeTest {
    private val hrvOrigin = "ble-hrs;device=Polar H10;meanHr=52.1;sdnn=71.0;pnn50=0.410;artifacts=0.010;beats=160;durationS=180"
    private val ecgOrigin = "withings:ecg:sig=987654:afib=1:hr=88"

    private fun allFlags(db: AppDatabase): Map<String, String> = db.settings().allNow().associate { it.key to it.value }

    @Test
    fun `restoring a backup into the database it came from keeps the origin of rows that are already there`(): Unit =
        withJdbcRoomDb { db ->
            db.observations().upsert(
                listOf(
                    obs("hrv-1", "HRV_MORNING", 62.3, "BLE_HEART_RATE", hrvOrigin),
                    obs("ecg-1", "ECG_AFIB", 1.0, "WITHINGS_API", ecgOrigin),
                ),
            )
            val svc = service(db)
            val before = db.backup().observationsAfter("", 100)
            val summary = svc.restoreBlob(svc.export(pass))
            assertEquals(before, db.backup().observationsAfter("", 100), "obnova čerstvé zálohy do téže databáze nesmí změnit nic")
            assertEquals(0, summary.restored)
            assertEquals(2, summary.alreadyPresent)
        }

    @Test
    fun `restoring a version 1 backup keeps the origin of rows that are already there`(): Unit = withJdbcRoomDb { db ->
        db.observations().upsert(listOf(obs("hrv-1", "HRV_MORNING", 62.3, "BLE_HEART_RATE", hrvOrigin), obs("ecg-1", "ECG_AFIB", 1.0, origin = ecgOrigin)))
        val olderBackup = legacyArchive(db)
        service(db).restoreBlob(olderBackup)
        val after = db.observations().byIds(listOf("hrv-1", "ecg-1")).associateBy { it.id }
        assertEquals(listOf(hrvOrigin, ecgOrigin), listOf(after.getValue("hrv-1").origin, after.getValue("ecg-1").origin))
    }

    @Test
    fun `restoring an older backup does not reactivate a weighing the user marked as not mine afterwards`(): Unit =
        withJdbcRoomDb { db ->
            db.observations().upsert(listOf(obs("w-child", "WEIGHT", 24.6)))
            val olderV2 = service(db).export(pass)
            val olderV1 = legacyArchive(db)
            db.runInTransaction {
                db.exclusions().put(ExcludedRow("w-child", NOW))
                db.observations().markDeleted(listOf("w-child"))
            }
            for (older in listOf(olderV2, olderV1)) {
                service(db).restoreBlob(older)
                assertTrue(db.observations().byIds(listOf("w-child")).single().deleted, "obnova nesmí vyloučené vážení vrátit do trendu")
                assertEquals(1, db.exclusions().count("w-child"))
            }
        }

    @Test
    fun `restore never un-deletes a locally deleted row and never overwrites a local value`(): Unit = withJdbcRoomDb { db ->
        db.observations().upsert(listOf(obs("m-1", "WEIGHT", 80.0, provider = "MANUAL"), obs("m-2", "WEIGHT", 81.0, provider = "MANUAL", origin = "manual")))
        val older = service(db).export(pass)
        // Po záloze: první měření uživatel smazal (bez vyloučení), druhé opravil.
        db.observations().markDeleted(listOf("m-1"))
        db.observations().upsert(listOf(obs("m-2", "WEIGHT", 79.5, provider = "MANUAL", origin = "manual;edited")))

        service(db).restoreBlob(older)

        val after = db.observations().byIds(listOf("m-1", "m-2")).associateBy { it.id }
        assertTrue(after.getValue("m-1").deleted, "smazaný řádek zůstává smazaný")
        assertEquals(79.5, after.getValue("m-2").value, "místní hodnota má přednost před zálohou")
        assertEquals("manual;edited", after.getValue("m-2").origin)
    }

    @Test
    fun `an exclusion from the backup also removes the measurement that a fresh import already brought`(): Unit =
        withJdbcRoomDb { src ->
            src.observations().upsert(listOf(obs("w-child", "WEIGHT", 24.6, deleted = true)))
            src.exclusions().put(ExcludedRow("w-child", NOW))
            val blob = service(src).export(pass)
            withJdbcRoomDb { dst ->
                // Nový telefon: uživatel připojil Withings dřív, než obnovil zálohu, a import vážení dítěte přinesl.
                dst.observations().upsert(listOf(obs("w-child", "WEIGHT", 24.6)))
                service(dst).restoreBlob(blob)
                assertTrue(dst.observations().byIds(listOf("w-child")).single().deleted)
                assertEquals(1, dst.exclusions().count("w-child"))
            }
        }

    @Test
    fun `backup fills an origin that an earlier lossy restore dropped but never replaces one`(): Unit = withJdbcRoomDb { src ->
        src.observations().upsert(listOf(obs("hrv-1", "HRV_MORNING", 62.3, "BLE_HEART_RATE", hrvOrigin), obs("ecg-1", "ECG_AFIB", 1.0, origin = ecgOrigin)))
        val blob = service(src).export(pass)
        withJdbcRoomDb { dst ->
            dst.observations().upsert(listOf(obs("hrv-1", "HRV_MORNING", 62.3, "BLE_HEART_RATE", origin = null), obs("ecg-1", "ECG_AFIB", 1.0, origin = "withings:ecg:sig=1:afib=0:hr=60")))
            service(dst).restoreBlob(blob)
            val after = dst.observations().byIds(listOf("hrv-1", "ecg-1")).associateBy { it.id }
            assertEquals(hrvOrigin, after.getValue("hrv-1").origin)
            assertEquals("withings:ecg:sig=1:afib=0:hr=60", after.getValue("ecg-1").origin)
        }
    }

    @Test
    fun `restore keeps a locally cleaned activity and its track instead of the older copy`(): Unit = withJdbcRoomDb { db ->
        val original = activity("garmin-1").copy(title = "Původní")
        db.putActivity(original)
        db.activities().upsertTrack(TrackRow("garmin-1", Wire.json.encodeToString(trackSerializer, listOf(TrackPoint(NOW, staminaPct = 55.0)))))
        val olderV2 = service(db).export(pass)
        val olderV1 = legacyArchive(db)
        val cleaned = original.copy(title = "Vyčištěná")
        db.putActivity(cleaned)
        db.activities().upsertTrack(TrackRow("garmin-1", Wire.json.encodeToString(trackSerializer, listOf(TrackPoint(NOW)))))

        for (older in listOf(olderV2, olderV1)) {
            val summary = service(db).restoreBlob(older)
            assertEquals(activityJson(cleaned), db.activities().get("garmin-1")?.json)
            assertNull(Wire.json.decodeFromString(trackSerializer, db.activities().track("garmin-1")!!.json).single().staminaPct)
            assertEquals(0, summary.activities + summary.tracks)
        }
    }

    @Test
    fun `version 1 backup is still restored on a new phone`(): Unit = withJdbcRoomDb { src ->
        src.observations().upsert(listOf(obs("w-1", "WEIGHT", 81.2), obs("w-2", "WEIGHT", 80.9), obs("w-gone", "WEIGHT", 70.0, deleted = true)))
        src.putActivity(activity("garmin-1"))
        val track = (0 until 400).map { TrackPoint(NOW + it * 1_000L, lat = 50.0 + it * 1e-5, lon = 14.0) }
        src.activities().upsertTrack(TrackRow("garmin-1", Wire.json.encodeToString(trackSerializer, track)))
        BackupPlans.seedPlan(src, "plan-a1b2c3d4", BackupFixtures.OLD_IDENTITY, revisions = 2)
        val blob = legacyArchive(src)

        withJdbcRoomDb { dst ->
            val svc = service(dst)
            val info = svc.inspect(ByteArrayInputStream(blob), pass)
            assertEquals(1, info.archiveVersion)
            val summary = svc.restoreBlob(blob)
            assertEquals(1, summary.archiveVersion)
            assertEquals(listOf("w-1", "w-2"), dst.backup().observationsAfter("", 100).map { it.id }, "verze 1 smazané řádky nenesla")
            assertEquals(src.activities().get("garmin-1"), dst.activities().get("garmin-1"))
            assertEquals(track, Wire.json.decodeFromString(trackSerializer, dst.activities().track("garmin-1")!!.json))
            assertTrue(dst.activities().trackStored("garmin-1")!!.json.startsWith("gz1:"), "trasa ze starší zálohy se ukládá komprimovaně")
            assertEquals(src.plans().allRevisions(), dst.plans().allRevisions())
            assertEquals(2 + 1 + 1 + 2, summary.restored)
        }
    }

    @Test
    fun `items this build cannot read are skipped and counted instead of aborting the whole restore`(): Unit = withJdbcRoomDb { db ->
        val good = Wire.json.encodeToString(app.pulse4.android.di.ObservationLine.serializer(), obs("ok-1", "WEIGHT", 80.0).toLine())
        val newerType = good.replace("ok-1", "new-type").replace("\"WEIGHT\"", "\"GLUCOSE_FROM_A_NEWER_BUILD\"")
        val newerProvider = good.replace("ok-1", "new-provider").replace("WITHINGS_API", "OURA_FROM_A_NEWER_BUILD")
        val rowing = activityJson(activity("garmin-rowing")).replace("\"RUNNING\"", "\"ROWING\"")
        val run = activity("garmin-run")
        fun activityLine(id: String, sport: String, json: String) =
            Wire.json.encodeToString(app.pulse4.android.di.ActivityLine.serializer(), run.toRow(json).copy(id = id, sport = sport).toLine())
        val blob = archive(
            BackupContent.MANIFEST to MANIFEST_V2,
            BackupContent.OBSERVATIONS to listOf(good, newerType, "{this is not json", newerProvider, "").joinToString("\n"),
            BackupContent.ACTIVITIES to listOf(activityLine("garmin-rowing", "ROWING", rowing), activityLine("garmin-run", "RUNNING", activityJson(run))).joinToString("\n"),
            BackupContent.TRACKS to listOf(
                """{"activityId":"garmin-run","json":"[]"}""",
                """{"activityId":"garmin-rowing","json":"[]"}""",
                """{"activityId":"garmin-run-2","json":"gz1:!!!not-base64"}""",
            ).joinToString("\n"),
        )

        val summary = service(db).restoreBlob(blob)

        assertEquals(listOf("ok-1"), db.backup().observationsAfter("", 100).map { it.id })
        assertEquals(listOf("garmin-run"), db.backup().activitiesAfter("", 100).map { it.id })
        assertEquals(listOf("garmin-run"), db.backup().trackIdsAfter("", 100))
        assertEquals(3 + 1 + 2, summary.skipped, "3 měření, 1 aktivita a 2 trasy, které tato verze neumí přečíst")
        assertEquals(3, summary.restored)
    }

    private fun app.pulse4.android.data.ObservationRow.toLine() = app.pulse4.android.di.ObservationLine(
        id, provider, accountId, externalId, type, startUtcMs, endUtcMs, value, zoneId, localDate, quality, sourceVersion, deleted, origin,
    )

    private fun app.pulse4.android.data.ActivityRow.toLine() = app.pulse4.android.di.ActivityLine(
        id, startUtcMs, sport, json, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal,
        aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId,
    )

    @Test
    fun `unknown entries and manifest fields from a later version are ignored so an identity section can be added`(): Unit =
        withJdbcRoomDb { db ->
            val line = Wire.json.encodeToString(app.pulse4.android.di.ObservationLine.serializer(), obs("ok-1", "WEIGHT", 80.0).toLine())
            val blob = archive(
                BackupContent.MANIFEST to """{"app":"pulse4","format":2,"schema":7,"minReaderSchema":1,"identity":{"kind":"reticulum","wrapped":"..."},"future":[1,2]}""",
                "identity.bin" to "opaque bytes of a later version",
                BackupContent.OBSERVATIONS to line.dropLast(1) + ""","addedLater":true}""",
                "sleep-stages.jsonl" to """{"id":"x"}""",
            )
            val summary = service(db).restoreBlob(blob)
            assertEquals(1, summary.observations)
            assertEquals(0, summary.skipped)
        }

    @Test
    fun `backup that needs a newer app is refused before anything is written`(): Unit = withJdbcRoomDb { db ->
        val line = Wire.json.encodeToString(app.pulse4.android.di.ObservationLine.serializer(), obs("ok-1", "WEIGHT", 80.0).toLine())
        val newer = archive(BackupContent.MANIFEST to """{"app":"pulse4","format":2,"schema":9,"minReaderSchema":9}""", BackupContent.OBSERVATIONS to line)
        val e = assertFailsWith<BackupException> { service(db).restoreBlob(newer) }
        assertTrue(e.message.orEmpty().contains("novější verze"), e.message)
        assertEquals(0, db.backup().observationCount())

        val noManifest = archive(BackupContent.OBSERVATIONS to line)
        assertFailsWith<BackupException> { service(db).restoreBlob(noManifest) }
        val foreign = archive(BackupContent.MANIFEST to """{"app":"someone-else","format":2}""")
        assertFailsWith<BackupException> { service(db).restoreBlob(foreign) }
        assertEquals(0, db.backup().observationCount())
    }

    @Test
    fun `failure in the middle of a restore leaves the database untouched`(): Unit = withJdbcRoomDb { db ->
        db.observations().upsert(listOf(obs("local-1", "WEIGHT", 80.0)))
        val src = withJdbcRoomDb { other ->
            other.observations().upsert((1..50).map { obs("o-$it", "WEIGHT", 70.0 + it) })
            service(other).export(pass)
        }
        val truncated = src.copyOf(src.size - 40)
        assertFailsWith<BackupException> { service(db).restoreBlob(truncated) }
        assertFailsWith<BackupException> { service(db).restoreBlob(src, "wrong passphrase 123".toCharArray()) }
        assertEquals(listOf("local-1"), db.backup().observationsAfter("", 100).map { it.id })
    }

    @Test
    fun `restore applies only allow-listed settings so an archive cannot change age consent or secrets`(): Unit = withJdbcRoomDb { db ->
        db.settings().put(SettingRow("ageProfile.v2", "LOCAL-AGE"))
        val blob = archive(
            BackupContent.MANIFEST to MANIFEST_V2,
            BackupContent.PREFERENCES to listOf(
                """{"key":"ageProfile.v2","value":"{\"state\":\"ADULT\"}"}""",
                """{"key":"consent.guardianLinkEverVerified","value":"false"}""",
                """{"key":"migration.guardian_consent_v1","value":"1"}""",
                """{"key":"acceptWeightFromParent","value":"true"}""",
                """{"key":"training.ownPlanId","value":"plan-evil"}""",
                """{"key":"displayName","value":"Jana"}""",
            ).joinToString("\n"),
        )
        val summary = service(db).restoreBlob(blob)
        assertEquals(mapOf("ageProfile.v2" to "LOCAL-AGE", "displayName" to "Jana"), allFlags(db))
        assertEquals(1, summary.preferences)
        assertEquals(5, summary.skipped)
    }

    @Test
    fun `settings already chosen on this phone win and privacy zones are united`(): Unit = withJdbcRoomDb { src ->
        val home = PrivacyZone(50.0875, 14.4213, 300.0)
        val work = PrivacyZone(49.19, 16.61, 150.0)
        Settings(src).apply { privacyZones = listOf(home); displayName = "Jana"; weightFilterMinKg = 50.0 }
        // Zóny se ukládají s tajným posunem skryté oblasti; sjednocení ho nesmí změnit ani jedné.
        val homeStored = Settings(src).privacyZones.single()
        val blob = service(src).export(pass)
        withJdbcRoomDb { dst ->
            Settings(dst).apply { privacyZones = listOf(work); displayName = "Honza" }
            val workStored = Settings(dst).privacyZones.single()
            val summary = service(dst).restoreBlob(blob)
            val after = Settings(dst)
            assertEquals(listOf(workStored, homeStored), after.privacyZones, "žádná zóna soukromí se obnovou neztratí")
            assertEquals(listOf(work, home), after.privacyZones.map(::place))
            assertEquals("Honza", after.displayName)
            assertEquals(50.0, after.weightFilterMinKg, "co v telefonu nastavené není, doplní záloha")
            assertEquals(2, summary.preferences)
            // Opakovaná obnova už nic nemění.
            assertEquals(0, service(dst).restoreBlob(blob).preferences)
            assertEquals(listOf(workStored, homeStored), Settings(dst).privacyZones)
        }
    }

    private fun place(zone: PrivacyZone) = PrivacyZone(zone.lat, zone.lon, zone.radiusM)

    private fun zonesArchive(vararg zones: PrivacyZone): ByteArray {
        val value = Wire.json.encodeToString(ListSerializer(PrivacyZone.serializer()), zones.toList())
        val line = BackupContent.json.encodeToString(SettingLine.serializer(), SettingLine(BackupContent.PRIVACY_ZONES, value))
        return archive(BackupContent.MANIFEST to MANIFEST_V2, BackupContent.PREFERENCES to line)
    }

    @Test
    fun `the same place stays one privacy zone and keeps the secret shift this phone already shares with`(): Unit = withJdbcRoomDb { dst ->
        val home = PrivacyZone(50.0875, 14.4213, 300.0)
        Settings(dst).privacyZones = listOf(home)
        val local = Settings(dst).privacyZones.single()
        val otherShift = home.copy(shiftNorthM = -local.shiftNorthM!!, shiftEastM = -local.shiftEastM!!, radiusScale = 1.4)

        // Starší záloha bez posunu i záloha jiného telefonu s jiným posunem: místo je pořád jedna zóna s místním posunem.
        assertEquals(0, service(dst).restoreBlob(zonesArchive(home)).preferences)
        assertEquals(0, service(dst).restoreBlob(zonesArchive(otherShift)).preferences)
        assertEquals(listOf(local), Settings(dst).privacyZones, "dva posuny téhož místa by prozradily jeho střed přesněji")
    }

    @Test
    fun `a zone that has no secret shift yet takes the one from the backup instead of rolling a new one`(): Unit = withJdbcRoomDb { dst ->
        val home = PrivacyZone(50.0875, 14.4213, 300.0)
        val work = PrivacyZone(49.19, 16.61, 150.0)
        // Zóna uložená starší verzí aplikace: bez posunu, dokud ji tato verze poprvé nepřečte.
        dst.settings().put(SettingRow(BackupContent.PRIVACY_ZONES, Wire.json.encodeToString(ListSerializer(PrivacyZone.serializer()), listOf(home))))
        val fromOldPhone = listOf(home.copy(shiftNorthM = 120.0, shiftEastM = -60.0, radiusScale = 1.3), work.copy(shiftNorthM = 40.0, shiftEastM = 55.0, radiusScale = 1.5))

        assertEquals(1, service(dst).restoreBlob(zonesArchive(*fromOldPhone.toTypedArray())).preferences)
        assertEquals(fromOldPhone, Settings(dst).privacyZones, "posun ze starého telefonu platí dál, aby se sdílené trasy ořezávaly stejně")
    }

    private fun withPhoneZone(id: String, block: () -> Unit) {
        val original = TimeZone.getDefault()
        try {
            TimeZone.setDefault(TimeZone.getTimeZone(id))
            block()
        } finally {
            TimeZone.setDefault(original)
        }
    }

    private fun fixedZoneBackup(zone: String): ByteArray = withJdbcRoomDb { src ->
        Settings(src).fixZone(zone)
        service(src).export(pass)
    }

    @Test
    fun `a time zone fixed on the old phone is restored on a new phone that has not chosen one`(): Unit = withPhoneZone("Europe/Prague") {
        val blob = fixedZoneBackup("Asia/Tokyo")
        withJdbcRoomDb { dst ->
            // Nový telefon po prvním spuštění: aplikace už pásmo četla, uživatel ho ale nevolil.
            val running = Settings(dst)
            assertEquals("Europe/Prague", running.zoneId)
            assertEquals(ZoneMode.FOLLOW_PHONE, running.zoneMode)

            assertEquals(1, service(dst).restoreBlob(blob).preferences)
            running.reloadFromDb()
            assertEquals(ZoneMode.FIXED, running.zoneMode)
            assertEquals("Asia/Tokyo", running.zoneId)
            assertEquals("Asia/Tokyo", running.zoneIdFlow.value, "obrazovky dostanou obnovené pásmo hned")
            assertEquals("Asia/Tokyo", Settings(dst).zoneId, "i po restartu aplikace")
        }
    }

    @Test
    fun `a zone choice already made on this phone wins over the fixed zone from the backup`(): Unit = withPhoneZone("Europe/Prague") {
        val blob = fixedZoneBackup("Asia/Tokyo")
        withJdbcRoomDb { dst ->
            Settings(dst).zoneMode = ZoneMode.FOLLOW_PHONE
            val summary = service(dst).restoreBlob(blob)
            assertEquals(0, summary.preferences)
            assertEquals(ZoneMode.FOLLOW_PHONE, Settings(dst).zoneMode)
            assertEquals("Europe/Prague", Settings(dst).zoneId)
            assertNull(dst.settings().get(BackupContent.FIXED_ZONE), "pásmo ze zálohy se neuloží ani napůl")
        }
        withJdbcRoomDb { dst ->
            Settings(dst).fixZone("Europe/London")
            service(dst).restoreBlob(blob)
            assertEquals("Europe/London", Settings(dst).zoneId)
        }
        withJdbcRoomDb { dst ->
            // Starší instalace s uloženým pásmem telefonu: režim „podle telefonu“ je její stav, záloha ho nemění.
            dst.settings().put(SettingRow(BackupContent.FIXED_ZONE, "Europe/Prague"))
            assertEquals(ZoneMode.FOLLOW_PHONE, Settings(dst).zoneMode)
            service(dst).restoreBlob(blob)
            assertEquals(ZoneMode.FOLLOW_PHONE, Settings(dst).zoneMode)
            assertEquals("Europe/Prague", Settings(dst).zoneId)
        }
    }

    @Test
    fun `the zone of a phone that follows its own clock never leaves it and an archive cannot fix a zone by halves`(): Unit =
        withPhoneZone("Europe/Prague") {
            withJdbcRoomDb { src ->
                // Starší instalace: pásmo telefonu je uložené, režim se odvodí jako „podle telefonu“.
                src.settings().put(SettingRow(BackupContent.FIXED_ZONE, "Europe/Prague"))
                assertEquals(ZoneMode.FOLLOW_PHONE, Settings(src).zoneMode)
                val svc = service(src)
                val preferences = String(svc.open(svc.export(pass), pass).getValue(BackupContent.PREFERENCES))
                assertTrue("Europe/Prague" !in preferences && BackupContent.ZONE_MODE !in preferences, preferences)
            }
            fun restored(vararg lines: SettingLine): Pair<Int, Map<String, String>> = withJdbcRoomDb { dst ->
                val text = lines.joinToString("\n") { BackupContent.json.encodeToString(SettingLine.serializer(), it) }
                val summary = service(dst).restoreBlob(archive(BackupContent.MANIFEST to MANIFEST_V2, BackupContent.PREFERENCES to text))
                summary.skipped to allFlags(dst)
            }
            // Pásmo bez režimu, režim bez pásma, neplatné pásmo: nic z toho se neuloží.
            assertEquals(1 to emptyMap(), restored(SettingLine(BackupContent.FIXED_ZONE, "Asia/Tokyo")))
            assertEquals(1 to emptyMap(), restored(SettingLine(BackupContent.ZONE_MODE, "FIXED")))
            assertEquals(1 to emptyMap(), restored(SettingLine(BackupContent.ZONE_MODE, "FIXED"), SettingLine(BackupContent.FIXED_ZONE, "Nowhere/Nothing")))
            assertEquals(1 to emptyMap(), restored(SettingLine(BackupContent.ZONE_MODE, "FOLLOW_PHONE"), SettingLine(BackupContent.FIXED_ZONE, "Asia/Tokyo")))
        }

    @Test
    fun `weighings confirmed as mine and hidden Health Connect apps come along and are united with this phone's decisions`(): Unit =
        withJdbcRoomDb { src ->
            Settings(src).apply {
                confirmedWeighings = listOf("wg-old-1", "wg-both")
                healthConnectHiddenOrigins = setOf("com.example.scale")
            }
            val blob = service(src).export(pass)
            withJdbcRoomDb { fresh ->
                service(fresh).restoreBlob(blob)
                assertEquals(listOf("wg-old-1", "wg-both"), Settings(fresh).confirmedWeighings, "jinak by první import vážení vrátil mezi nejednoznačná")
                assertEquals(setOf("com.example.scale"), Settings(fresh).healthConnectHiddenOrigins)
            }
            withJdbcRoomDb { used ->
                Settings(used).apply {
                    confirmedWeighings = listOf("wg-both", "wg-new-1")
                    healthConnectHiddenOrigins = setOf("com.example.other")
                }
                val summary = service(used).restoreBlob(blob)
                // Místní rozhodnutí jsou novější, proto zůstávají na konci seznamu (ten se zkracuje od začátku).
                assertEquals(listOf("wg-old-1", "wg-both", "wg-new-1"), Settings(used).confirmedWeighings)
                assertEquals(setOf("com.example.other"), Settings(used).healthConnectHiddenOrigins, "volba v tomto telefonu má přednost")
                assertEquals(1, summary.preferences)
                assertEquals(0, service(used).restoreBlob(blob).preferences)
            }
        }

    @Test
    fun `one-off data repairs run again over rows restored from a backup made before them`(): Unit = withJdbcRoomDb { src ->
        src.observations().upsert(listOf(obs("o-1", "BODY_BATTERY", 55.0, provider = "GARMIN_PERSONAL")))
        src.putActivity(activity("garmin-1", sport = Sport.RUNNING))
        val beforeRepairs = service(src).export(pass)
        val legacy = legacyArchive(src)
        ContentMigration.entries.forEach { m -> src.settings().put(SettingRow(m.flag, m.doneValue ?: "1")) }
        val afterRepairs = service(src).export(pass)

        fun restoredFlags(blob: ByteArray): Map<String, String> = withJdbcRoomDb { dst ->
            // Nový telefon: opravy nad prázdnou databází už "proběhly" a nastavily si příznak hotovo.
            ContentMigration.entries.forEach { m -> m.keys.forEach { dst.settings().put(SettingRow(it, "true")) } }
            dst.settings().put(SettingRow("migration.lxmf_identity_v1", "1"))
            service(dst).restoreBlob(blob)
            allFlags(dst).filterKeys { it.startsWith("migration.") }
        }

        val unrelated = mapOf("migration.lxmf_identity_v1" to "1")
        assertEquals(unrelated, restoredFlags(beforeRepairs), "záloha z doby před opravami: všechny opravy obsahu musí proběhnout znovu")
        assertEquals(unrelated, restoredFlags(legacy), "záloha verze 1 o opravách nic neříká: proběhnou znovu")
        val kept = restoredFlags(afterRepairs)
        assertTrue(ContentMigration.entries.all { kept[it.flag] == "true" }, "záloha už opravená data nese: příznaky zůstávají ($kept)")
    }

    @Test
    fun `restore that adds nothing does not re-arm any data repair`(): Unit = withJdbcRoomDb { db ->
        db.observations().upsert(listOf(obs("o-1", "WEIGHT", 80.0)))
        db.putActivity(activity("garmin-1"))
        val blob = legacyArchive(db)
        ContentMigration.entries.forEach { m -> db.settings().put(SettingRow(m.flag, "true")) }
        service(db).restoreBlob(blob)
        assertTrue(ContentMigration.entries.all { db.settings().get(it.flag) == "true" })
    }
}
