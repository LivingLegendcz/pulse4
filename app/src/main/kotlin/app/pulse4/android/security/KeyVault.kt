package app.pulse4.android.security

import app.pulse4.domain.runCatchingCancellable
import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.security.keystore.StrongBoxUnavailableException
import app.pulse4.domain.PLog
import app.pulse4.domain.tr
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.ProviderException
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** Vyvoláno při selhání AEAD dešifrování kritického tajemství (`db.key` nebo `reticulum.identity`). */
class CorruptedSecretException(
    val secretName: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

/** Vyvoláno při přechodné nedostupnosti Android Keystore (uzamčení, dočasné selhání provideru). */
class TransientKeystoreException(
    val secretName: String,
    message: String,
    cause: Throwable? = null,
) : RuntimeException(message, cause)

enum class CriticalSecretKind {
    DB_KEY,
    RETICULUM_IDENTITY,

    /** Klíče jsou v pořádku, ale databázi nejde otevřít (poškozený soubor, plné úložiště, nepovedená migrace; G-11). */
    DB_UNREADABLE,

    /**
     * Hlavní klíč v Keystore chybí, přestože jím zapečetěné soubory existují (smazaná pověření, obnova telefonu bez
     * Keystore): nejde přečíst nic z toho, co zapečetil (klíč databáze, identita, klíč souborů). Dřív se hlásilo jako
     * poškozený klíč databáze a „nová databáze“ skončila znovu na chybějícím klíči, protože ostatní zapečetěné
     * soubory zůstaly a nový hlavní klíč se proto nesměl vytvořit.
     */
    MASTER_KEY_LOST,
}

data class CorruptedSecretIssue(
    val kind: CriticalSecretKind,
    val secretName: String,
    val error: String,
    val recoverable: Boolean = false,
    /** V kolika různých startech procesu se toto selhání objevilo, včetně současného (viz [RecoveryPolicy]). */
    val failedStarts: Int = 1,
    /** V kolika různých startech zařízení (mezi nimi restart telefonu) se objevilo, včetně současného. */
    val failedBoots: Int = 1,
    /** Krátký technický důvod (jen u nečitelné databáze: například plné úložiště nebo chybějící migrace). */
    val detail: String? = null,
)

/** `true` = selhání se má nejdřív zkoušet znovu; `false` = výslovný důkaz poškození (viz [classifyKeystoreFailure]). */
internal fun isRecoverableKeystoreFailure(error: Throwable): Boolean =
    classifyKeystoreFailure(error) == KeystoreFailureKind.TRANSIENT

/** Procesní stav obnovy při selhání kritického tajemství nebo dočasném výpadku Keystore (NEW-11, R3-8). */
object SecretRecoveryState {
    private val _issue = MutableStateFlow<CorruptedSecretIssue?>(null)
    val issue: StateFlow<CorruptedSecretIssue?> = _issue.asStateFlow()

    fun report(
        kind: CriticalSecretKind,
        secretName: String,
        error: Throwable,
        recoverable: Boolean = isRecoverableKeystoreFailure(error),
        failedStarts: Int = 1,
        detail: String? = null,
        failedBoots: Int = 1,
    ) {
        val prev = _issue.value
        // Ztracený hlavní klíč je příčinou všech ostatních selhání téhož startu, proto má přednost a nic ho nepřepíše.
        val shouldReplace = prev == null ||
            (kind == CriticalSecretKind.MASTER_KEY_LOST && prev.kind != CriticalSecretKind.MASTER_KEY_LOST) ||
            prev.kind != CriticalSecretKind.MASTER_KEY_LOST && (
                (!recoverable && prev.recoverable) ||
                    (recoverable == prev.recoverable && kind == CriticalSecretKind.DB_KEY && prev.kind != CriticalSecretKind.DB_KEY)
                )
        if (shouldReplace) {
            _issue.value = CorruptedSecretIssue(
                kind = kind,
                secretName = secretName,
                error = error::class.simpleName ?: if (recoverable) "TransientKeystoreFailure" else "CorruptedSecret",
                recoverable = recoverable,
                failedStarts = failedStarts,
                failedBoots = failedBoots,
                detail = detail,
            )
        }
    }

    fun clear() {
        _issue.value = null
    }
}

interface SecretSealer {
    fun seal(plain: ByteArray): ByteArray
    fun open(sealed: ByteArray): ByteArray
    fun hasMasterKey(): Boolean

    /**
     * Čerstvé ověření těsně před obnovou, která maže všechno zapečetěné: `true` jen tehdy, když úložiště klíčů teď
     * prokazatelně funguje a hlavní klíč v něm není. Klíč, který se mezitím vrátil, i úložiště, které zrovna
     * neodpovídá, znamenají `false`.
     */
    fun masterKeyProvablyLost(): Boolean = !hasMasterKey()
}

interface OperationalStateStore {
    fun getString(key: String): String?
    fun putString(key: String, value: String)
    fun delete(key: String)
}

/**
 * Obalový klíč v Android Keystore. Chrání klíč databáze a uložené přístupy (osobní API klíč, tokeny, Reticulum identita).
 *
 * Výchozí režim dovoluje práci na pozadí po prvním odemčení telefonu (žádné `setUserAuthenticationRequired`);
 * režim „odemknout trezor pro každý přístup“ by zastavil import a sdílení na pozadí, proto není výchozí.
 * StrongBox se použije jen tehdy, je-li skutečně dostupný.
 */
class KeyVault internal constructor(
    internal val noBackupDir: File,
    private val dbPathProvider: () -> File?,
    private val sealerOverride: SecretSealer? = null,
    private val recoveryState: SecretRecoveryState = SecretRecoveryState,
    /** Složka `filesDir`: nezapečetěný stav vázaný na identitu, který se maže se ztraceným hlavním klíčem. */
    private val filesDir: File? = null,
    /** Značka startu zařízení ([DeviceBoot]); mimo Android ji řídí test. */
    bootId: () -> String = { ProcessStart.boot },
) {
    constructor(context: Context) : this(
        noBackupDir = context.noBackupFilesDir,
        dbPathProvider = { context.getDatabasePath("pulse4.db") },
        sealerOverride = null,
        recoveryState = SecretRecoveryState,
        filesDir = context.filesDir,
        bootId = { DeviceBoot.id(context.applicationContext ?: context) },
    )

    private val alias = "pulse4.master.v1"
    private val ledger = RecoveryLedger(File(noBackupDir, RecoveryLedger.FILE_NAME), boot = bootId)

    /** Prodleva před jediným tichým opakováním přechodné chyby Keystore (G-05); test ji zkracuje. */
    internal var transientRetryDelayMs = TRANSIENT_RETRY_DELAY_MS

    val recoveryIssue: StateFlow<CorruptedSecretIssue?> get() = recoveryState.issue

    /** Nahlásí selhání kritického úložiště a zapíše ho do evidence startů, podle které se smí nabídnout mazání. */
    internal fun reportCriticalFailure(
        kind: CriticalSecretKind,
        secretName: String,
        error: Throwable,
        recoverable: Boolean = isRecoverableKeystoreFailure(error),
        detail: String? = null,
    ) {
        // Chybějící hlavní klíč se hlásí jako vlastní druh: obnova musí smazat všechno, co zapečetil (viz MASTER_KEY_LOST).
        val effective = if (kind != CriticalSecretKind.DB_UNREADABLE && isMasterKeyLoss(error)) CriticalSecretKind.MASTER_KEY_LOST else kind
        val count = ledger.recordFailure(effective.name)
        recoveryState.report(effective, secretName, error, recoverable, count.starts, detail, count.boots)
    }

    /** Tajemství i databáze jsou čitelné: evidence selhání se nuluje. */
    internal fun noteStorageHealthy() = ledger.clear()

    private fun hasSealedFiles(): Boolean {
        if (File(noBackupDir, DB_KEY_NAME).exists() || File(noBackupDir, SealedFiles.KEY_NAME).exists()) return true
        val secretsDir = File(noBackupDir, "secrets")
        return secretsDir.listFiles()?.any { it.isFile && !it.name.endsWith(".tmp") } == true
    }

    private val androidSealer: SecretSealer by lazy {
        object : SecretSealer {
            /**
             * Hlavní klíč se za ztracený prohlásí až po zkoušce, že Keystore funguje ([MasterKeyGuard]): samotné
             * `null` z `getKey` na Androidu 9 až 11 znamená i spadlou službu keystore.
             */
            private val guard = MasterKeyGuard(AndroidKeystoreAccess, alias, PROBE_ALIAS, ::hasSealedFiles, SystemClock::elapsedRealtime)

            private fun masterKey(): SecretKey = guard.key()

            override fun masterKeyProvablyLost(): Boolean = guard.provablyLost()

            override fun seal(plain: ByteArray): ByteArray {
                val c = Cipher.getInstance("AES/GCM/NoPadding").apply { init(Cipher.ENCRYPT_MODE, masterKey()) }
                return c.iv + c.doFinal(plain)
            }

            override fun open(sealed: ByteArray): ByteArray {
                if (sealed.size <= 12 + 16) throw DamagedSealedBlobException(tr("Poškozený zapečetěný blok", "Damaged sealed block"))
                val c = Cipher.getInstance("AES/GCM/NoPadding")
                c.init(Cipher.DECRYPT_MODE, masterKey(), GCMParameterSpec(128, sealed, 0, 12))
                return c.doFinal(sealed, 12, sealed.size - 12)
            }

            override fun hasMasterKey(): Boolean = runCatchingCancellable {
                val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                ks.getKey(alias, null) is SecretKey
            }.getOrDefault(false)
        }
    }

    private val sealer: SecretSealer get() = sealerOverride ?: androidSealer

    /** Formát: `[12 B IV][ciphertext+tag]`. */
    fun seal(plain: ByteArray): ByteArray = withOneRetry { sealer.seal(plain) }

    fun open(sealed: ByteArray): ByteArray = withOneRetry { sealer.open(sealed) }

    /**
     * Jedno tiché opakování po krátké prodlevě (stejně jako Tink): přechodná chyba Keystore (zaneprázdněný hardware,
     * ztracené spojení se službou) se tak k uživateli vůbec nedostane. Výslovné poškození se neopakuje.
     */
    private inline fun <T> withOneRetry(operation: () -> T): T = runCatchingCancellable(operation).getOrElse { e ->
        if (e is Error || classifyKeystoreFailure(e) != KeystoreFailureKind.TRANSIENT) throw e
        PLog.w("KeyVault") { "Keystore operation failed (${e.javaClass.simpleName}); retrying once" }
        Thread.sleep(transientRetryDelayMs)
        operation()
    }

    /** Heslo SQLCipher databáze: 32 náhodných bajtů, uložených zapečetěně mimo zálohy. */
    fun databasePassphrase(): ByteArray {
        val f = File(noBackupDir, DB_KEY_NAME)
        if (f.exists()) {
            return try {
                open(f.readBytes())
            } catch (e: Throwable) {
                if (e is Error) throw e
                val recoverable = isRecoverableKeystoreFailure(e)
                reportCriticalFailure(CriticalSecretKind.DB_KEY, DB_KEY_NAME, e, recoverable = recoverable)
                if (recoverable) {
                    PLog.w("KeyVault", e) { "Přechodná chyba Keystore pro $DB_KEY_NAME (lze zkusit znovu)" }
                    throw TransientKeystoreException(DB_KEY_NAME, tr(
                        "Úložiště klíčů je dočasně nedostupné ($DB_KEY_NAME).",
                        "The key store is temporarily unavailable ($DB_KEY_NAME).",
                    ), e)
                }
                PLog.e("KeyVault", e) { "Kritické tajemství $DB_KEY_NAME selhalo při dešifrování" }
                throw CorruptedSecretException(DB_KEY_NAME, tr("Klíč databáze ($DB_KEY_NAME) nelze dešifrovat.", "The database key ($DB_KEY_NAME) cannot be decrypted."), e)
            }
        }
        // G-11: databázi bez jejího klíče nový klíč neotevře; tiché vytvoření by jen skrylo, že data nejdou číst.
        if (dbPathProvider()?.let { it.isFile && it.length() > 0 } == true) {
            val missing = SealedKeyFileMissingException(tr("Soubor $DB_KEY_NAME chybí, ale databáze existuje", "The file $DB_KEY_NAME is missing but the database exists"))
            reportCriticalFailure(CriticalSecretKind.DB_KEY, DB_KEY_NAME, missing, recoverable = false)
            PLog.e("KeyVault") { "$DB_KEY_NAME chybí vedle existující databáze" }
            throw CorruptedSecretException(DB_KEY_NAME, tr("Klíč databáze ($DB_KEY_NAME) chybí.", "The database key ($DB_KEY_NAME) is missing."), missing)
        }
        val pass = ByteArray(32).also { SecureRandom().nextBytes(it) }
        val sealed = seal(pass)
        val tmp = File(noBackupDir, "$DB_KEY_NAME.tmp")
        FileOutputStream(tmp).use {
            it.write(sealed)
            it.flush()
            it.fd.sync()
        }
        check(tmp.renameTo(f)) { tr("Atomický zápis db.key selhal", "Atomic write of db.key failed") }
        return pass
    }

    /**
     * Ověří čitelnost existujících kritických tajemství (`db.key`, `reticulum.identity`) bez vytváření nových.
     * Při poškození nebo dočasném výpadku Keystore zaznamená stav obnovy do [recoveryIssue] a vrátí jej; `null`
     * znamená, že všechna tajemství jdou číst. Dříve nahlášený stav sám nemaže: to dělá až [retryCriticalSecrets]
     * nebo dokončený start úložiště, aby UI nepřešlo na úvodní obrazovku dřív, než je znám výsledek (G-V01).
     */
    fun probeCriticalSecrets(secrets: SecretStore): CorruptedSecretIssue? {
        var sawFailure = false
        val dbKeyFile = File(noBackupDir, DB_KEY_NAME)
        // Chybějící db.key vedle existující databáze ohlásí databasePassphrase() jako DB_KEY (G-11).
        if (dbKeyFile.exists() || dbPathProvider()?.let { it.isFile && it.length() > 0 } == true) {
            runCatchingCancellable { databasePassphrase().fill(0) }.onFailure { sawFailure = true }
        }
        if (secrets.has(SecretStore.RETICULUM_IDENTITY)) {
            runCatchingCancellable { secrets.get(SecretStore.RETICULUM_IDENTITY)?.fill(0) }.onFailure { sawFailure = true }
        }
        if (secrets.has(SecretStore.RETICULUM_IDENTITY_ED25519)) {
            runCatchingCancellable { secrets.get(SecretStore.RETICULUM_IDENTITY_ED25519)?.fill(0) }.onFailure { sawFailure = true }
        }
        return if (sawFailure) recoveryState.issue.value else null
    }

    /**
     * „Zkusit znovu“: nejdřív ověří čitelnost kritických tajemství a stav chyby smaže až po úspěchu (G-V01).
     * Stav „databázi nejde otevřít“ nemaže; ten zruší až úspěšné otevření databáze.
     */
    fun retryCriticalSecrets(secrets: SecretStore): CorruptedSecretIssue? {
        val issue = probeCriticalSecrets(secrets)
        if (issue == null && recoveryState.issue.value?.kind != CriticalSecretKind.DB_UNREADABLE) recoveryState.clear()
        return issue ?: recoveryState.issue.value
    }

    /**
     * Vymaže výhradně to, co obnova nahrazuje: poškozenou identitu, nebo databázi i s jejím klíčem. Smaže něco až
     * tehdy, když se selhání opakovalo v dalších startech procesu a u selhání Keystore i po restartu telefonu
     * ([RecoveryPolicy]); jinak vrátí `false`, protože jediné selhání Keystore není důkaz poškození (G-05). Co se
     * maže, určuje jen druh selhání: selhání klíče databáze nebo databáze samotné nikdy nemaže identitu ani ostatní
     * tajemství a naopak (R3-8).
     *
     * Těsně před mazáním se selhání ověří znovu ([stillFailing]): verdikt na obrazovce může být minuty starý
     * a úložiště klíčů se mezitím mohlo vzpamatovat. Co jde teď přečíst, se nemaže.
     *
     * Databáze se maže dřív než její klíč (G-11): po pádu uprostřed zůstane klíč bez databáze, což další start
     * zvládne, nikdy databáze bez klíče. [clearIssue] = `false` nechá stav obnovy nastavený, dokud volající nezná
     * výsledek celé obnovy (G-V01).
     */
    fun resetCorruptedForRecovery(
        secrets: SecretStore,
        issue: CorruptedSecretIssue? = recoveryState.issue.value,
        clearIssue: Boolean = true,
    ): Boolean {
        val check = if (issue == null) ResetCheck.NOT_REPEATED else checkBeforeReset(issue)
        if (issue == null || check != ResetCheck.PROCEED) {
            PLog.w("KeyVault") { "Odmítnuto mazání pro ${issue?.secretName} (${issue?.kind}): $check" }
            return false
        }
        if (issue.kind == CriticalSecretKind.RETICULUM_IDENTITY) {
            // Maže se jen ten soubor identity, který selhal.
            secrets.delete(issue.secretName)
            File(noBackupDir, "secrets/${issue.secretName}.tmp").delete()
            secrets.evictAll()
        } else if (issue.kind == CriticalSecretKind.MASTER_KEY_LOST) {
            // Bez hlavního klíče nejde přečíst nic, co zapečetil; dokud něco z toho zůstane, nový klíč nevznikne.
            secrets.evictAll()
            deleteEverythingSealedByLostKey(noBackupDir, filesDir, dbPathProvider())
        } else {
            secrets.evictAll()
            dbPathProvider()?.let { dbFile -> DB_FILE_SUFFIXES.forEach { File(dbFile.absolutePath + it).delete() } }
            File(noBackupDir, DB_KEY_NAME).delete()
            File(noBackupDir, "$DB_KEY_NAME.tmp").delete()
        }
        if (clearIssue) recoveryState.clear()
        return true
    }

    /**
     * Smí obnova pro [issue] něco smazat? Kromě opakování v dalších startech ([RecoveryPolicy]) se selhání těsně
     * před mazáním ověří znovu, bez zápisu do evidence ([ResetVerifier]).
     */
    internal fun checkBeforeReset(issue: CorruptedSecretIssue): ResetCheck =
        ResetVerifier(noBackupDir, sealer, ::seal, ::open).check(issue, ledger.failures(issue.kind.name))

    companion object {
        const val DB_KEY_NAME = "db.key"
        private const val PROBE_ALIAS = "pulse4.probe.v1"
        private const val TRANSIENT_RETRY_DELAY_MS = 80L
        internal val DB_FILE_SUFFIXES = listOf("", "-wal", "-shm", "-journal")
    }
}

/** Skutečný Android Keystore pro [MasterKeyGuard]. */
private object AndroidKeystoreAccess : KeystoreAccess<SecretKey> {
    private const val PROVIDER = "AndroidKeyStore"
    private const val TRANSFORMATION = "AES/GCM/NoPadding"
    private const val KEY_BITS = 256
    private const val TAG_BITS = 128
    private val PROBE_PLAIN = ByteArray(16) { it.toByte() }

    private fun store(): KeyStore = KeyStore.getInstance(PROVIDER).apply { load(null) }

    override fun find(alias: String): SecretKey? = store().getKey(alias, null) as? SecretKey

    private fun spec(alias: String, strongBox: Boolean) = KeyGenParameterSpec.Builder(
        alias,
        KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
    )
        .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
        .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
        .setKeySize(KEY_BITS)
        .apply { if (strongBox && Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) setIsStrongBoxBacked(true) }
        .build()

    override fun create(alias: String): SecretKey {
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
        return try {
            gen.init(spec(alias, strongBox = true)); gen.generateKey()
        } catch (_: StrongBoxUnavailableException) {
            gen.init(spec(alias, strongBox = false)); gen.generateKey()
        }
    }

    /**
     * Zkušební klíč je vždy softwarově/TEE krytý (bez StrongBoxu): jde o to, jestli služba keystore odpovídá. Klíč
     * se po zkoušce smaže; zbylý po pádu procesu přepíše další zkouška (stejný alias).
     */
    override fun probe(alias: String) {
        val ks = store()
        try {
            val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, PROVIDER)
            gen.init(spec(alias, strongBox = false))
            gen.generateKey()
            val key = ks.getKey(alias, null) as? SecretKey ?: throw ProviderException(tr("Zkušební klíč nejde přečíst", "The test key cannot be read"))
            val enc = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.ENCRYPT_MODE, key) }
            val sealed = enc.doFinal(PROBE_PLAIN)
            val dec = Cipher.getInstance(TRANSFORMATION).apply { init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BITS, enc.iv)) }
            if (!dec.doFinal(sealed).contentEquals(PROBE_PLAIN)) throw ProviderException(tr("Zkušební klíč vrátil jiná data", "The test key returned different data"))
        } finally {
            runCatchingCancellable { ks.deleteEntry(alias) }
        }
    }
}

