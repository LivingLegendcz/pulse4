package app.pulse4.android.backup

import androidx.room.useReaderConnection
import app.pulse4.android.backup.BackupFixtures.FAST_ITERATIONS
import app.pulse4.android.backup.BackupFixtures.NOW
import app.pulse4.android.backup.BackupFixtures.obs
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.data.ContactRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.di.BackupContent
import app.pulse4.android.di.BackupController
import app.pulse4.android.di.BackupDocuments
import app.pulse4.android.di.BackupOutcome
import app.pulse4.android.di.BackupProblem
import app.pulse4.android.di.BackupService
import app.pulse4.android.di.HandoverCheck
import app.pulse4.android.di.IdentityBackupContent
import app.pulse4.android.di.IdentityExport
import app.pulse4.android.di.IdentityHandoverControl
import app.pulse4.android.di.IdentityKeys
import app.pulse4.android.di.IdentityRemap
import app.pulse4.android.di.IdentityTakeover
import app.pulse4.android.di.IdentityTransfer
import app.pulse4.android.di.MemoryIdentitySecrets
import app.pulse4.android.di.TakeoverCheck
import app.pulse4.android.withJdbcRoomDb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.Base64
import kotlin.test.assertNotNull
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Review G-01: what the identity part of a `.p4bk` backup carries, and how the backup card hands the identity over.
 * The flows between phones are in `IdentityTakeoverFlowTest`.
 */
class BackupIdentityTest {
    private val workDir: File = Files.createTempDirectory("pulse4-backup-identity").toFile()
    private val documents = MemoryDocuments()
    private val seed = ByteArray(IdentityKeys.SEED_BYTES) { (it * 3 + 1).toByte() }
    private val identityId = IdentityKeys.of(seed).id

    @After
    fun cleanUp() {
        workDir.deleteRecursively()
    }

    private fun service(db: AppDatabase, secrets: MemoryIdentitySecrets? = MemoryIdentitySecrets(seed)) = BackupService(
        dbProvider = { db }, selfId = { secrets?.seed()?.let { IdentityKeys.of(it).id } }, iterations = FAST_ITERATIONS, nowMs = { NOW },
        identitySecrets = { secrets },
    )

    private fun controller(db: AppDatabase, handover: IdentityHandoverControl?, secrets: MemoryIdentitySecrets? = MemoryIdentitySecrets(seed)) =
        BackupController(
            service = service(db, secrets),
            documents = documents,
            workDir = workDir,
            scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            nowMs = { NOW },
            handover = handover,
        )

    private fun Job?.await() = runBlocking { checkNotNull(this@await) { "akce se nespustila" }.join() }

    private fun pass() = BackupFixtures.pass.copyOf()

    private fun AppDatabase.knows(id: String) = contacts().upsert(ContactRow(id, "Bob", "key", "fp", 1L))

    private fun columns(db: AppDatabase, table: String): Set<String> = runBlocking {
        db.useReaderConnection { conn ->
            conn.usePrepared("PRAGMA table_info($table)") { st -> buildSet { while (st.step()) add(st.getText(1)) } }
        }
    }

    @Test
    fun `the identity part carries every identity table with all of its columns`(): Unit = withJdbcRoomDb { db ->
        val tables = IdentityBackupContent.tables
        assertEquals(
            "only device-bound tables stay out of the identity part",
            setOf("source_record", "area_state"),
            BackupContent.excludedTables.keys - tables.keys,
        )
        assertTrue(BackupContent.excludedTables.keys.containsAll(tables.keys))
        for ((table, line) in tables) {
            val fields = (0 until line.elementsCount).map(line::getElementName).toSet()
            assertEquals("columns of $table", columns(db, table), fields)
        }
    }

