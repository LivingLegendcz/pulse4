package app.pulse4.android.backup

import app.pulse4.android.backup.BackupFixtures.obs
import app.pulse4.android.backup.BackupFixtures.putActivity
import app.pulse4.android.data.AppDatabase
import app.pulse4.android.di.BackupController
import app.pulse4.android.di.BackupDocuments
import app.pulse4.android.di.BackupOutcome
import app.pulse4.android.di.BackupProblem
import app.pulse4.android.di.BackupStep
import app.pulse4.android.di.BackupUiState
import app.pulse4.android.withJdbcRoomDb
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-V02 a aplikační část G-03: záloha se připraví v soukromé mezipaměti, kopie do dokumentu se ověří a každá chyba
 * je vidět. Stav nesmí záviset na tom, jestli obrazovka (nebo celý proces) přežila otevřený systémový dialog.
 */
class BackupControllerTest {
    private val workDir: File = Files.createTempDirectory("pulse4-backup-work").toFile()
    private val documents = FakeDocuments()

    @After
    fun cleanUp() {
        workDir.deleteRecursively()
    }

    /** Nový řadič nad stejnou složkou = aplikace po znovuvytvoření procesu: stav v paměti je pryč, soubory zůstaly. */
    private fun controller(db: AppDatabase, nowMs: () -> Long = { BackupFixtures.NOW }) = BackupController(
        service = BackupFixtures.service(db),
        documents = documents,
        workDir = workDir,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        nowMs = nowMs,
    )

    private fun Job?.await() = runBlocking { checkNotNull(this@await) { "akce se nespustila" }.join() }

    private fun pass() = BackupFixtures.pass.copyOf()

    private fun seed(db: AppDatabase) {
        db.observations().upsert(listOf(obs("o1", "WEIGHT", 71.4), obs("o2", "WEIGHT", 71.9)))
        db.putActivity(BackupFixtures.activity("act-1"))
    }

    private fun prepared(controller: BackupController): String {
        controller.prepare(pass()).await()
        return checkNotNull(controller.state.value.prepared) { "záloha se nepřipravila: ${controller.state.value.outcome}" }.path
    }

    private fun failure(state: BackupUiState): BackupProblem? = (state.outcome as? BackupOutcome.Failed)?.problem

    /** Obnova tak, jak ji dělá karta: náhled a potom potvrzení uživatele. */
    private fun BackupController.restoreConfirmed(document: String, passphrase: () -> CharArray = ::pass) {
        preview(document, passphrase()).await()
        if (state.value.preview != null) confirmRestore(passphrase()).await()
    }

    private fun restoredCount(document: String): Int = withJdbcRoomDb { fresh ->
        val target = controller(fresh)
        target.restoreConfirmed(document)
        val outcome = target.state.value.outcome
        assertTrue("obnova uloženého dokumentu selhala: $outcome", outcome is BackupOutcome.Restored)
        fresh.backup().observationCount() + fresh.backup().activityCount()
    }

    @Test
    fun `prepared backup waits in the private work folder and is offered once`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val secret = pass()

        controller.prepare(secret).await()

        val prepared = checkNotNull(controller.state.value.prepared)
        assertFalse("dialog se má po přípravě otevřít sám", prepared.offered)
        assertEquals(workDir.canonicalFile, File(prepared.path).parentFile?.canonicalFile)
        assertEquals(File(prepared.path).length(), prepared.bytes)
        assertTrue("heslo má být po použití přepsané", secret.all { it == '\u0000' })
        assertTrue("dokument se nesmí vytvářet před výběrem umístění", documents.content.isEmpty())