/**
 * Úložiště malých tajemství (osobní API klíč, Garmin tokeny, soukromá Reticulum identita).
 * Nikdy se nezapisují v čitelné podobě; diagnostický export je nezahrnuje.
 * Ne-tajné provozní čítače cooldownů a backoffů se ukládají mimo AEAD v SharedPreferences,
 * aby poškození nebo výpadek Keystoru nikdy neobešly ochranu proti 429 / lockoutu (NEW-11).
 */
class SecretStore internal constructor(
    noBackupDir: File,
    private val vault: KeyVault,
    private val operationalStore: OperationalStateStore,
    private val nowMs: () -> Long = { System.currentTimeMillis() },
) {
    constructor(context: Context, vault: KeyVault) : this(
        noBackupDir = context.noBackupFilesDir,
        vault = vault,
        operationalStore = SharedPrefsOperationalStore(
            context.applicationContext.getSharedPreferences(OPERATIONAL_PREFS_NAME, Context.MODE_PRIVATE),
        ),
    )

    private val dir = File(noBackupDir, "secrets").apply { mkdirs() }
    private val writeLock = Any()

    private fun file(name: String): File {
        require(name != "." && name != ".." && name.matches(Regex("[a-z0-9._-]{1,64}"))) { tr("Neplatný název tajemství", "Invalid secret name") }
        return File(dir, name)
    }

    fun put(name: String, value: ByteArray) = synchronized(writeLock) {
        if (name in OPERATIONAL_STATE_KEYS) {
            operationalStore.putString(name, value.toString(Charsets.UTF_8))
            file(name).delete()
            return@synchronized
        }
        val target = file(name)
        val tmp = File(dir, "$name.tmp")
        val sealed = vault.seal(value)
        FileOutputStream(tmp).use {
            it.write(sealed)
            it.flush()
            it.fd.sync()
        }
        invalidateCache(name)
        try {
            // Atomicky: pád uprostřed zápisu nesmí zničit předchozí hodnotu (např. rotující refresh token).
            if (!tmp.renameTo(target)) {
                target.delete()
                check(tmp.renameTo(target)) { tr("Zápis tajemství selhal", "Writing the secret failed") }
            }
        } finally {
            invalidateCache(name)
        }
    }

    /**
     * Cache dešifrovaných NEKRITICKÝCH tajemství jen v paměti procesu (nikdy na disku). Keystore dešifrování
     * (zvlášť StrongBox) stojí desítky ms a jedna obrazovka čte stejná tajemství opakovaně. Záznam platí jen
     * dokud sedí velikost a čas změny souboru; `put` / `delete` / [evictAll] ho zahodí. Kritická tajemství
     * (identita Reticulum) se nikdy necachují – jejich poškození se musí zjistit při každém čtení.
     */
    private class CachedSecret(val bytes: ByteArray, val lastModified: Long, val length: Long)

    private val cacheLock = Any()
    private val cache = HashMap<String, CachedSecret>()
    private var cacheEpoch = 0L

    private fun invalidateCache(name: String) = synchronized(cacheLock) {
        cacheEpoch++
        cache.remove(name)?.bytes?.fill(0)
    }

    /** Zahodí všechna cachovaná tajemství (obnova po poškození klíče, zamknutí, test). */
    fun evictAll() = synchronized(cacheLock) {
        cacheEpoch++
        cache.values.forEach { it.bytes.fill(0) }
        cache.clear()
    }

    private fun cachedOrNull(name: String, f: File): ByteArray? = synchronized(cacheLock) {
        val hit = cache[name] ?: return null
        if (hit.lastModified == f.lastModified() && hit.length == f.length()) return hit.bytes.copyOf()
        cache.remove(name)?.bytes?.fill(0)
        null
    }

    private fun readThroughCache(name: String, f: File, decrypt: () -> ByteArray): ByteArray {
        cachedOrNull(name, f)?.let { return it }
        val epochBefore = synchronized(cacheLock) { cacheEpoch }
        val lm = f.lastModified()
        val len = f.length()
        val plain = decrypt()
        synchronized(cacheLock) {
            // Souběžný put/delete/evictAll mezi čtením a uložením znamená, že naše hodnota může být zastaralá.
            if (cacheEpoch == epochBefore) cache[name] = CachedSecret(plain.copyOf(), lm, len)
        }
        return plain
    }

    fun get(name: String): ByteArray? {
        if (name in OPERATIONAL_STATE_KEYS) {
            operationalStore.getString(name)?.let { return it.toByteArray(Charsets.UTF_8) }
            val legacy = file(name)
            if (!legacy.exists()) return null
            return try {
                val plain = vault.open(legacy.readBytes())
                operationalStore.putString(name, plain.toString(Charsets.UTF_8))
                legacy.delete()
                plain
            } catch (e: Throwable) {
                if (e is Error) throw e
                val fallback = conservativeCooldownValue(name)
                if (fallback != null) {
                    operationalStore.putString(name, fallback)
                }
                legacy.delete()
                PLog.w("SecretStore", e) { "Poškozený stav cooldownu '$name', aktivován konzervativní cooldown" }
                fallback?.toByteArray(Charsets.UTF_8)
            }
        }

        val f = file(name)
        if (!f.exists()) return null
        if (name in CRITICAL_SECRETS) {
            return try {
                vault.open(f.readBytes())
            } catch (e: Throwable) {
                if (e is Error) throw e
                val recoverable = isRecoverableKeystoreFailure(e)
                vault.reportCriticalFailure(CriticalSecretKind.RETICULUM_IDENTITY, name, e, recoverable = recoverable)
                if (recoverable) {
                    PLog.w("SecretStore", e) { "Přechodná chyba Keystore pro '$name' (lze zkusit znovu)" }
                    throw TransientKeystoreException(name, tr("Úložiště klíčů je pro '$name' dočasně nedostupné.", "The key store is temporarily unavailable for '$name'."), e)
                }
                PLog.e("SecretStore", e) { "Kritické tajemství '$name' selhalo při dešifrování" }
                throw CorruptedSecretException(name, tr("Kritické tajemství '$name' nelze dešifrovat.", "The critical secret '$name' cannot be decrypted."), e)
            }
        }
        return try {
            readThroughCache(name, f) { vault.open(f.readBytes()) }
        } catch (e: GeneralSecurityException) {
            PLog.w("SecretStore", e) { "Nečitelné ne-kritické tajemství '$name', vracím null" }
            null
        } catch (e: ProviderException) {
            PLog.w("SecretStore", e) { "Přechodná chyba Keystore pro ne-kritické tajemství '$name', vracím null" }
            null
        } catch (e: IllegalArgumentException) {
            PLog.w("SecretStore", e) { "Neplatný formát tajemství '$name', vracím null" }
            null
        } catch (e: IllegalStateException) {
            PLog.w("SecretStore", e) { "Chyba klíče pro ne-kritické tajemství '$name', vracím null" }
            null
        } catch (e: IOException) {
            PLog.w("SecretStore", e) { "Chyba čtení tajemství '$name', vracím null" }
            null
        }
    }

    private fun conservativeCooldownValue(name: String): String? = when (name) {
        in OPERATIONAL_COOLDOWN_UNTIL_KEYS -> (nowMs() + CONSERVATIVE_COOLDOWN_MS).toString()
        in OPERATIONAL_FAILURE_COUNT_KEYS -> "3"
        OPERATIONAL_PAUSE_REASON_KEY -> "RATE_LIMITED"
        OPERATIONAL_PAUSE_MESSAGE_KEY ->
            tr(
                "Ochrana proti opakovanému přihlášení byla aktivována po chybě úložiště — přihlaste se prosím ručně.",
                "Protection against repeated sign-in was activated after a storage error — please sign in manually.",
            )
        else -> null
    }

    fun putString(name: String, value: String) = put(name, value.toByteArray(Charsets.UTF_8))
    fun getString(name: String): String? = get(name)?.toString(Charsets.UTF_8)
    fun delete(name: String) {
        if (name in OPERATIONAL_STATE_KEYS) {
            operationalStore.delete(name)
        }
        invalidateCache(name)
        file(name).delete()
        invalidateCache(name)
    }

    fun has(name: String): Boolean =
        (name in OPERATIONAL_STATE_KEYS && operationalStore.getString(name) != null) || file(name).exists()

    private class SharedPrefsOperationalStore(
        private val prefs: android.content.SharedPreferences,
    ) : OperationalStateStore {
        override fun getString(key: String): String? = prefs.getString(key, null)
        override fun putString(key: String, value: String) {
            prefs.edit().putString(key, value).apply()
        }
        override fun delete(key: String) {
            prefs.edit().remove(key).apply()
        }
    }

    companion object {
        const val GARMIN_API_KEY = "garmin.apikey"
        const val GARMIN_API_KEY_EXPIRES = "garmin.apikey.expires"
        const val GARMIN_EXT_TOKENS = "garmin.ext.tokens"
        const val RETICULUM_IDENTITY = "reticulum.identity"
        const val RETICULUM_IDENTITY_ED25519 = "rns.identity.ed25519"
        /** Vlastní RNS ratchety (bezpečnostní audit M5); zapečetěné jako ostatní tajemství, nikdy v záloze. */
        const val RNS_RATCHETS = "rns.ratchets"
        /** RNS 1.6+ stamp vlastního announce (`dest16 | stamp14`); drahý na výpočet, proto se počítá jednou a ukládá. */
        const val RNS_ANNOUNCE_STAMP = "rns.announce.stamp"
        private val CRITICAL_SECRETS = setOf(RETICULUM_IDENTITY, RETICULUM_IDENTITY_ED25519)

        private const val OPERATIONAL_PREFS_NAME = "pulse4_operational_state"
        internal const val CONSERVATIVE_COOLDOWN_MS = 15 * 60_000L

        private val OPERATIONAL_COOLDOWN_UNTIL_KEYS = setOf(
            "garmin.ext.login_cooldown_until_ms",
            "garmin.ext.refresh_blocked_until_ms",
            "withings.auth.net_backoff_until_ms",
            "withings.auth.reauth_cooldown_until_ms",
            "withings.auth.password_cooldown_until_ms",
        )
        private val OPERATIONAL_FAILURE_COUNT_KEYS = setOf(
            "garmin.ext.login_failures",
            "garmin.ext.refresh_failures",
            "withings.auth.net_failures",
            "withings.auth.other_failures",
            "withings.auth.rate_limit_hits",
        )
        private const val OPERATIONAL_PAUSE_REASON_KEY = "withings.auth.paused_reason"
        private const val OPERATIONAL_PAUSE_MESSAGE_KEY = "withings.auth.paused_message"
        internal val OPERATIONAL_STATE_KEYS = OPERATIONAL_COOLDOWN_UNTIL_KEYS +
            OPERATIONAL_FAILURE_COUNT_KEYS +
            OPERATIONAL_PAUSE_REASON_KEY +
            OPERATIONAL_PAUSE_MESSAGE_KEY
    }
}