    @Test
    fun `identity settings never travel with the data and cover what the identity remap rewrites`() {
        assertEquals(emptySet<String>(), IdentityBackupContent.settingKeys.toSet() intersect BackupContent.preferenceKeys.toSet())
        val remapped = IdentityRemap.JSON_SETTING_KEYS + listOf(
            IdentityRemap.CHILD_RECIPIENT_KEY, IdentityRemap.LEGACY_CIRCLE_BINDINGS_KEY, IdentityRemap.AGE_PROFILE_KEY,
            IdentityRemap.PLANNER_STATE_KEY,
        )
        assertEquals(emptyList<String>(), remapped.filterNot(IdentityBackupContent::isIdentitySetting))
        assertTrue(IdentityBackupContent.isIdentitySetting(IdentityRemap.WITHINGS_CHILD_PREFIX + "child"))
        assertFalse("the birth date never leaves the phone", IdentityBackupContent.isIdentitySetting("age.birthDate"))
        assertFalse(IdentityBackupContent.isIdentitySetting(IdentityTransfer.KEY_HANDED_OVER))
        assertFalse("what this phone did with a backup stays on this phone", IdentityBackupContent.isIdentitySetting(IdentityTransfer.KEY_MOVE_SAVED))
        assertFalse(IdentityBackupContent.isIdentitySetting(IdentityTransfer.KEY_TAKEOVER))
    }

    /**
     * Where each setting of batch 2 about people, circles or the identity goes: with the identity, or nowhere. The
     * same for the two notes of main's audit fixes (rounds 7 and 8) about a sharing narrowed in place.
     */
    private val withTheIdentity = setOf(
        "circles.charters", "circles.memberKeys", "circles.ownTakeovers", "circles.coAdminPromptDismissed", "consent.pendingRecipientChecks",
        "consent.pendingNarrowings", "consent.pendingNarrowingsContent",
        "connection.contactMailboxes", "circles.goals", "circles.sharing", "circles.sharingChoice", "connection.introductions", "circles.praises",
    )
    private val onThisPhoneOnly = setOf(
        "notify.requests.shown", "pairing.requests", "pairing.invite", "circles.drafts", "circles.keysSent", "peer.capabilities",
        "identity.rotation", "identity.handedOverAtMs", "identity.moveBackupSavedAtMs", "identity.takeover",
        "connection.relayServers", "connection.mailboxes",
    )

    @Test
    fun `every setting batch 2 added has a decided place in the backups`() {
        val identity = IdentityBackupContent.settingKeys.toSet()
        val data = BackupContent.preferenceKeys.toSet()
        val deviceBound = IdentityBackupContent.deviceBoundSettingKeys
        assertEquals(emptySet<String>(), withTheIdentity - identity)
        assertEquals("exactly these stay behind, and each one says why", onThisPhoneOnly, deviceBound.keys)
        assertTrue(deviceBound.values.all { it.isNotBlank() })
        assertEquals("nothing that stays on the phone travels after all", emptySet<String>(), deviceBound.keys intersect (identity + data))
        assertEquals(emptyList<String>(), deviceBound.keys.filter(IdentityBackupContent::isIdentitySetting))
        // The remap and the backup agree: what the remap rewrites for a change of key lives where the identity
        // lives, except for what the phones tell each other again anyway.
        assertEquals(setOf("peer.capabilities"), IdentityRemap.STRUCTURED_SETTING_KEYS.toSet() - identity)
        assertEquals(
            "a setting the remap leaves alone on purpose is still either moved or left behind on purpose",
            emptySet<String>(),
            IdentityRemap.NOT_REMAPPED_SETTING_KEYS.keys - identity - deviceBound.keys,
        )
        // Personal settings without any identity go with the data; what only describes this installation goes nowhere.
        assertTrue("profile.hrMaxBpm" in data && "ble.hr.morningDurationMs" in data)
        for (key in listOf("perm.notifications.requests.asked", "onboarding.welcome.sharing", "relay.postponed", "relay.reminded", "migration.fabricated_activity_cleanup_failures")) {
            assertFalse(key, key in data || IdentityBackupContent.isIdentitySetting(key) || key in deviceBound)
        }
    }