        controller.pickerOffered()
        assertTrue(checkNotNull(controller.state.value.prepared).offered)
    }

    @Test
    fun `backup is saved complete and verified after the activity was recreated`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")

        // Nová kompozice zná jen uloženou cestu; řadič žije v rozsahu aplikace dál.
        controller.locationPicked(path, "doc").await()

        val state = controller.state.value
        assertEquals(BackupOutcome.Saved(documents.content.getValue("doc").size.toLong()), state.outcome)
        assertNull(state.prepared)
        assertFalse("připravená záloha se má po uložení smazat", File(path).exists())
        assertEquals(3, restoredCount("doc"))
    }

    @Test
    fun `backup is saved after the process was recreated while the picker was open`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val path = prepared(controller(db))
        documents.create("doc")

        val afterRestart = controller(db)
        assertNull(afterRestart.state.value.prepared)
        afterRestart.locationPicked(path, "doc").await()

        assertTrue("po znovuvytvoření procesu zůstal prázdný soubor: ${afterRestart.state.value.outcome}", afterRestart.state.value.outcome is BackupOutcome.Saved)
        assertArrayEquals("dokument má být přesně připravená záloha", documents.written.getValue("doc"), documents.content.getValue("doc"))
        assertEquals(3, restoredCount("doc"))
    }

    @Test
    fun `picker result without prepared data deletes the empty document and says so`(): Unit = withJdbcRoomDb { db ->
        val controller = controller(db)
        documents.create("doc")

        controller.locationPicked(File(workDir, "pending-gone.p4bk").path, "doc").await()

        assertEquals(BackupProblem.PREPARED_MISSING, failure(controller.state.value))
        assertEquals("prázdný soubor se správným jménem nesmí zůstat", listOf("doc"), documents.deleted)

        documents.create("doc2")
        controller.locationPicked(null, "doc2").await()
        assertEquals(BackupProblem.PREPARED_MISSING, failure(controller.state.value))
        assertEquals(listOf("doc", "doc2"), documents.deleted)
    }

    @Test
    fun `older backup chosen for overwrite survives when there is nothing to write`(): Unit = withJdbcRoomDb { db ->
        val controller = controller(db)
        documents.content["old"] = byteArrayOf(1, 2, 3)

        controller.locationPicked(null, "old").await()

        assertEquals(BackupProblem.PREPARED_MISSING, failure(controller.state.value))
        assertTrue("starší záloha uživatele se nesmí smazat", documents.deleted.isEmpty())
        assertArrayEquals(byteArrayOf(1, 2, 3), documents.content["old"])
    }

    @Test
    fun `a path outside the work folder is never used as a prepared backup`(): Unit = withJdbcRoomDb { db ->
        val controller = controller(db)
        val foreign = File.createTempFile("pending-", ".p4bk").apply { writeBytes(byteArrayOf(9, 9, 9)) }
        documents.create("doc")
        try {
            controller.locationPicked(foreign.path, "doc").await()

            assertEquals(BackupProblem.PREPARED_MISSING, failure(controller.state.value))
            assertTrue("cizí soubor se nesmí kopírovat ani mazat", foreign.exists())
            assertNull(documents.written["doc"])
        } finally {
            foreign.delete()
        }
    }

    @Test
    fun `provider that gives no stream is a visible failure and the backup stays ready`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")
        documents.refuseWrite = true

        controller.locationPicked(path, "doc").await()

        val state = controller.state.value
        assertEquals(BackupProblem.WRITE_FAILED, failure(state))
        assertEquals("prázdný dokument se má smazat", listOf("doc"), documents.deleted)
        assertTrue("připravená záloha má zůstat pro jiné umístění", File(path).exists())
        assertEquals(true, state.prepared?.offered)

        documents.refuseWrite = false
        documents.create("elsewhere")
        controller.locationPicked(null, "elsewhere").await()
        assertTrue(controller.state.value.outcome is BackupOutcome.Saved)
        assertEquals(3, restoredCount("elsewhere"))
    }

    @Test
    fun `provider error during the copy is reported and the partial document is deleted`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")
        documents.failAfterBytes = 40

        controller.locationPicked(path, "doc").await()

        val outcome = controller.state.value.outcome as BackupOutcome.Failed
        assertEquals(BackupProblem.WRITE_FAILED, outcome.problem)
        assertEquals("quota exceeded", outcome.detail)
        assertEquals(listOf("doc"), documents.deleted)
        assertFalse(documents.content.containsKey("doc"))
    }

    @Test
    fun `provider that keeps only part of the file fails verification`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")
        documents.keepOnlyBytes = 100

        controller.locationPicked(path, "doc").await()

        assertEquals(BackupProblem.COPY_MISMATCH, failure(controller.state.value))
        assertEquals("neúplný soubor se má smazat", listOf("doc"), documents.deleted)
        assertNotNull("připravená záloha má zůstat", controller.state.value.prepared)
    }

    @Test
    fun `file that cannot be read back is not reported as saved and is kept`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")
        documents.refuseRead = true

        controller.locationPicked(path, "doc").await()

        assertEquals(BackupProblem.NOT_VERIFIED, failure(controller.state.value))
        assertTrue("soubor může být v pořádku, nemaže se", documents.deleted.isEmpty())
        assertTrue(File(path).exists())
    }

    @Test
    fun `second tap while another step runs does nothing`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val controller = controller(db)
        val path = prepared(controller)
        documents.create("doc")
        documents.holdWrite = CountDownLatch(1)

        val saving = controller.locationPicked(path, "doc")
        assertTrue("zápis nezačal", documents.writeStarted.await(10, TimeUnit.SECONDS))
        assertEquals(BackupStep.SAVING, controller.state.value.step)

        assertNull(controller.prepare(pass()))
        assertNull(controller.preview("doc", pass()))
        assertNull(controller.confirmRestore(pass()))
        assertNull(controller.locationPicked(path, "doc"))
        controller.discard().await()
        assertTrue("běžící zálohu nejde zahodit", File(path).exists())

        documents.holdWrite?.countDown()
        saving.await()
        assertTrue(controller.state.value.outcome is BackupOutcome.Saved)
    }

    @Test
    fun `closed picker keeps the prepared backup also after the process was recreated`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val first = controller(db)
        val path = prepared(first)
        first.pickerOffered()

        first.locationPicked(path, null).await()
        assertEquals(path, first.state.value.prepared?.path)

        val afterRestart = controller(db)
        afterRestart.locationPicked(path, null).await()
        val found = checkNotNull(afterRestart.state.value.prepared)
        assertEquals(path, found.path)
        assertTrue("dialog se nemá otevírat sám podruhé", found.offered)

        afterRestart.discard().await()
        assertNull(afterRestart.state.value.prepared)
        assertFalse(File(path).exists())
    }

    @Test
    fun `export failure is shown instead of ending the process`(): Unit = withJdbcRoomDb { db ->
        val controller = controller(db)

        controller.prepare("kratke".toCharArray()).await()

        val state = controller.state.value
        assertEquals(BackupProblem.EXPORT_FAILED, failure(state))
        assertNull(state.prepared)
        assertFalse(state.busy)
        assertTrue("po neúspěchu nesmí zůstat rozepsaný soubor", workDir.listFiles().orEmpty().isEmpty())
    }

    @Test
    fun `restore with an empty passphrase asks for the passphrase instead of reporting a wrong one`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val source = controller(db)
        val path = prepared(source)
        documents.create("doc")
        source.locationPicked(path, "doc").await()

        withJdbcRoomDb { fresh ->
            val target = controller(fresh)
            // Pole hesla bylo po znovuvytvoření aktivity prázdné: dřív „Chyba hesla nebo poškozená záloha“.
            assertNull(target.preview("doc", CharArray(0)))
            assertEquals(BackupProblem.PASSPHRASE_MISSING, failure(target.state.value))
            assertEquals(0, fresh.backup().observationCount())

            // Heslo, které karta drží v uloženém stavu, obnovu dokončí.
            target.restoreConfirmed("doc")
            val restored = target.state.value.outcome as BackupOutcome.Restored
            assertEquals(2, restored.summary.observations)
            assertEquals(1, restored.summary.activities)
        }
    }

    @Test
    fun `wrong passphrase and unreadable document are visible and write nothing`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val source = controller(db)
        val path = prepared(source)
        documents.create("doc")
        source.locationPicked(path, "doc").await()

        withJdbcRoomDb { fresh ->
            val target = controller(fresh)
            target.preview("doc", "uplne jine heslo 123".toCharArray()).await()
            assertEquals(BackupProblem.BAD_ARCHIVE, failure(target.state.value))
            assertNull(target.state.value.preview)

            target.preview("missing", pass()).await()
            assertEquals(BackupProblem.READ_FAILED, failure(target.state.value))

            documents.refuseRead = true
            target.preview("doc", pass()).await()
            assertEquals(BackupProblem.READ_FAILED, failure(target.state.value))
            assertNull(target.state.value.preview)

            assertEquals(0, fresh.backup().observationCount())
            assertFalse(target.state.value.busy)
            assertTrue("pracovní kopie se má po obnově smazat", workDir.listFiles().orEmpty().none { it.name.startsWith("restore-") })
        }
    }

    /** Zdrojový telefon se dvěma měřeními a aktivitou uloží zálohu do dokumentu "doc". */
    private fun savedBackup(db: AppDatabase) {
        seed(db)
        val source = controller(db)
        val path = prepared(source)
        documents.create("doc")
        source.locationPicked(path, "doc").await()
    }

    @Test
    fun `picking a backup writes nothing until the preview is confirmed`(): Unit = withJdbcRoomDb { db ->
        // Sesty bezpecnostni audit, nalez 15: vyber souboru zalohu rovnou zapsal do databaze.
        savedBackup(db)
        withJdbcRoomDb { fresh ->
            // Telefon už jedno z měření má a jedno má navíc.
            fresh.observations().upsert(listOf(obs("o1", "WEIGHT", 71.4), obs("local", "WEIGHT", 80.0)))
            val target = controller(fresh)
            target.preview("doc", pass()).await()

            val preview = checkNotNull(target.state.value.preview) { "náhled chybí: ${target.state.value.outcome}" }
            assertNull(target.state.value.outcome)
            assertEquals("samotný náhled nic nezapíše", 2, fresh.backup().observationCount())
            assertEquals(0, fresh.backup().activityCount())
            val changes = preview.plan.changes
            assertEquals(1, changes.observations)
            assertEquals(1, changes.activities)
            assertTrue("měření o1 v telefonu už je", changes.alreadyPresent >= 1)
            assertEquals(0, changes.hiddenLocally)
            assertEquals(2, preview.plan.info.counts["observations"])
            assertNull(preview.plan.takeover)
            assertTrue(File(preview.path).exists())
            assertNull("pod otevřený náhled nejde podstrčit jiný soubor", target.preview("doc", pass()))
            assertNull("ani připravit zálohu", target.prepare(pass()))

            target.confirmRestore(pass()).await()
            val restored = target.state.value.outcome as BackupOutcome.Restored
            assertEquals("obnova udělá přesně to, co náhled řekl", changes, restored.summary)
            assertEquals(3, fresh.backup().observationCount())
            assertEquals(1, fresh.backup().activityCount())
            assertNull(target.state.value.preview)
            assertFalse("pracovní kopie se po obnově smaže", File(preview.path).exists())
        }
    }

    @Test
    fun `a cancelled preview restores nothing and removes the copy`(): Unit = withJdbcRoomDb { db ->
        savedBackup(db)
        withJdbcRoomDb { fresh ->
            val target = controller(fresh)
            assertNull("bez náhledu není co potvrdit", target.confirmRestore(pass()))
            target.preview("doc", pass()).await()
            val copy = File(checkNotNull(target.state.value.preview).path)

            runBlocking { target.cancelRestore().join() }

            assertNull(target.state.value.preview)
            assertFalse(copy.exists())
            assertEquals(0, fresh.backup().observationCount())
            assertNull(target.confirmRestore(pass()))
            assertEquals(0, fresh.backup().observationCount())
        }
    }

    @Test
    fun `the confirmation restores the copy that was previewed and not what the document holds later`(): Unit = withJdbcRoomDb { db ->
        savedBackup(db)
        withJdbcRoomDb { fresh ->
            val target = controller(fresh)
            target.preview("doc", pass()).await()
            val previewed = checkNotNull(target.state.value.preview).plan.changes

            // Dokument se mezi náhledem a potvrzením změnil (jiná záloha pod stejným jménem u cloudového poskytovatele).
            withJdbcRoomDb { other ->
                other.observations().upsert((1..5).map { obs("x$it", "WEIGHT", 60.0 + it) })
                documents.content["doc"] = BackupFixtures.service(other).export(pass())
            }
            target.confirmRestore(pass()).await()

            assertEquals(previewed, (target.state.value.outcome as BackupOutcome.Restored).summary)
            assertEquals(2, fresh.backup().observationCount())
        }
    }

    @Test
    fun `the preview counts the local measurements a restore would hide and hides none itself`(): Unit = withJdbcRoomDb { db ->
        // Zdrojový telefon vede měření "x" jako vyloučené (není moje); cílový ho má jako běžné měření.
        db.observations().upsert(listOf(obs("o1", "WEIGHT", 71.4)))
        db.backup().insertExclusions(listOf(app.pulse4.android.data.ExcludedRow("x", BackupFixtures.NOW)))
        documents.content["doc"] = BackupFixtures.service(db).export(pass())
        withJdbcRoomDb { fresh ->
            fresh.observations().upsert(listOf(obs("x", "WEIGHT", 99.0)))
            val target = controller(fresh)
            target.preview("doc", pass()).await()

            assertEquals(1, checkNotNull(target.state.value.preview).plan.changes.hiddenLocally)
            assertEquals("náhled měření neskryl", 1, fresh.observations().countForType("WEIGHT"))

            target.confirmRestore(pass()).await()
            assertEquals(1, (target.state.value.outcome as BackupOutcome.Restored).summary.hiddenLocally)
            assertEquals("po obnově zbývá jen obnovené o1", listOf("o1"), fresh.observations().latestRows("WEIGHT", 10).map { it.id })
        }
    }

    @Test
    fun `closing the restore picker does nothing`(): Unit = withJdbcRoomDb { db ->
        val controller = controller(db)
        val secret = pass()

        assertNull(controller.preview(null, secret))

        assertEquals(BackupUiState(), controller.state.value)
        assertTrue(secret.all { it == '\u0000' })
    }

    @Test
    fun `work files older than a day are removed and a new export replaces the previous one`(): Unit = withJdbcRoomDb { db ->
        seed(db)
        val path = prepared(controller(db))
        val stale = File(workDir, "restore-old.tmp").apply { writeBytes(byteArrayOf(1)) }
        val day = 24L * 60 * 60 * 1000
        stale.setLastModified(BackupFixtures.NOW - 2 * day)
        File(path).setLastModified(BackupFixtures.NOW - 60_000)

        val later = controller(db)
        later.locationPicked(path, null).await()
        assertFalse("starý pracovní soubor má zmizet", waitUntilGone(stale))
        assertTrue("čerstvě připravená záloha musí zůstat", File(path).exists())

        later.discard().await()
        val next = prepared(later)
        assertEquals(listOf(File(next).name), workDir.listFiles().orEmpty().map { it.name })
    }

    private fun waitUntilGone(file: File): Boolean {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (file.exists() && System.nanoTime() < deadline) Thread.sleep(10)
        return file.exists()
    }

    /** Poskytovatel dokumentů v paměti s poruchami, které skutečná úložiště dělají. */
    private class FakeDocuments : BackupDocuments {
        val content = HashMap<String, ByteArray>()
        val written = HashMap<String, ByteArray>()
        val deleted = ArrayList<String>()
        val writeStarted = CountDownLatch(1)
        var refuseWrite = false
        var refuseRead = false
        var failAfterBytes: Int? = null
        var keepOnlyBytes: Int? = null
        var holdWrite: CountDownLatch? = null

        /** Systémový dialog „uložit soubor“ vrací nově vytvořený prázdný dokument. */
        fun create(document: String) {
            content[document] = ByteArray(0)
        }

        override fun openForWrite(document: String): OutputStream? {
            if (refuseWrite) return null
            content[document] = ByteArray(0)
            return object : ByteArrayOutputStream() {
                override fun write(b: ByteArray, off: Int, len: Int) {
                    writeStarted.countDown()
                    holdWrite?.await(10, TimeUnit.SECONDS)
                    val limit = failAfterBytes
                    if (limit != null && size() + len > limit) {
                        content[document] = toByteArray()
                        throw IOException("quota exceeded")
                    }
                    super.write(b, off, len)
                }

                override fun close() {
                    val all = toByteArray()
                    written[document] = all
                    content[document] = keepOnlyBytes?.let { all.copyOf(minOf(it, all.size)) } ?: all
                }
            }
        }

        override fun openForRead(document: String): InputStream? {
            val bytes = content[document] ?: throw FileNotFoundException(document)
            return if (refuseRead) null else ByteArrayInputStream(bytes)
        }

        override fun delete(document: String): Boolean {
            deleted += document
            return content.remove(document) != null
        }
    }
}
