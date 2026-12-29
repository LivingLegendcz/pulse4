package app.pulse4.android.di

import app.pulse4.android.data.AppDatabase
import app.pulse4.android.security.CorruptedSecretException
import app.pulse4.android.security.CorruptedSecretIssue
import app.pulse4.android.security.CriticalSecretKind
import app.pulse4.android.security.RecoveryPolicy
import app.pulse4.android.security.ResetCheck
import app.pulse4.android.security.TransientKeystoreException
import app.pulse4.backup.BackupArchive
import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.runCatchingLogged
import app.pulse4.domain.tr
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/**
 * Líně otevíraná databáze, kterou jde zavřít a otevřít znovu. Obnova, která nečitelnou databázi nahrazuje novou,
 * potřebuje novou instanci Room; obyčejné `by lazy` by dál vracelo tu starou nad smazaným souborem.
 */
internal class ReopenableDatabase(private val open: () -> AppDatabase) {
    @Volatile
    private var instance: AppDatabase? = null

    fun get(): AppDatabase = instance ?: synchronized(this) { instance ?: open().also { instance = it } }

    /** Zavře otevřenou instanci (pokud nějaká je); další [get] otevře novou. */
    fun close() = synchronized(this) {
        instance?.let { db -> runCatchingLogged("ReopenableDatabase", "close database") { db.close() } }
        instance = null
    }
}

/** Krok obnovy, který právě běží. */
enum class RecoveryStep { RETRYING, RESTORING, RESETTING }

/** Proč se akce na obrazovce obnovy nepovedla; text k tomu vybírá obrazovka. */
enum class RecoveryProblem {
    /** „Zkusit znovu“ nepomohlo. */
    STILL_FAILING,

    /** Mazání ještě není dovoleno (selhání se neopakovalo v dalším startu), nebo pro tento druh selhání nedává smysl. */
    NOT_ALLOWED,
    PASSPHRASE_MISSING,

    /** Soubor zálohy nejde přečíst; nic se nesmazalo. */
    BACKUP_UNREADABLE,

    /** Špatné heslo, poškozený nebo cizí archiv; nic se nesmazalo. */
    BACKUP_REJECTED,

    /** Databáze už je nová, ale obnova ze zálohy selhala. */
    RESTORE_FAILED,

    /** Nové úložiště se nepodařilo připravit. */
    RESET_FAILED,

    /** Úložiště klíčů v telefonu teď neodpovídá: nic se nesmazalo, protože by nešla vytvořit ani náhrada. */
    KEYSTORE_UNAVAILABLE,
}

data class RecoveryUiState(
    val step: RecoveryStep? = null,
    val problem: RecoveryProblem? = null,
    val detail: String? = null,
    /** Nečitelná databáze už byla nahrazena novou (obnova ze zálohy potom selhala); znovu se nemaže. */
    val databaseReplaced: Boolean = false,
) {
    val busy: Boolean get() = step != null
}

private class Failure(val problem: RecoveryProblem, val detail: String? = null)

private fun RecoveryUiState.failed(failure: Failure) = copy(step = null, problem = failure.problem, detail = failure.detail)

/** Zkopíruje zálohu do soukromého souboru a celou ji ověří (heslo, celistvost, verze); nic přitom nemění. */
private fun verifyBackup(sl: ServiceLocator, documents: BackupDocuments, copy: File, document: String, passphrase: CharArray): Failure? {
    val read = runCatchingLogged(RECOVERY_TAG, "read backup document") {
        val input = documents.openForRead(document) ?: throw IOException(tr("Poskytovatel úložiště soubor neotevřel", "The storage provider did not open the file"))
        input.use { source -> copy.outputStream().use { source.copyTo(it, BackupArchive.CHUNK_BYTES) } }
    }
    return read.exceptionOrNull()?.let { Failure(RecoveryProblem.BACKUP_UNREADABLE, describeFailure(it)) }
        ?: runCatchingLogged(RECOVERY_TAG, "verify backup") { copy.inputStream().use { sl.backupService.inspect(it, passphrase) } }
            .exceptionOrNull()?.let { Failure(RecoveryProblem.BACKUP_REJECTED, describeFailure(it)) }
}

private const val RECOVERY_TAG = "Recovery"

/**
 * Akce obrazovky obnovy v rozsahu aplikace (G-V01). Dřív běžely v korutině obrazovky a stav chyby se mazal dřív,
 * než byl znám výsledek: obrazovka zmizela, její korutina se zrušila a aplikace zůstala na „Připravuji data…“.
 * Teď se stav chyby maže až po dokončeném startu úložiště ([ServiceLocator.retryStorageStartup]), neúspěch zůstává
 * vidět a po úspěchu se spustí i práce, která na úložiště čekala (G-10).
 *
 * Nic se nemaže, dokud se selhání neopakovalo v dalších startech procesu ([RecoveryPolicy], G-05), a záloha se
 * celá ověří dřív, než se nečitelná databáze nahradí novou. Identitu ze zálohy obnovit nejde, proto se pro ni
 * obnova ze zálohy nenabízí ani neprovede (G-06).
 */
