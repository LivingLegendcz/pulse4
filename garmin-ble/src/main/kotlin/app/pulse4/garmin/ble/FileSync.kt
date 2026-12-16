package app.pulse4.garmin.ble

import java.io.ByteArrayOutputStream

/** Evidence už stažených souborů (v aplikaci v DB, v testech v paměti). */
interface SyncLedger {
    fun isSynced(key: String): Boolean
    fun markSynced(key: String, syncedAtMs: Long)
}

class InMemorySyncLedger : SyncLedger {
    private val keys = HashMap<String, Long>()
    override fun isSynced(key: String) = key in keys
    override fun markSynced(key: String, syncedAtMs: Long) {
        keys[key] = syncedAtMs
    }
    val size: Int get() = keys.size
}

data class FileSyncOptions(
    /** Druhy souborů ke stažení. Výchozí: vše kromě konfigurace (obsah se pozná až při parsování). */
    val kinds: Set<FitFileTypes.Kind> = setOf(
        FitFileTypes.Kind.ACTIVITY,
        FitFileTypes.Kind.MONITORING,
        FitFileTypes.Kind.SLEEP,
        FitFileTypes.Kind.HRV_STATUS,
        FitFileTypes.Kind.METRICS,
        FitFileTypes.Kind.OTHER,
    ),
    /** Starší soubory se přeskočí (první synchronizace nemusí tahat celou paměť hodinek). */
    val notBeforeMs: Long? = null,
    val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
    val maxFiles: Int = 500,
    /**
     * Po stažení označit soubor v hodinkách jako archivovaný. Vypnuto: pulse4 hodinky nemění a stažené soubory
     * eviduje sám. Zapnout až po ověření příznaku záznamem z hodinek.
     */
    val archiveAfterDownload: Boolean = false,
    val chunkTimeoutMs: Long = 20_000,
    val maxResends: Int = 3,
)

private const val DEFAULT_MAX_FILE_BYTES = 16L shl 20

data class DownloadedFile(val entry: DirectoryEntry, val bytes: ByteArray)

data class FileSyncReport(
    val directorySize: Int,
    val downloaded: Int,
    val skippedAlreadySynced: Int,
    val skippedFiltered: Int,
    val failed: List<Pair<DirectoryEntry, String>>,
    /** Soubory, jejichž obsah už přišel jinou cestou (USB-C kabelem): přenos skončil po začátku souboru. */
    val skippedSameContent: Int = 0,
    /** Soubory, jejichž stažení pokračovalo od místa, kde se minule přerušilo. */
    val resumed: Int = 0,
)

/**
 * Přenos souborů přes GFDI: adresář (index 0), stažení po částech s průběžnou kontrolou CRC a potvrzováním,
 * evidence stažených souborů. Každá část se potvrdí s dalším očekávaným posunem; při nesouhlasu CRC nebo posunu
 * se požádá o opakování od posledního dobrého místa.
 *
 * Přerušené stažení (konec okna workeru, ztráta spojení) se uloží do [partials] a příště pokračuje od posledního
 * ověřeného místa (`DownloadRequest` s posunem a semínkem CRC); dřív začínal každý pokus od nuly, takže soubor, který
 * se nestihl stáhnout za jeden běh, se nestáhl nikdy. Hodinky, které pokračování odmítnou nebo začnou znovu od nuly,
 * dostanou soubor celý. Rozpracované soubory jdou až za nové, aby je nezdržely.
 */
