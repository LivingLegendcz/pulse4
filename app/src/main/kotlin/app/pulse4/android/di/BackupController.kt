package app.pulse4.android.di

import android.content.ContentResolver
import android.net.Uri
import android.provider.DocumentsContract
import app.pulse4.backup.BackupArchive
import app.pulse4.backup.BackupException
import app.pulse4.backup.WrittenArchive
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.runCatchingLogged
import app.pulse4.domain.tr
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** Krok zálohy nebo obnovy, který právě běží. */
enum class BackupStep {
    PREPARING,
    SAVING,

    /** Čte vybranou zálohu a zjišťuje, co by obnova udělala; do databáze se nic nezapíše. */
    CHECKING,
    RESTORING,
}

/** Proč se akce nepovedla; text pro uživatele k tomu vybírá karta zálohy. */
enum class BackupProblem {
    /** Zálohu se nepodařilo vytvořit (chyba dat, plné úložiště). */
    EXPORT_FAILED,

    /** Připravená záloha už v telefonu není; dokument vytvořený dialogem byl smazán, aby nezůstal prázdný soubor. */
    PREPARED_MISSING,

    /** Do vybraného umístění nejde zapsat; nedopsaný dokument byl smazán. */
    WRITE_FAILED,

    /** Zapsaný soubor se liší od připravené zálohy; byl smazán. */
    COPY_MISMATCH,

    /** Soubor je zapsaný, ale nejde zpětně přečíst, takže ho nelze ověřit. */
    NOT_VERIFIED,

    /** Chybí heslo (pole je prázdné, například po obnovení aplikace systémem). */
    PASSPHRASE_MISSING,

    /** Vybraný soubor nejde přečíst. */
    READ_FAILED,

    /** Špatné heslo, poškozený nebo cizí archiv, nebo archiv z novější verze aplikace. */
    BAD_ARCHIVE,

    /** Obnova selhala z jiného důvodu; do databáze se nic nezapsalo. */
    RESTORE_FAILED,

    /** V telefonu chybí systémový dialog pro výběr souboru. */
    PICKER_UNAVAILABLE,

    /** Review G-01: identitu teď nejde přibalit (probíhá změna klíče, převzetí, nebo už byla předána); důvod v detailu. */
    HANDOVER_REFUSED,

    /** Review G-01: tento telefon identitu ze zálohy převzít nemůže (už má vlastní kontakty, vazby nebo sdílení); důvod v detailu. */
    TAKEOVER_REFUSED,

    /** Review G-01: starý telefon identitu dál používal; převzít ji jde, až uživatel potvrdí, že starý telefon už není. */
    TAKEOVER_NEEDS_CONFIRMATION,

    /** Review G-01: vybraná záloha identitu nenese. */
    NO_IDENTITY_IN_BACKUP,
}

/** Výsledek poslední akce; karta ho ukazuje, dokud uživatel nezačne další. */
sealed interface BackupOutcome {
    /** [identity]: co záloha nese z identity; po [IdentityExport.MOVE] ji tento telefon už nepoužívá (review G-01). */
    data class Saved(val bytes: Long, val identity: IdentityExport = IdentityExport.NONE) : BackupOutcome
    data class Restored(val summary: RestoreSummary) : BackupOutcome
    data class Failed(val problem: BackupProblem, val detail: String? = null) : BackupOutcome
}

/** Záloha zapsaná a ověřená v soukromé mezipaměti, která čeká, až uživatel vybere umístění. */
data class PreparedBackup(val path: String, val bytes: Long, val offered: Boolean, val identity: IdentityExport = IdentityExport.NONE)

/**
 * Šestý bezpečnostní audit, nález 15: vybraná záloha zkopírovaná do soukromé mezipaměti a to, co by její obnova
 * udělala. Čeká na potvrzení uživatele; obnoví se přesně tato kopie, ne znovu přečtený dokument.
 */