class RecoveryCoordinator internal constructor(
    private val sl: ServiceLocator,
    private val scope: CoroutineScope,
    private val documents: () -> BackupDocuments,
    private val workDir: () -> File,
) {
    constructor(sl: ServiceLocator) : this(
        sl = sl,
        scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
        documents = { ResolverBackupDocuments(sl.context.contentResolver) },
        workDir = { File(sl.context.cacheDir, "backup") },
    )

    private val _state = MutableStateFlow(RecoveryUiState())
    val state: StateFlow<RecoveryUiState> = _state.asStateFlow()

    /** Čas (uplynulý od startu zařízení) pro omezení pokusů na pozadí; test ho nahrazuje. */
    internal var elapsedMs: () -> Long = { android.os.SystemClock.elapsedRealtime() }
    private var lastBackgroundRetryMs: Long? = null

    /** „Zkusit znovu“ (a „Pokračovat bez obnovy“): je k dispozici vždy a nic nemaže. */
    fun retry(): Job? = launchStep(RecoveryStep.RETRYING, null) { before -> finish(before, RecoveryProblem.STILL_FAILING) }

    /**
     * Nová identita, nebo nová databáze, podle druhu selhání. Jen po opakovaném selhání v dalších startech.
     *
     * [confirmed] je druh selhání, pro který uživatel mazání potvrdil. Stav obnovy se mezi potvrzením a provedením
     * může změnit (pokus na pozadí, jiný soubor): potvrzení „nová databáze, identita zůstane“ pak nesmí provést
     * mazání všeho po ztrátě hlavního klíče. Při neshodě se nic nesmaže a obrazovka ukáže nový stav.
     */
    fun createNew(confirmed: CriticalSecretKind? = null): Job? = launchStep(RecoveryStep.RESETTING, null) { before ->
        val issue = sl.recoveryIssue.value
        when {
            // Není co nahrazovat (stav mezitím zmizel), nebo už je databáze nová: jen dokončit start.
            issue == null || (before.databaseReplaced && issue.kind != CriticalSecretKind.RETICULUM_IDENTITY) ->
                finish(before, RecoveryProblem.RESET_FAILED)
            confirmed != null && confirmed != issue.kind -> before.failed(Failure(RecoveryProblem.NOT_ALLOWED))
            else -> replaceOrExplain(before, issue)
                ?: finish(before.copy(databaseReplaced = issue.kind != CriticalSecretKind.RETICULUM_IDENTITY), RecoveryProblem.RESET_FAILED)
        }
    }

    /**
     * Nahradí nečitelnou databázi novou a doplní ji ze zálohy; identita zůstává. [document] je `null`, když uživatel
     * dialog zavřel. Heslo po použití přepíše. [confirmed] viz [createNew].
     */
    fun restoreBackup(document: String?, passphrase: CharArray, confirmed: CriticalSecretKind? = null): Job? = when {
        document == null -> null.also { passphrase.fill(WIPED) }
        passphrase.isEmpty() -> null.also {
            _state.update { if (it.busy) it else it.copy(problem = RecoveryProblem.PASSPHRASE_MISSING, detail = null) }
        }
        else -> launchStep(RecoveryStep.RESTORING, passphrase) { before -> restoreInto(before, document, passphrase, confirmed) }
    }

    /**
     * G-05: stav obnovy se ověří i bez uživatele (nejvýš jednou za [BACKGROUND_RETRY_MS]), jinak by proces spuštěný
     * na pozadí při krátkém výpadku Keystore zůstal bez synchronizace až do svého konce.
     */
    internal suspend fun retryInBackgroundIfDue() {
        val current = _state.value
        val now = elapsedMs()
        val due = synchronized(this) {
            val last = lastBackgroundRetryMs
            val free = !current.busy && !current.databaseReplaced && (last == null || now - last >= BACKGROUND_RETRY_MS)
            if (free) lastBackgroundRetryMs = now
            free
        }
        if (due) completeStartup()
    }

    /**
     * Otevře databázi a přečte z ní jeden řádek (G-11). Když to nejde z jiného důvodu než kvůli klíči, nahlásí stav
     * „databázi nejde otevřít“ a vrátí `false`; dřív taková chyba pustila UI do aplikace, která padala při prvním
     * dotazu. Úspěch znamená čitelná tajemství i databázi, proto nuluje evidenci selhání.
     */
    internal fun databaseReadable(): Boolean {
        val failure = runCatchingCancellable { sl.db.settings().get(PROBE_KEY) }.exceptionOrNull()
        when (failure) {
            null -> sl.vault.noteStorageHealthy()
            // Selhání klíče už nahlásil KeyVault; Error se nikdy nepolyká.
            is CorruptedSecretException, is TransientKeystoreException, is Error -> throw failure
            else -> sl.vault.reportCriticalFailure(
                CriticalSecretKind.DB_UNREADABLE, DATABASE_NAME, failure, recoverable = true, detail = describeFailure(failure),
            )
        }
        return failure == null
    }

    private suspend fun restoreInto(
        before: RecoveryUiState,
        document: String,
        passphrase: CharArray,
        confirmed: CriticalSecretKind?,
    ): RecoveryUiState {
        val issue = sl.recoveryIssue.value
        val allowed = issue != null && issue.kind != CriticalSecretKind.RETICULUM_IDENTITY &&
            (confirmed == null || confirmed == issue.kind) &&
            (before.databaseReplaced || RecoveryPolicy.destructiveAllowed(issue))
        val copy = BackupWorkFiles(workDir(), System::currentTimeMillis).scratch()
        try {
            // Záloha se celá ověří (heslo, celistvost, verze) dřív, než se cokoli smaže.
            val refused = if (allowed) verifyBackup(sl, documents(), copy, document, passphrase) else Failure(RecoveryProblem.NOT_ALLOWED)
            return when {
                refused != null || issue == null -> before.failed(refused ?: Failure(RecoveryProblem.NOT_ALLOWED))
                before.databaseReplaced -> restoreVerified(before, copy, passphrase)
                else -> replaceOrExplain(before, issue) ?: restoreVerified(before.copy(databaseReplaced = true), copy, passphrase)
            }
        } finally {
            copy.delete()
        }
    }

    private suspend fun restoreVerified(replaced: RecoveryUiState, copy: File, passphrase: CharArray): RecoveryUiState =
        runCatchingLogged(TAG, "restore backup") { copy.inputStream().use { sl.backupService.restore(it, passphrase) } }.fold(
            onSuccess = { finish(replaced, RecoveryProblem.RESET_FAILED) },
            onFailure = { replaced.failed(Failure(RecoveryProblem.RESTORE_FAILED, describeFailure(it))) },
        )

    /**
     * Smaže to, co selhalo (identitu, databázi s klíčem, nebo všechno po ztrátě hlavního klíče), ale až po čerstvém
     * ověření ([app.pulse4.android.security.KeyVault.checkBeforeReset]): verdikt na obrazovce může být minuty starý.
     * Stav obnovy nechává nastavený do výsledku. @return `null`, když se smazalo a obnova pokračuje; jinak stav,
     * kterým akce končí bez mazání: úložiště mezitím funguje (aplikace se jen spustí), úložiště klíčů teď
     * neodpovídá, nebo mazání ještě není dovoleno.
     */
    private suspend fun replaceOrExplain(before: RecoveryUiState, issue: CorruptedSecretIssue): RecoveryUiState? =
        when (sl.vault.checkBeforeReset(issue)) {
            ResetCheck.PROCEED -> {
                if (issue.kind != CriticalSecretKind.RETICULUM_IDENTITY) sl.closeDatabaseForRecovery()
                val replaced = sl.vault.resetCorruptedForRecovery(sl.secrets, issue, clearIssue = false)
                if (replaced) null else before.failed(Failure(RecoveryProblem.NOT_ALLOWED))
            }
            ResetCheck.RECOVERED -> finish(before, RecoveryProblem.STILL_FAILING)
            ResetCheck.KEYSTORE_UNAVAILABLE -> before.failed(Failure(RecoveryProblem.KEYSTORE_UNAVAILABLE))
            ResetCheck.NOT_REPEATED -> before.failed(Failure(RecoveryProblem.NOT_ALLOWED))
        }

    private suspend fun finish(before: RecoveryUiState, problem: RecoveryProblem): RecoveryUiState =
        if (completeStartup()) {
            RecoveryUiState()
        } else {
            before.failed(Failure(problem, sl.recoveryIssue.value?.let { it.detail ?: it.error }))
        }

    /** Dokončí start úložiště; po úspěchu spustí práci, která na čitelné úložiště čekala (G-10). */
    private suspend fun completeStartup(): Boolean {
        val ready = runCatchingLogged(TAG, "storage startup") { sl.retryStorageStartup() }.getOrDefault(false)
        if (ready) runCatchingLogged(TAG, "storage ready hook") { sl.onStorageReady() }
        return ready
    }

    private fun launchStep(step: RecoveryStep, secret: CharArray?, work: suspend (RecoveryUiState) -> RecoveryUiState): Job? {
        var before: RecoveryUiState
        do {
            before = _state.value
        } while (!before.busy && !_state.compareAndSet(before, before.copy(step = step, problem = null, detail = null)))
        val started = before.takeIf { !it.busy }
        if (started == null) secret?.fill(WIPED)
        return started?.let {
            scope.launch {
                try {
                    _state.value = work(started)
                } finally {
                    secret?.fill(WIPED)
                    _state.update { if (it.busy) started else it }
                }
            }
        }
    }

    private companion object {
        const val TAG = RECOVERY_TAG
        const val WIPED = '\u0000'
        const val PROBE_KEY = "recovery.probe"
        const val DATABASE_NAME = "pulse4.db"
        const val BACKGROUND_RETRY_MS = 60_000L
    }
}