class FileSync(
    private val session: GfdiSession,
    private val clock: () -> Long = System::currentTimeMillis,
    private val partials: PartialDownloadStore = PartialDownloadStore.NONE,
) {

    suspend fun directory(): List<DirectoryEntry> = DirectoryEntry.parseAll(download(DIRECTORY_INDEX, MAX_DIRECTORY_BYTES))

    suspend fun download(fileIndex: Int, maxBytes: Long, options: FileSyncOptions = FileSyncOptions()): ByteArray =
        checkNotNull(receive(Attempt(fileIndex, maxBytes, options)).bytes)

    /** Jedno stažení souboru: od začátku, nebo od ověřeného začátku [resume] z přerušeného pokusu. */
    private class Attempt(
        val fileIndex: Int,
        val maxBytes: Long,
        val options: FileSyncOptions,
        val resume: PartialDownload? = null,
        /** Po přijetí začátku souboru: `true` = tento obsah už je stažený, přenos se přeruší. */
        val knownContent: ((fileSize: Long, head: ByteArray) -> Boolean)? = null,
        /** Stažení se přerušilo (chyba, odpojení, zrušení): ověřený začátek k pozdějšímu pokračování. */
        val interrupted: ((PartialDownload) -> Unit)? = null,
    ) {
        fun fromStart() = Attempt(fileIndex, maxBytes, options, null, knownContent, interrupted)
    }

    /** Výsledek stažení: obsah (`null` = obsah už je stažený) a posun, od kterého hodinky skutečně pokračovaly. */
    private class Outcome(val bytes: ByteArray?, val continuedFrom: Int)

    /** Hodinky pokračování odmítly nebo k němu poslaly nesouhlasná data; soubor se stáhne od začátku. */
    private class ResumeRefused(reason: String) : RuntimeException(reason)

    /** Přijatá část souboru a její průběžné CRC. */
    private class Received(val total: Long, resume: PartialDownload?) {
        private val out = ByteArrayOutputStream(total.toInt().coerceAtLeast(0))
        var crc: Int = 0
            private set
        var continuedFrom: Int = 0
            private set

        init {
            if (resume != null) {
                out.write(resume.bytes)
                crc = resume.crc
                continuedFrom = resume.bytes.size
            }
        }

        val size: Int get() = out.size()

        fun append(data: ByteArray, newCrc: Int) {
            out.write(data)
            crc = newCrc
        }

        fun restart() {
            out.reset()
            crc = 0
            continuedFrom = 0
        }

        fun bytes(): ByteArray = out.toByteArray()

        /** Nové CRC, když [part] je další očekávaná část a sedí; jinak `null` (o část se požádá znovu). */
        fun crcIfNext(part: FileTransferData): Int? {
            val newCrc = GarminCrc.update(crc, part.data)
            val next = part.offset == size.toLong() && size + part.data.size <= total && newCrc == part.crc
            return if (next) newCrc else null
        }

        /** Rozpracovaný stav, když je co uložit. */
        fun partial(): PartialDownload? = if (size >= MIN_RESUME_BYTES && size < total) PartialDownload(total, crc, bytes()) else null
    }

    /** Jednorázová kontrola začátku souboru proti evidenci obsahu, dokud v přenosu ještě něco zbývá. */
    private class HeadCheck(private val known: ((fileSize: Long, head: ByteArray) -> Boolean)?, r: Received) {
        private var done = known == null || r.size >= FitContentKey.prefixLength(r.total)

        /** `true` = obsah už je stažený a přenos se má přerušit. */
        fun alreadyHave(r: Received): Boolean {
            if (done || r.size < FitContentKey.prefixLength(r.total)) return false
            done = true
            return r.size < r.total && known?.invoke(r.total, r.bytes()) == true
        }
    }

    @Suppress("ThrowsCount") // každá chyba přenosu má vlastní srozumitelnou zprávu do diagnostiky
    private suspend fun receive(a: Attempt): Outcome {
        // Blok přerušeného přenosu, který dorazil pozdě, by se jinak vydával za začátek tohoto souboru.
        session.discardReceived { it.id == GfdiId.FILE_TRANSFER_DATA }
        val resume = a.resume
        val request = if (resume == null) {
            DownloadRequest(a.fileIndex)
        } else {
            DownloadRequest(a.fileIndex, dataOffset = resume.bytes.size.toLong(), newTransfer = false, crcSeed = resume.crc)
        }
        session.send(request.toMessage())
        val resp = DownloadResponse.parse(session.expectResponse(GfdiId.DOWNLOAD_REQUEST))
        if (!resp.ok) {
            val why = "stav ${resp.status}/${resp.downloadStatus}"
            throw if (resume != null) ResumeRefused(why) else GarminProtocolException("Hodinky odmítly stažení souboru ${a.fileIndex} ($why)")
        }
        val total = if (resume == null) resp.fileSize else resumedTotal(resume, resp.fileSize)
        if (total == null) {
            session.send(FileTransferData.ack(resume?.bytes?.size?.toLong() ?: 0L, FileTransferData.TRANSFER_ABORT))
            throw ResumeRefused("velikost ${resp.fileSize} B")
        }
        if (total > a.maxBytes) throw GarminProtocolException("Soubor ${a.fileIndex} je větší než limit ($total B)")
        val received = Received(total, resume)
        var finished = false
        try {
            val bytes = transfer(a, received)
            finished = true
            return Outcome(bytes, received.continuedFrom)
        } finally {
            if (!finished) received.partial()?.let { a.interrupted?.invoke(it) }
        }
    }

    /** Hodinky na pokračování hlásí celkovou, nebo zbývající velikost; jiná hodnota znamená jiný soubor. */
    private fun resumedTotal(resume: PartialDownload, reported: Long): Long? = when (reported) {
        resume.fileSize, resume.fileSize - resume.bytes.size -> resume.fileSize
        else -> null
    }

    private suspend fun transfer(a: Attempt, r: Received): ByteArray? {
        val head = HeadCheck(a.knownContent, r)
        var resends = 0
        var accepted = 0
        var stop = false
        while (r.size < r.total && !stop) {
            val part = FileTransferData.parse(session.expect(a.options.chunkTimeoutMs) { it.id == GfdiId.FILE_TRANSFER_DATA })
            // Hodinky, které pokračování neumí, začnou znovu od nuly: pak se soubor bere celý od začátku.
            if (accepted == 0 && part.offset == 0L) r.restart()
            val newCrc = r.crcIfNext(part)
            if (newCrc == null) {
                rejectPart(a, r.size.toLong(), ++resends, resumedWithoutProgress = a.resume != null && accepted == 0)
            } else {
                r.append(part.data, newCrc)
                accepted++
                resends = 0
                // Celý soubor posoudí volající; přerušit má smysl jen přenos, ve kterém ještě něco zbývá.
                stop = head.alreadyHave(r)
                session.send(FileTransferData.ack(r.size.toLong(), if (stop) FileTransferData.TRANSFER_ABORT else FileTransferData.TRANSFER_OK))
            }
        }
        return if (stop) null else r.bytes()
    }

    /** Vadná nebo nečekaná část: požádat o opakování, po [FileSyncOptions.maxResends] pokusech přenos ukončit. */
    @Suppress("ThrowsCount")
    private suspend fun rejectPart(a: Attempt, expectedOffset: Long, resends: Int, resumedWithoutProgress: Boolean) {
        if (resends <= a.options.maxResends) {
            session.send(FileTransferData.ack(expectedOffset, FileTransferData.TRANSFER_RESEND))
            return
        }
        session.send(FileTransferData.ack(expectedOffset, FileTransferData.TRANSFER_ABORT))
        if (resumedWithoutProgress) throw ResumeRefused("data od posunu $expectedOffset nesouhlasí")
        throw GarminProtocolException("Přenos souboru ${a.fileIndex} selhal na posunu $expectedOffset")
    }

    /** Stáhne soubor z adresáře, přerušené stažení dokončí od uloženého místa. */
    private suspend fun fetch(e: DirectoryEntry, options: FileSyncOptions, ledger: SyncLedger): Outcome {
        val key = e.ledgerKey
        val known = { size: Long, head: ByteArray -> ledger.isSynced(FitContentKey.of(size, head)) }
        val stored = partials.load(key)
        val usable = stored?.takeIf { it.fileSize == e.fileSize && it.bytes.size.toLong() in 1 until e.fileSize }
        if (stored != null && usable == null) partials.clear(key)
        val attempt = Attempt(e.fileIndex, options.maxFileBytes, options, usable, known) { partials.save(key, it) }
        val outcome = when {
            usable == null -> receive(attempt)
            usable.bytes.size >= FitContentKey.prefixLength(e.fileSize) && known(e.fileSize, usable.bytes) -> Outcome(null, 0)
            else -> try {
                receive(attempt)
            } catch (@Suppress("SwallowedException") refused: ResumeRefused) {
                // Uložený začátek se zahodí a soubor se stáhne celý; důvod odmítnutí nic dalšího nemění.
                partials.clear(key)
                receive(attempt.fromStart())
            }
        }
        partials.clear(key)
        return outcome
    }

    /**
     * Stáhne nové soubory a každý předá [onFile]. Soubor se zapíše do evidence až po úspěšném zpracování, takže
     * pád aplikace uprostřed znamená jen opakované stažení, ne ztrátu dat. Do evidence jde i klíč obsahu
     * ([FitContentKey]): soubor, který už přišel jinou cestou (USB-C), se po prvních bajtech přestane stahovat.
     */
    suspend fun syncNewFiles(
        ledger: SyncLedger,
        options: FileSyncOptions = FileSyncOptions(),
        onFile: suspend (DownloadedFile) -> Unit,
    ): FileSyncReport {
        val dir = directory()
        val selection = select(dir, ledger, options)
        val failed = ArrayList<Pair<DirectoryEntry, String>>()
        var downloaded = 0
        var sameContent = 0
        var resumed = 0
        for (e in order(selection.candidates, options)) {
            try {
                val got = fetch(e, options, ledger)
                if (got.continuedFrom > 0) resumed++
                if (deliver(e, got.bytes, ledger, onFile)) downloaded++ else sameContent++
                if (options.archiveAfterDownload) {
                    session.send(SetFileFlags(e.fileIndex, SetFileFlags.ARCHIVE).toMessage())
                    session.expectResponse(GfdiId.SET_FILE_FLAG)
                }
            } catch (ex: GarminProtocolException) {
                failed += e to (ex.message ?: "chyba protokolu")
            }
        }
        session.send(if (failed.isEmpty()) SystemEvent.SYNC_COMPLETE.toMessage() else SystemEvent.SYNC_FAIL.toMessage())
        return FileSyncReport(dir.size, downloaded, selection.already, selection.filtered, failed, sameContent, resumed)
    }

    private class Selection(val candidates: List<DirectoryEntry>, val already: Int, val filtered: Int)

    private fun select(dir: List<DirectoryEntry>, ledger: SyncLedger, options: FileSyncOptions): Selection {
        var already = 0
        var filtered = 0
        val candidates = dir.filter { e ->
            val ok = e.isFit && e.kind in options.kinds && e.fileSize in 1..options.maxFileBytes &&
                (options.notBeforeMs == null || (e.dateEpochMs ?: Long.MAX_VALUE) >= options.notBeforeMs)
            when {
                !ok -> { filtered++; false }
                ledger.isSynced(e.ledgerKey) -> { already++; false }
                else -> true
            }
        }
        return Selection(candidates, already, filtered)
    }

    /**
     * Pořadí stahování: nejstarší první, přerušené soubory až za novými, aby velký soubor, který se nestihne stáhnout
     * za jeden běh, nové soubory nezdržel. Rozpracovaná stažení souborů, které hodinky už nenabízejí nebo které jsou
     * mezitím stažené, se zahodí.
     */
    private fun order(candidates: List<DirectoryEntry>, options: FileSyncOptions): List<DirectoryEntry> {
        val inProgress = partials.keys()
        (inProgress - candidates.mapTo(HashSet()) { it.ledgerKey }).forEach(partials::clear)
        return candidates.sortedWith(compareBy<DirectoryEntry> { it.ledgerKey in inProgress }.thenBy { it.garminDate })
            .take(options.maxFiles)
    }

    /**
     * Předá stažený soubor ke zpracování a zapíše ho do evidence. @return `false`, když stejný obsah už přišel
     * jinou cestou ([bytes] `null` = poznal se už podle začátku): pak se jen zapíše i tento záznam adresáře.
     */
    private suspend fun deliver(e: DirectoryEntry, bytes: ByteArray?, ledger: SyncLedger, onFile: suspend (DownloadedFile) -> Unit): Boolean {
        val contentKey = bytes?.let { FitContentKey.of(it.size.toLong(), it) }
        val fresh = contentKey != null && !ledger.isSynced(contentKey)
        if (fresh) onFile(DownloadedFile(e, checkNotNull(bytes)))
        val now = clock()
        ledger.markSynced(e.ledgerKey, now)
        if (contentKey != null) ledger.markSynced(contentKey, now)
        return fresh
    }

    companion object {
        const val DIRECTORY_INDEX = 0
        const val MAX_DIRECTORY_BYTES = 1L * 1024 * 1024

        /** Menší rozpracovaný začátek nemá cenu ukládat: stáhne se znovu za pár sekund. */
        const val MIN_RESUME_BYTES = 4 * 1024
    }
}