data class RestorePreview(
    val path: String,
    val plan: RestorePlan,
    /** Uživatel přišel přes „Obnovit a převzít identitu“. */
    val takeover: Boolean,
)

data class BackupUiState(
    val step: BackupStep? = null,
    val prepared: PreparedBackup? = null,
    val outcome: BackupOutcome? = null,
    val preview: RestorePreview? = null,
) {
    val busy: Boolean get() = step != null
}

/** Dokument, který uživatel vybral v systémovém dialogu; adresa je text jeho Uri. */
internal interface BackupDocuments {
    /** `null`, když poskytovatel proud nevydal. */
    fun openForWrite(document: String): OutputStream?
    fun openForRead(document: String): InputStream?

    /** Smaže dokument; `false`, když to poskytovatel neumí nebo mazání selhalo. */
    fun delete(document: String): Boolean
}

/**
 * Záloha a obnova mimo životní cyklus obrazovky (G-V02). Stav dřív žil v `remember` uvnitř karty: když systém
 * aktivitu při otevřeném dialogu znovu vytvořil, zůstal po „Uložit“ prázdný soubor bez hlášky a obnova hlásila
 * špatné heslo. Teď:
 * - záloha se nejdřív celá zapíše a ověří v soukromé mezipaměti ([BackupWorkFiles]); karta si přes znovuvytvoření
 *   aktivity i procesu drží jen cestu k ní,
 * - kopie do vybraného dokumentu běží v rozsahu aplikace, zapsaný dokument se přečte zpět a porovná otiskem
 *   (velikost + SHA-256) a úspěch se hlásí až potom; každá chyba je vidět a nedopsaný dokument se smaže,
 * - běží vždy jen jedna akce, další ťuknutí se ignoruje,
 * - obnova si dokument nejdřív zkopíruje, aby transakce databáze nečekala na pomalého poskytovatele,
 * - obnova má dva kroky (šestý bezpečnostní audit, nález 15): [preview] zálohu jen přečte a řekne, co by obnova
 *   udělala, a teprve [confirmRestore] po výslovném potvrzení uživatele něco zapíše. Jiná cesta k obnově tu není.
 */