    @Test
    fun `no setting about people, circles or the identity is written without a decision where it goes`() {
        // Every literal in the namespaces that hold identities or circle ids, wherever the app's sources name one:
        // a key somebody adds later fails here until it is put on one of the lists (and into the identity remap).
        val sources = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).first { it.isDirectory }
        val literal = Regex(""""((?:circles|connection|consent|pairing|notify|peer|identity|share|guardian|family)\.[A-Za-z0-9_.]+)"""")
        val found = sources.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .flatMap { file -> literal.findAll(file.readText()).map { it.groupValues[1] } }.toSortedSet()
        assertTrue("the scan finds the keys at all", found.containsAll(withTheIdentity + onThisPhoneOnly))
        val noSetting = mapOf(
            "identity.json" to "the name of the identity part in a backup",
            "identity.rotation.next" to "a seed in the key store, never in the database",
            "identity.takeover.next" to "a seed in the key store, never in the database",
            "family.weight.push" to "a kind of message",
            "family.WEIGHT" to "the name of a sync area",
        )
        val undecided = found.filterNot { key ->
            key in noSetting || IdentityBackupContent.isIdentitySetting(key) || key in IdentityBackupContent.deviceBoundSettingKeys ||
                key == IdentityRemap.WITHINGS_CHILD_PREFIX
        }
        assertEquals("decide: with the identity (settingKeys) or on this phone only (deviceBoundSettingKeys)", emptyList<String>(), undecided)

        // And the same keys in the identity remap: walked through, rewritten by a step of their own, left alone
        // with a reason, or holding no identity at all.
        val walked = IdentityRemap.JSON_SETTING_KEYS + listOf(
            IdentityRemap.CHILD_RECIPIENT_KEY, IdentityRemap.LEGACY_CIRCLE_BINDINGS_KEY, IdentityRemap.AGE_PROFILE_KEY,
            IdentityRemap.PLANNER_STATE_KEY, IdentityRemap.WITHINGS_CHILD_PREFIX,
        )
        val namesNobody = mapOf(
            "consent.ageReleaseNonces" to "random numbers of releases that were used",
            "consent.grandfatheredCircleIds" to "circle ids",
            "consent.grandfatheredGrantIds" to "ids of sharing settings",
            "consent.guardianLinkEverVerified" to "a flag",
            "guardian.secondPrompt.dismissed" to "a flag",
            "guardian.secondPrompt.snoozedUntil" to "a date",
            "connection.relayServers" to "servers this phone connects to",
            "connection.mailboxes" to "mailboxes of this phone",
        )
        val unmapped = found.filterNot { key ->
            key in noSetting || key in walked || key in IdentityRemap.STRUCTURED_SETTING_KEYS ||
                key in IdentityRemap.NOT_REMAPPED_SETTING_KEYS || key in namesNobody
        }
        assertEquals("decide what a change of identity does with it (IdentityRemap)", emptyList<String>(), unmapped)
    }

    @Test
    fun `only a backup with the identity carries the key and never the birth date`(): Unit = withJdbcRoomDb { db ->
        db.observations().upsert(listOf(obs("o1", "WEIGHT", 71.4)))
        db.knows("bb00bb00bb00bb00bb00bb00bb00bb00")
        db.settings().put(SettingRow("age.birthDate", "2011-05-04"))
        db.settings().put(SettingRow(IdentityRemap.WITHINGS_CHILD_PREFIX + "child", "777"))
        val seedText = Base64.getEncoder().encodeToString(seed)
        val svc = service(db)

        val dataOnly = svc.open(svc.export(pass()), pass())
        assertTrue(dataOnly.keys.none(IdentityBackupContent::handles))
        assertNull(svc.inspect(ByteArrayInputStream(svc.export(pass())), pass()).identity)

        val blob = svc.export(pass(), IdentityExport.RECOVERY)
        val entries = svc.open(blob, pass())
        assertTrue(entries.getValue(IdentityBackupContent.BUNDLE).toString(Charsets.UTF_8).contains(seedText))
        assertTrue(entries.getValue(IdentityBackupContent.SETTINGS).toString(Charsets.UTF_8).contains("777"))
        assertTrue("the birth date is in no entry", entries.values.none { it.toString(Charsets.UTF_8).contains("2011-05-04") })
        val info = assertNotNull(svc.inspect(ByteArrayInputStream(blob), pass()).identity)
        assertEquals(identityId, info.identityId)
        assertEquals(1, info.contacts)
        assertFalse(info.handedOver)
        assertTrue(assertNotNull(svc.inspect(ByteArrayInputStream(svc.export(pass(), IdentityExport.MOVE)), pass()).identity).handedOver)
    }