private const val MAX_CAUSES = 12
private const val SEALED_FILE_SUFFIX = ".enc"

/**
 * Ztráta hlavního klíče: chyba nese [MasterKeyMissingException] z otevření klíče (alias v Keystore neexistuje,
 * zapečetěné soubory ano). Nehádá se podle [SecretSealer.hasMasterKey]: ten při přechodné chybě Keystore vrací
 * `false` a přechodná chyba nesmí vést k mazání.
 */
private fun isMasterKeyLoss(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(MAX_CAUSES).any { it is MasterKeyMissingException }

/**
 * Nezapečetěný stav, který patří ke ztracené databázi a identitě a po „Začít znovu“ by jen škodil:
 * - evidence souborů už stažených z Garmin hodinek (`garmin-ble/synced.txt` a starší `usb-synced.txt`): s ní by se
 *   soubory, které v hodinkách ještě jsou, do nové databáze už nikdy nenačetly;
 * - ratchety kontaktů staré identity a rozpracované zásilky pro propagation uzel (`filesDir`): seznam adres bývalých
 *   kontaktů a zprávy, které už nemá kdo odeslat.
 */
internal fun lostKeyLeftovers(noBackupDir: File, filesDir: File?): List<File> = listOfNotNull(
    File(noBackupDir, "garmin-ble/synced.txt"),
    File(noBackupDir, "garmin-ble/usb-synced.txt"),
    filesDir?.let { File(it, "rns_peer_ratchets.json") },
    filesDir?.let { File(it, "rns_peer_ratchets.json.tmp") },
    filesDir?.let { File(it, "rns_deposit_cache") },
)

/**
 * Smaže databázi, klíč databáze, klíč souborů, všechna tajemství, soubory zapečetěné klíčem souborů (`*.enc`)
 * a nezapečetěný stav vázaný na ztracenou databázi a identitu ([lostKeyLeftovers]).
 *
 * Pořadí je kvůli pádu uprostřed: klíčové soubory, podle kterých se ztráta hlavního klíče pozná (`secrets`,
 * klíč souborů, klíč databáze), jdou až nakonec a klíč databáze úplně poslední (databáze nikdy nezůstane bez
 * klíče, G-11). Přerušené mazání tak další start znovu ohlásí jako ztracený hlavní klíč a obnova ho dokončí;
 * dřív zůstaly po pádu soubory `*.enc`, které už nic nepřečte ani nesmaže.
 */
private fun deleteEverythingSealedByLostKey(noBackupDir: File, filesDir: File?, dbFile: File?) {
    lostKeyLeftovers(noBackupDir, filesDir).forEach { it.deleteRecursively() }
    noBackupDir.walkBottomUp().filter { it.isFile && it.name.endsWith(SEALED_FILE_SUFFIX) }.forEach { it.delete() }
    dbFile?.let { db -> KeyVault.DB_FILE_SUFFIXES.forEach { File(db.absolutePath + it).delete() } }
    File(noBackupDir, "secrets").listFiles()?.forEach { if (it.isFile) it.delete() }
    listOf("${SealedFiles.KEY_NAME}.tmp", SealedFiles.KEY_NAME, "${KeyVault.DB_KEY_NAME}.tmp", KeyVault.DB_KEY_NAME)
        .forEach { File(noBackupDir, it).delete() }
}