class BackupController internal constructor(
    private val service: BackupService,
    documents: BackupDocuments,
    workDir: File,
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
    /** Review G-01: the phone stops using its identity when a backup carries it away. */
    private val handover: IdentityHandoverControl? = null,
) {
    constructor(sl: ServiceLocator) : this(
        service = sl.backupService,
        documents = ResolverBackupDocuments(sl.context.contentResolver),
        workDir = File(sl.context.cacheDir, WORK_DIR),
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        handover = sl.identityTransfer,
    )

    private val files = BackupWorkFiles(workDir, nowMs)
    private val transfer = BackupTransfer(service, documents, files)
    private val _state = MutableStateFlow(BackupUiState())
    val state: StateFlow<BackupUiState> = _state.asStateFlow()

    init {
        scope.launch { files.sweep(STALE_AFTER_MS) }
    }

    /**
     * Vytvoří zálohu v soukromé mezipaměti. Heslo po použití přepíše. Když už něco běží, neudělá nic.
     *
     * Review G-01: [identity] přibalí identitu. Při [IdentityExport.MOVE] ji telefon přestane používat ještě před
     * zápisem (záloha tak zachytí konečný stav a dva telefony nikdy nemluví za jednu identitu); když se záloha
     * nepovede nebo ji uživatel zahodí, identita se tu zase používá. [IdentityExport.RECOVERY] telefon nezastaví,
     * obnova pak chce potvrzení, že starý telefon už není ([IdentityTakeover.OLD_PHONE_GONE]).
     */
    fun prepare(passphrase: CharArray, identity: IdentityExport = IdentityExport.NONE): Job? =
        launchStep(BackupStep.PREPARING, passphrase, { it.prepared == null && it.preview == null }) {
            files.sweep(0)
            val refused = if (identity == IdentityExport.NONE) null else handoverRefusal(handover)
            if (refused != null) return@launchStep BackupUiState(outcome = BackupOutcome.Failed(BackupProblem.HANDOVER_REFUSED, refused.name))
            val moving = identity == IdentityExport.MOVE
            if (moving) handover?.freeze(nowMs())
            runCatchingLogged(TAG, "backup export") { files.create(identity) { file -> service.exportTo(file, passphrase, identity) } }.fold(
                onSuccess = { BackupUiState(prepared = it) },
                onFailure = {
                    if (moving) handover?.resume()
                    BackupUiState(outcome = BackupOutcome.Failed(BackupProblem.EXPORT_FAILED, describeFailure(it)))
                },
            )
        }

    /** Karta otevřela dialog „kam uložit“: podruhé se sám neotevře, dál už jen tlačítkem. */
    fun pickerOffered() = _state.update { it.copy(prepared = it.prepared?.copy(offered = true)) }

    /** Systémový dialog se nepodařilo otevřít. */
    fun pickerUnavailable() = _state.update {
        if (it.busy) it else it.copy(outcome = BackupOutcome.Failed(BackupProblem.PICKER_UNAVAILABLE))
    }

    /**
     * Výsledek dialogu „kam uložit“. [savedPath] je cesta připravené zálohy, kterou si karta drží i přes znovuvytvoření
     * procesu; [document] je `null`, když uživatel dialog zavřel (připravená záloha pak zůstává k dispozici).
     */
    fun locationPicked(savedPath: String?, document: String?): Job? = if (document == null) {
        scope.launch {
            val found = savedPath?.let(files::find)
            if (found != null) _state.update { if (it.busy || it.prepared != null) it else it.copy(prepared = found) }
        }
    } else {
        launchStep(BackupStep.SAVING, null, { true }) { before ->
            // Review G-01: a backup that moves the identity leaves the phone only while the phone stays stopped.
            val saved = transfer.save(before.prepared ?: savedPath?.let(files::find), document, identityAway = handover?.handedOver() != false)
            if ((saved.outcome as? BackupOutcome.Saved)?.identity == IdentityExport.MOVE) handover?.moveSaved(nowMs())
            saved
        }
    }

    /**
     * Review G-01: „Používat identitu zase tady“. Připravená záloha s přesunem identity, která v telefonu ještě čeká,
     * se nejdřív smaže: uložená později by dala identitu jinému telefonu bez jediné otázky, zatímco ji používá tento.
     * Když zrovna běží jiná akce (třeba se ta záloha ukládá), neudělá nic.
     */
    fun resumeIdentity(): Job = scope.launch {
        val before = _state.getAndUpdate { state ->
            if (state.busy) state else state.copy(prepared = state.prepared?.takeIf { it.identity != IdentityExport.MOVE })
        }
        if (!before.busy) {
            files.deleteMoves()
            handover?.resume()
        }
    }

    /** Zahodí připravenou zálohu. Identita, kterou nesla, se tu zase používá: záloha telefon neopustila. */
    fun discard(): Job = scope.launch {
        val before = _state.getAndUpdate { if (it.busy) it else BackupUiState() }
        if (!before.busy) {
            before.prepared?.let { files.file(it.path)?.delete() }
            before.preview?.let { files.scratchFile(it.path)?.delete() }
            if (before.prepared?.identity == IdentityExport.MOVE) handover?.resume()
        }
    }

    /**
     * První krok obnovy z dokumentu, který uživatel vybral ([document] je `null`, když dialog zavřel): zálohu
     * zkopíruje, ověří heslo a celistvost a zjistí, co by obnova udělala ([RestorePreview] ve stavu). Do databáze se
     * nezapíše nic. Heslo po použití přepíše. Prázdné heslo není „špatné heslo“: uživatel ho má jen zadat znovu.
     * [takeover]: uživatel chce ze zálohy převzít i identitu (review G-01).
     */
    fun preview(document: String?, passphrase: CharArray, takeover: Boolean = false): Job? = when {
        document == null -> null.also { passphrase.fill(WIPED) }
        passphrase.isEmpty() -> null.also {
            _state.update { if (it.busy) it else it.copy(outcome = BackupOutcome.Failed(BackupProblem.PASSPHRASE_MISSING)) }
        }
        else -> launchStep(BackupStep.CHECKING, passphrase, { it.prepared == null && it.preview == null }) {
            transfer.preview(document, passphrase, takeover)
        }
    }

    /**
     * Druhý krok: uživatel náhled potvrdil. Obnoví přesně tu kopii, kterou náhled četl, a smaže ji. Bez náhledu
     * neudělá nic. [takeover] je [IdentityTakeover.NONE], pokud náhled nebyl pro převzetí identity.
     */
    fun confirmRestore(passphrase: CharArray, takeover: IdentityTakeover = IdentityTakeover.NONE): Job? = when {
        passphrase.isEmpty() -> null.also {
            _state.update { if (it.busy) it else it.copy(outcome = BackupOutcome.Failed(BackupProblem.PASSPHRASE_MISSING)) }
        }
        else -> launchStep(BackupStep.RESTORING, passphrase, { it.preview != null }) { before ->
            val previewed = checkNotNull(before.preview)
            // Co uživatel potvrdil jako prostou obnovu, identitu nepřevezme, ani kdyby si o to volající řekl.
            val mode = if (previewed.takeover) takeover else IdentityTakeover.NONE
            BackupUiState(outcome = transfer.restoreCopy(files.scratchFile(previewed.path), passphrase, mode))
        }
    }

    /** Uživatel náhled zavřel: nic se neobnoví a kopie zálohy se smaže. */
    fun cancelRestore(): Job = scope.launch {
        val before = _state.getAndUpdate { if (it.busy) it else it.copy(preview = null) }
        if (!before.busy) before.preview?.let { files.scratchFile(it.path)?.delete() }
    }

    private fun launchStep(
        step: BackupStep,
        secret: CharArray?,
        allowed: (BackupUiState) -> Boolean,
        work: (BackupUiState) -> BackupUiState,
    ): Job? {
        val before = begin(step, allowed)
        if (before == null) secret?.fill(WIPED)
        return before?.let {
            scope.launch {
                try {
                    _state.value = work(before)
                } finally {
                    secret?.fill(WIPED)
                    // Ani neočekávaná chyba nesmí nechat kartu natrvalo „pracující“.
                    _state.update { if (it.busy) before else it }
                }
            }
        }
    }

    /** Přepne do běžícího kroku, jen když nic neběží a [allowed] souhlasí; vrací stav před přepnutím. */
    private fun begin(step: BackupStep, allowed: (BackupUiState) -> Boolean): BackupUiState? {
        var before: BackupUiState
        var free: Boolean
        do {
            before = _state.value
            free = !before.busy && allowed(before)
        } while (free && !_state.compareAndSet(before, before.copy(step = step, outcome = null)))
        return before.takeIf { free }
    }

    private companion object {
        const val TAG = "BackupController"
        const val WORK_DIR = "backup"
        const val WIPED = '\u0000'
        const val STALE_AFTER_MS = 24L * 60 * 60 * 1000
    }
}