    @Test
    fun `a moving backup stops the identity before it is written and only a discarded one gives it back`(): Unit = withJdbcRoomDb { db ->
        val handover = FakeHandover()
        val c = controller(db, handover)
        c.prepare(pass(), IdentityExport.MOVE).await()
        assertEquals(listOf("freeze"), handover.calls)
        assertEquals(IdentityExport.MOVE, assertNotNull(c.state.value.prepared).identity)
        c.discard().await()
        assertEquals(listOf("freeze", "resume"), handover.calls)

        c.prepare(pass(), IdentityExport.MOVE).await()
        val path = assertNotNull(c.state.value.prepared).path
        c.locationPicked(path, "content://doc/move").await()
        assertEquals(BackupOutcome.Saved(assertNotNull(documents.content["content://doc/move"]).size.toLong(), IdentityExport.MOVE), c.state.value.outcome)
        assertEquals("a saved backup keeps the old phone stopped", listOf("freeze", "resume", "freeze"), handover.calls)
    }

    @Test
    fun `a moving backup found again after the app was killed still moves the identity`(): Unit = withJdbcRoomDb { db ->
        // The system often kills the app while its file dialog is open. The card finds the prepared backup again by
        // its path; it used to come back as a plain data backup, so discarding it left the phone stopped and saving it
        // said nothing about the identity.
        val handover = FakeHandover()
        controller(db, handover).prepare(pass(), IdentityExport.MOVE).also { it.await() }
        val path = workDir.listFiles().orEmpty().single { it.name.endsWith(".p4bk") }.path

        val reborn = controller(db, handover)
        reborn.locationPicked(path, null).await()
        assertEquals(IdentityExport.MOVE, assertNotNull(reborn.state.value.prepared).identity)
        reborn.discard().await()
        assertEquals("a discarded moving backup gives the identity back", listOf("freeze", "resume"), handover.calls)
        assertFalse(File(path).exists())

        controller(db, handover).prepare(pass(), IdentityExport.MOVE).also { it.await() }
        val second = workDir.listFiles().orEmpty().single { it.name.endsWith(".p4bk") }.path
        val saving = controller(db, handover)
        saving.locationPicked(second, "content://doc/move").await()
        assertEquals(BackupOutcome.Saved(assertNotNull(documents.content["content://doc/move"]).size.toLong(), IdentityExport.MOVE), saving.state.value.outcome)
        assertEquals("the phone remembers that such a file exists outside the app", NOW, handover.moveSavedAtMs)
        assertTrue(handover.away)
    }

    @Test
    fun `a moving backup is never saved once the phone uses the identity again`(): Unit = withJdbcRoomDb { db ->
        // Two live phones must never share one identity: a file that says "the old phone stopped" must not leave a
        // phone that did not stop.
        val handover = FakeHandover()
        val c = controller(db, handover)
        c.prepare(pass(), IdentityExport.MOVE).await()
        val path = assertNotNull(c.state.value.prepared).path
        // The identity was taken back behind the controller's back (the gate screen at the next start of the app).
        handover.resume()

        val reborn = controller(db, handover)
        documents.content["content://doc/move"] = ByteArray(0)
        reborn.locationPicked(path, "content://doc/move").await()

        assertEquals(BackupOutcome.Failed(BackupProblem.HANDOVER_REFUSED, "IN_USE_AGAIN"), reborn.state.value.outcome)
        assertNull(reborn.state.value.prepared)
        assertFalse("the prepared file is gone", File(path).exists())
        assertNull("the empty document the file dialog created is removed", documents.content["content://doc/move"])
        assertNull(handover.moveSavedAtMs)
    }

    @Test
    fun `taking the identity back deletes a moving backup that still waits in the phone`(): Unit = withJdbcRoomDb { db ->
        val handover = FakeHandover()
        val c = controller(db, handover)
        c.prepare(pass(), IdentityExport.MOVE).await()
        val path = assertNotNull(c.state.value.prepared).path

        runBlocking { c.resumeIdentity().join() }

        assertEquals(listOf("freeze", "resume"), handover.calls)
        assertNull(c.state.value.prepared)
        assertFalse(File(path).exists())
        c.locationPicked(path, "content://doc/late").await()
        assertNull("there is nothing left to save", documents.content["content://doc/late"])
        assertEquals(BackupProblem.PREPARED_MISSING, (c.state.value.outcome as BackupOutcome.Failed).problem)

        // A backup kept for a lost phone does not stop the phone and is not touched by this.
        c.prepare(pass(), IdentityExport.RECOVERY).await()
        val kept = assertNotNull(c.state.value.prepared).path
        runBlocking { c.resumeIdentity().join() }
        assertTrue(File(kept).exists())
        assertEquals(IdentityExport.RECOVERY, c.state.value.prepared?.identity)
    }

