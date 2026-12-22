package app.pulse4.android.data

import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Zámek fronty si mimo frontu nikdo nebere přímo. `synchronized(outbox) { data.outbox()… }` vypadá nevinně, ale bere
 * zámek fronty dřív než databázi; fronta sama to dělá obráceně (databáze → zámek fronty, viz OutboxLockOrderTest),
 * protože do ní příjem zprávy i plánovač řadí zevnitř transakce. Dvě vlákna s opačným pořadím na sebe čekají navždy
 * a s nimi stojí synchronizace i každý další zápis. Kdo potřebuje rušit podle vlastního pravidla, volá
 * `OutboxManager.cancelWhere`; kdo musí v jednom kroku ověřit vlastní stav a změnit řádky fronty,
 * `OutboxManager.exclusively`.
 */
class OutboxQueueLockUseTest {
    /** `synchronized(outbox)`, `synchronized(sl.outbox)`, `kotlin.synchronized(parentOutbox)` … */
    private val takesTheQueueLock = Regex("""\bsynchronized\s*\(\s*(?:\w+\s*\.\s*)*\w*[oO]utbox\s*\)""")

    private fun sources(): File? = listOf(File("src/main/kotlin"), File("app/src/main/kotlin")).firstOrNull { it.isDirectory }

    @Test
    fun `no app code takes the queue lock itself`() {
        val root = sources() ?: return
        val offenders = root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .flatMap { f -> f.readLines().mapIndexedNotNull { i, line -> if (takesTheQueueLock.containsMatchIn(line)) "${f.path}:${i + 1}" else null } }
            .toList()
        assertEquals(emptyList(), offenders, "use OutboxManager.cancelWhere or OutboxManager.exclusively: they take the database first, then the queue lock")
    }

    @Test
    fun `the check knows the ways the queue lock used to be taken`() {
        for (line in listOf(
            "        synchronized(outbox) {",
            "                synchronized (outbox) {",
            "        kotlin.synchronized(sl.outbox) {",
            "        val n = synchronized(this.parentOutbox) { 1 }",
        )) assertTrue(takesTheQueueLock.containsMatchIn(line), line)
        for (line in listOf(
            "    fun cancelRotation(nowMs: Long): Boolean = synchronized(lock) {",
            "        synchronized(planLock) { removeMemberLocked(group, memberId) }",
            "        val cancelled = outbox.exclusively {",
            "        // dřív: synchronized(outboxLock)",
        )) assertTrue(!takesTheQueueLock.containsMatchIn(line), line)
    }
}