/** Why the identity cannot go into a backup now; `null` when it can. */
private fun handoverRefusal(control: IdentityHandoverControl?): HandoverCheck? =
    if (control == null) HandoverCheck.NO_IDENTITY else control.handoverCheck().takeIf { it != HandoverCheck.OK }

/** Krátký technický důvod chyby pro uživatele (hlášky archivu jsou česky, systémové tak, jak je systém vydal). */
internal fun describeFailure(error: Throwable): String =
    (error.message?.takeIf { it.isNotBlank() } ?: error.javaClass.simpleName).take(MAX_FAILURE_DETAIL_CHARS)

private const val MAX_FAILURE_DETAIL_CHARS = 200

/** Blokující práce zálohy: kopie do dokumentu s ověřením a obnova z dokumentu. Volá se jen z [BackupController]. */
internal class BackupTransfer(
    private val service: BackupService,
    private val documents: BackupDocuments,
    private val files: BackupWorkFiles,
) {
    /** Zkopíruje připravenou zálohu do [document] a ověří ji. Při neúspěchu připravená záloha zůstává pro další pokus. */
    fun save(prepared: PreparedBackup?, document: String, identityAway: Boolean = true): BackupUiState {
        val file = prepared?.let { files.file(it.path) }
        // Review G-01: the phone uses the identity again (it was taken back while this file waited). Saved now, the
        // file would say "the old phone stopped" and another phone would take the identity over without a question.
        val stale = file != null && prepared.identity == IdentityExport.MOVE && !identityAway
        val failure = when {
            file == null -> SaveFailure(BackupProblem.PREPARED_MISSING)
            stale -> SaveFailure(BackupProblem.HANDOVER_REFUSED, HandoverCheck.IN_USE_AGAIN.name)
            else -> copyAndVerify(file, document)
        }
        if (failure != null) discardUnusable(document, failure)
        if (failure == null || stale) file?.delete()
        return saved(prepared?.takeIf { file != null && !stale }, failure, prepared)
    }

    /** The state after a save: [retry] is the prepared backup that stays on offer after a failure. */
    private fun saved(retry: PreparedBackup?, failure: SaveFailure?, prepared: PreparedBackup?): BackupUiState = if (failure == null) {
        BackupUiState(outcome = BackupOutcome.Saved(prepared?.bytes ?: 0, identity = prepared?.identity ?: IdentityExport.NONE))
    } else {
        BackupUiState(prepared = retry?.copy(offered = true), outcome = BackupOutcome.Failed(failure.problem, failure.detail))
    }

    private class SaveFailure(val problem: BackupProblem, val detail: String? = null, val documentWritten: Boolean = false)

    private fun copyAndVerify(file: File, document: String): SaveFailure? {
        var opened = false
        val written = runCatchingLogged(TAG, "backup copy") {
            val expected = file.inputStream().use(BackupArchive::fingerprint)
            val out = documents.openForWrite(document) ?: throw IOException(tr("Poskytovatel úložiště soubor neotevřel", "The storage provider did not open the file"))
            opened = true
            out.use { target ->
                file.inputStream().use { it.copyTo(target, BackupArchive.CHUNK_BYTES) }
                target.flush()
                // U místního souboru vynutí zápis na disk; roura ke cloudovému poskytovateli to neumí.
                runCatchingCancellable { (target as? FileOutputStream)?.fd?.sync() }
            }
            expected
        }
        val expected = written.getOrNull()
            ?: return SaveFailure(BackupProblem.WRITE_FAILED, written.exceptionOrNull()?.let(::describeFailure), opened)
        // Úspěch se hlásí až podle toho, co v dokumentu opravdu je: velikost a SHA-256 celého souboru.
        val actual = runCatchingLogged(TAG, "backup read-back") {
            documents.openForRead(document)?.use(BackupArchive::fingerprint)
        }.getOrNull()
        return when {
            actual == null -> SaveFailure(BackupProblem.NOT_VERIFIED, documentWritten = true)
            !actual.matches(expected) -> SaveFailure(BackupProblem.COPY_MISMATCH, documentWritten = true)
            else -> null
        }
    }

    /**
     * Po nepovedeném uložení nesmí zůstat prázdný nebo neúplný soubor se správným jménem. Dokument, do kterého se
     * nezačalo zapisovat a který není prázdný, je ale starší soubor uživatele (zvolil přepsání): ten se nemaže.
     * Soubor, který jen nejde zpětně přečíst, může být v pořádku, proto také zůstává.
     */
    private fun discardUnusable(document: String, failure: SaveFailure) {
        if (failure.problem == BackupProblem.NOT_VERIFIED) return
        runCatchingLogged(TAG, "delete unfinished backup document") {
            val unusable = failure.documentWritten || documents.openForRead(document)?.use { it.read() < 0 } == true
            if (unusable) documents.delete(document)
        }
    }

    /**
     * Zkopíruje dokument do mezipaměti a zjistí, co by jeho obnova udělala ([BackupService.preview]); nic nezapíše.
     * Kopie zůstává jen tehdy, když je co potvrdit.
     */
    fun preview(document: String, passphrase: CharArray, takeover: Boolean): BackupUiState {
        val copy = files.scratch()
        val read = runCatchingLogged(TAG, "backup read") {
            val input = documents.openForRead(document) ?: throw IOException(tr("Poskytovatel úložiště soubor neotevřel", "The storage provider did not open the file"))
            input.use { source -> copy.outputStream().use { source.copyTo(it, BackupArchive.CHUNK_BYTES) } }
        }
        val failure = read.exceptionOrNull()?.let { BackupOutcome.Failed(BackupProblem.READ_FAILED, describeFailure(it)) }
        val plan = if (failure != null) null else runCatchingLogged(TAG, "backup preview") {
            copy.inputStream().use { service.preview(it, passphrase, takeover) }
        }
        val checked = plan?.getOrNull()
        if (checked == null) copy.delete()
        return when {
            failure != null -> BackupUiState(outcome = failure)
            checked != null -> BackupUiState(preview = RestorePreview(copy.path, checked, takeover))
            else -> BackupUiState(outcome = plan?.exceptionOrNull()?.let { BackupOutcome.Failed(restoreProblem(it), describeFailure(it)) })
        }
    }

    /** Obnoví z kopie, kterou četl náhled, a smaže ji; celá obnova je jedna transakce ([BackupService.restore]). */
    fun restoreCopy(copy: File?, passphrase: CharArray, takeover: IdentityTakeover): BackupOutcome {
        if (copy == null) return BackupOutcome.Failed(BackupProblem.READ_FAILED)
        try {
            return runCatchingLogged(TAG, "backup restore") { copy.inputStream().use { service.restore(it, passphrase, takeover) } }.fold(
                onSuccess = { BackupOutcome.Restored(it) },
                onFailure = { BackupOutcome.Failed(restoreProblem(it), describeFailure(it)) },
            )
        } finally {
            copy.delete()
        }
    }

    private fun restoreProblem(error: Throwable): BackupProblem = when {
        error !is IdentityTakeoverRefused -> if (error is BackupException) BackupProblem.BAD_ARCHIVE else BackupProblem.RESTORE_FAILED
        error.check == null -> BackupProblem.NO_IDENTITY_IN_BACKUP
        error.check == TakeoverCheck.OLD_PHONE_NOT_CONFIRMED -> BackupProblem.TAKEOVER_NEEDS_CONFIRMATION
        else -> BackupProblem.TAKEOVER_REFUSED
    }

    private companion object {
        const val TAG = "BackupController"
    }
}