    @Test
    fun `an export that fails gives the identity back and a recovery backup never stops the phone`(): Unit = withJdbcRoomDb { db ->
        val handover = FakeHandover()
        val broken = controller(db, handover, secrets = MemoryIdentitySecrets(seed).apply { current = null })
        broken.prepare(pass(), IdentityExport.MOVE).await()
        assertEquals(BackupProblem.EXPORT_FAILED, (broken.state.value.outcome as BackupOutcome.Failed).problem)
        assertEquals(listOf("freeze", "resume"), handover.calls)

        val recovery = FakeHandover()
        val c = controller(db, recovery)
        c.prepare(pass(), IdentityExport.RECOVERY).await()
        assertEquals(IdentityExport.RECOVERY, assertNotNull(c.state.value.prepared).identity)
        c.discard().await()
        assertEquals(emptyList<String>(), recovery.calls)
    }

    @Test
    fun `the identity is not packed when the phone cannot hand it over`(): Unit = withJdbcRoomDb { db ->
        val handover = FakeHandover(HandoverCheck.ROTATION_IN_PROGRESS)
        val c = controller(db, handover)
        c.prepare(pass(), IdentityExport.MOVE).await()
        assertEquals(BackupOutcome.Failed(BackupProblem.HANDOVER_REFUSED, "ROTATION_IN_PROGRESS"), c.state.value.outcome)
        assertNull(c.state.value.prepared)
        assertEquals(emptyList<String>(), handover.calls)

        val none = controller(db, handover = null)
        none.prepare(pass(), IdentityExport.RECOVERY).await()
        assertEquals(BackupOutcome.Failed(BackupProblem.HANDOVER_REFUSED, "NO_IDENTITY"), none.state.value.outcome)
    }

    @Test
    fun `a restore says why the identity was not taken over and writes nothing`(): Unit = withJdbcRoomDb { source ->
        source.knows("bb00bb00bb00bb00bb00bb00bb00bb00")
        documents.content["recovery"] = service(source).export(pass(), IdentityExport.RECOVERY)
        documents.content["data"] = service(source).export(pass())

        withJdbcRoomDb { target ->
            val secrets = MemoryIdentitySecrets(ByteArray(IdentityKeys.SEED_BYTES) { 9 })
            val c = controller(target, FakeHandover(), secrets)
            // The preview of a backup the old phone kept using: it says whose identity it is and that the old phone has
            // to be confirmed gone. Nothing is written and the key is not put aside.
            c.preview("recovery", pass(), takeover = true).await()
            val preview = checkNotNull(c.state.value.preview)
            assertEquals(TakeoverCheck.OLD_PHONE_NOT_CONFIRMED, preview.plan.takeover)
            assertEquals(identityId, preview.plan.info.identity?.identityId)
            assertEquals(1, preview.plan.info.identity?.contacts)
            assertEquals(0, target.identity().contactCount())
            assertNull(secrets.takeover)
            // Confirmed as "the old phone handed it over", which this backup does not say: refused, nothing written.
            c.confirmRestore(pass(), IdentityTakeover.MOVED).await()
            assertEquals(BackupProblem.TAKEOVER_NEEDS_CONFIRMATION, (c.state.value.outcome as BackupOutcome.Failed).problem)
            assertEquals(0, target.identity().contactCount())
            assertNull(secrets.takeover)

            c.preview("data", pass(), takeover = true).await()
            assertEquals(BackupProblem.NO_IDENTITY_IN_BACKUP, (c.state.value.outcome as BackupOutcome.Failed).problem)
            assertNull(c.state.value.preview)
            assertEquals(0, target.identity().contactCount())

            c.preview("recovery", pass(), takeover = true).await()
            c.confirmRestore(pass(), IdentityTakeover.OLD_PHONE_GONE).await()
            val restored = c.state.value.outcome as BackupOutcome.Restored
            assertEquals(identityId, restored.summary.identityTakenOver)
            assertNotNull(secrets.takeover)
        }
        withJdbcRoomDb { busy ->
            busy.knows("cc00cc00cc00cc00cc00cc00cc00cc00")
            val c = controller(busy, FakeHandover(), MemoryIdentitySecrets(ByteArray(IdentityKeys.SEED_BYTES) { 8 }))
            c.preview("recovery", pass(), takeover = true).await()
            assertEquals(BackupOutcome.Failed(BackupProblem.TAKEOVER_REFUSED, "NOT_CLEAN"), c.state.value.outcome)
            assertNull(c.state.value.preview)
        }
    }

    @Test
    fun `the clean-up a narrowed sharing still owes moves to the new phone with the identity`(): Unit = withJdbcRoomDb { source ->
        // Audit 2026-12 (7, 8) with the identity move of batch 2: the grant, the queue and the record of what was sent
        // move, so the note that says "this sharing was narrowed, cancel and take back what it no longer covers" has
        // to move too. Without it the new phone would send the wider messages that moved with the queue.
        source.knows("bb00bb00bb00bb00bb00bb00bb00bb00")
        source.settings().put(SettingRow("consent.pendingNarrowings", """["grant-1","grant-2"]"""))
        source.settings().put(SettingRow("consent.pendingNarrowingsContent", """["grant-2"]"""))
        source.settings().put(SettingRow("consent.pendingRevokes", """{"grant-3":"OWNER"}"""))
        documents.content["recovery"] = service(source).export(pass(), IdentityExport.RECOVERY)
        documents.content["data"] = service(source).export(pass())

        assertTrue(
            "a backup of the data alone carries no note about sharing",
            service(source).open(checkNotNull(documents.content["data"]), pass()).values.none { it.toString(Charsets.UTF_8).contains("grant-1") },
        )
        withJdbcRoomDb { target ->
            val c = controller(target, FakeHandover(), MemoryIdentitySecrets(ByteArray(IdentityKeys.SEED_BYTES) { 9 }))
            c.preview("recovery", pass(), takeover = true).await()
            c.confirmRestore(pass(), IdentityTakeover.OLD_PHONE_GONE).await()
            assertEquals(identityId, (c.state.value.outcome as BackupOutcome.Restored).summary.identityTakenOver)
            assertEquals("""["grant-1","grant-2"]""", target.settings().get("consent.pendingNarrowings"))
            assertEquals("""["grant-2"]""", target.settings().get("consent.pendingNarrowingsContent"))
            assertEquals("""{"grant-3":"OWNER"}""", target.settings().get("consent.pendingRevokes"))
        }
    }

    @Test
    fun `a plain restore of a backup with an identity never takes the identity over`(): Unit = withJdbcRoomDb { source ->
        source.knows("bb00bb00bb00bb00bb00bb00bb00bb00")
        documents.content["moved"] = service(source).export(pass(), IdentityExport.MOVE)
        withJdbcRoomDb { target ->
            val secrets = MemoryIdentitySecrets(ByteArray(IdentityKeys.SEED_BYTES) { 9 })
            val c = controller(target, FakeHandover(), secrets)
            c.preview("moved", pass()).await()
            val preview = checkNotNull(c.state.value.preview)
            assertNull("a plain restore asks nothing about the identity", preview.plan.takeover)
            assertEquals("the preview still says that the backup carries one", identityId, preview.plan.info.identity?.identityId)
            // Whatever the caller asks for at the confirmation: what was previewed as a plain restore stays one.
            c.confirmRestore(pass(), IdentityTakeover.OLD_PHONE_GONE).await()
            val restored = c.state.value.outcome as BackupOutcome.Restored
            assertNull(restored.summary.identityTakenOver)
            assertNull(secrets.takeover)
            assertEquals(0, target.identity().contactCount())
        }
    }

    private class FakeHandover(private val check: HandoverCheck = HandoverCheck.OK) : IdentityHandoverControl {
        val calls = mutableListOf<String>()

        /** The identity is away: between `freeze` and `resume`. */
        var away = false
        var moveSavedAtMs: Long? = null
        override fun handoverCheck() = check
        override fun freeze(nowMs: Long) {
            calls += "freeze"
            away = true
        }

        override fun resume() {
            calls += "resume"
            away = false
        }

        override fun handedOver() = away
        override fun moveSaved(nowMs: Long) {
            moveSavedAtMs = nowMs
        }
    }

    private class MemoryDocuments : BackupDocuments {
        val content = HashMap<String, ByteArray>()

        override fun openForWrite(document: String): OutputStream = object : ByteArrayOutputStream() {
            override fun close() {
                super.close()
                content[document] = toByteArray()
            }
        }

        override fun openForRead(document: String): InputStream? = content[document]?.let(::ByteArrayInputStream)

        override fun delete(document: String): Boolean = content.remove(document) != null
    }
}