/**
 * Soubory zálohy v soukromé mezipaměti aplikace. Připravená záloha (šifrovaná heslem uživatele) tu čeká na výběr
 * umístění; pracovní kopie slouží obnově. Hotové jméno dostane jen úplný a ověřený archiv.
 */
internal class BackupWorkFiles(private val dir: File, private val nowMs: () -> Long) {
    /**
     * Zapíše zálohu do dočasného souboru a teprve ověřenou ji přejmenuje. Co záloha nese z identity ([identity]), je
     * vidět ze jména souboru: po znovuvytvoření procesu z něj karta pozná zálohu, která identitu přesouvá.
     */
    fun create(identity: IdentityExport = IdentityExport.NONE, write: (File) -> WrittenArchive): PreparedBackup {
        dir.mkdirs()
        val id = kindTag(identity) + UUID.randomUUID().toString()
        val unfinished = File(dir, PENDING_PREFIX + id + UNFINISHED_SUFFIX)
        try {
            write(unfinished)
            val ready = File(dir, PENDING_PREFIX + id + READY_SUFFIX)
            if (!unfinished.renameTo(ready)) throw IOException(tr(
                "Připravenou zálohu se nepodařilo uložit do mezipaměti",
                "The prepared backup could not be saved to the cache",
            ))
            return PreparedBackup(ready.path, ready.length(), offered = false, identity = identity)
        } finally {
            unfinished.delete()
        }
    }

    private fun kindTag(identity: IdentityExport): String = when (identity) {
        IdentityExport.NONE -> ""
        IdentityExport.MOVE -> MOVE_TAG
        IdentityExport.RECOVERY -> RECOVERY_TAG
    }

    private fun kindOf(file: File): IdentityExport = when {
        file.name.startsWith(PENDING_PREFIX + MOVE_TAG) -> IdentityExport.MOVE
        file.name.startsWith(PENDING_PREFIX + RECOVERY_TAG) -> IdentityExport.RECOVERY
        else -> IdentityExport.NONE
    }

    /** Smaže připravené zálohy, které přesouvají identitu (telefon ji zase používá, viz [BackupController.resumeIdentity]). */
    fun deleteMoves() {
        dir.listFiles()?.filter { it.name.startsWith(PENDING_PREFIX + MOVE_TAG) }?.forEach { it.delete() }
    }

    /** Soubor připravené zálohy; jen když leží v pracovní složce, má hotové jméno a existuje. */
    fun file(path: String): File? {
        val file = File(path)
        val ours = file.name.startsWith(PENDING_PREFIX) && file.name.endsWith(READY_SUFFIX) &&
            file.parentFile?.canonicalFile == dir.canonicalFile
        return file.takeIf { ours && it.isFile }
    }

    /** Připravená záloha nalezená podle uložené cesty (po znovuvytvoření procesu); dialog pro ni už jednou byl otevřen. */
    fun find(path: String): PreparedBackup? = file(path)?.let { PreparedBackup(it.path, it.length(), offered = true, identity = kindOf(it)) }

    /** Nový soubor pro pracovní kopii obnovovaného dokumentu. */
    fun scratch(): File {
        dir.mkdirs()
        return File(dir, RESTORE_PREFIX + UUID.randomUUID() + UNFINISHED_SUFFIX)
    }

    /** Pracovní kopie obnovovaného dokumentu; jen když leží v pracovní složce, má své jméno a existuje. */
    fun scratchFile(path: String): File? {
        val file = File(path)
        val ours = file.name.startsWith(RESTORE_PREFIX) && file.name.endsWith(UNFINISHED_SUFFIX) &&
            file.parentFile?.canonicalFile == dir.canonicalFile
        return file.takeIf { ours && it.isFile }
    }

    /** Smaže soubory starší než [maxAgeMs]; `0` smaže všechny. */
    fun sweep(maxAgeMs: Long) {
        val limit = nowMs() - maxAgeMs
        dir.listFiles()?.filter { maxAgeMs == 0L || it.lastModified() < limit }?.forEach { it.delete() }
    }

    private companion object {
        const val PENDING_PREFIX = "pending-"
        const val MOVE_TAG = "move-"
        const val RECOVERY_TAG = "recovery-"
        const val RESTORE_PREFIX = "restore-"
        const val READY_SUFFIX = ".p4bk"
        const val UNFINISHED_SUFFIX = ".tmp"
    }
}

/** Dokumenty přes Storage Access Framework. */
internal class ResolverBackupDocuments(private val resolver: ContentResolver) : BackupDocuments {
    override fun openForWrite(document: String): OutputStream? {
        val uri = Uri.parse(document)
        // „wt“ zkrátí i existující soubor; poskytovatel, který tento režim nezná, dostane výchozí „w“.
        return runCatchingCancellable { resolver.openOutputStream(uri, "wt") }.getOrElse { resolver.openOutputStream(uri, "w") }
    }

    override fun openForRead(document: String): InputStream? = resolver.openInputStream(Uri.parse(document))

    override fun delete(document: String): Boolean = DocumentsContract.deleteDocument(resolver, Uri.parse(document))
}
