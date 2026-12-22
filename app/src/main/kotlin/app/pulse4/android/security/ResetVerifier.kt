package app.pulse4.android.security

import app.pulse4.domain.runCatchingCancellable
import java.io.File

/** Výsledek čerstvého ověření těsně před obnovou, která něco maže ([KeyVault.checkBeforeReset]). */
enum class ResetCheck {
    /** Selhání trvá a mazání má smysl. */
    PROCEED,

    /** Selhání se zatím neopakovalo v dost startech aplikace (a u selhání Keystore po restartu telefonu). */
    NOT_REPEATED,

    /** Co selhávalo, jde teď přečíst: nic se nemaže a aplikace se jen spustí. */
    RECOVERED,

    /** Úložiště klíčů teď neodpovídá: nic se nemaže, protože by nešlo vytvořit ani náhradu. */
    KEYSTORE_UNAVAILABLE,
}

/**
 * Čerstvé ověření selhání těsně před mazáním. Verdikt na obrazovce obnovy může být minuty starý a úložiště klíčů
 * se mezitím mohlo vzpamatovat; dřív obnova smazala databázi nebo identitu jen podle evidence dřívějších selhání.
 *
 * - Ztracený hlavní klíč: Keystore musí teď prokazatelně fungovat a klíč v něm nebýt
 *   ([SecretSealer.masterKeyProvablyLost]).
 * - Klíč databáze a identita: soubor, který jde teď otevřít, poškozený není. A když hlavní klíč zrovna nejde použít
 *   ani na nová data, mazání by nic nespravilo: ani nový klíč databáze nebo identita by nešly zapečetit.
 * - Nečitelnou databázi ověřuje volající jejím otevřením.
 */
internal class ResetVerifier(
    private val noBackupDir: File,
    private val sealer: SecretSealer,
    private val seal: (ByteArray) -> ByteArray,
    private val open: (ByteArray) -> ByteArray,
) {
    fun check(issue: CorruptedSecretIssue, seen: FailureCount): ResetCheck = when {
        !RecoveryPolicy.destructiveAllowed(issue.kind, issue.recoverable, seen) -> ResetCheck.NOT_REPEATED
        issue.kind == CriticalSecretKind.DB_UNREADABLE -> ResetCheck.PROCEED
        issue.kind == CriticalSecretKind.MASTER_KEY_LOST -> masterKeyLost()
        opensNow(sealedFileOf(issue)) -> ResetCheck.RECOVERED
        !masterKeyWorksNow() -> ResetCheck.KEYSTORE_UNAVAILABLE
        else -> ResetCheck.PROCEED
    }

    private fun masterKeyLost(): ResetCheck = when {
        sealer.masterKeyProvablyLost() -> ResetCheck.PROCEED
        sealer.hasMasterKey() -> ResetCheck.RECOVERED
        else -> ResetCheck.KEYSTORE_UNAVAILABLE
    }

    private fun sealedFileOf(issue: CorruptedSecretIssue): File =
        if (issue.kind == CriticalSecretKind.RETICULUM_IDENTITY) File(noBackupDir, "secrets/${issue.secretName}") else File(noBackupDir, KeyVault.DB_KEY_NAME)

    /** Chybějící soubor „nejde otevřít“: klíč databáze, který zmizel vedle existující databáze, je dál selhání. */
    private fun opensNow(sealedFile: File): Boolean =
        sealedFile.isFile && runCatchingCancellable { open(sealedFile.readBytes()).fill(0) }.isSuccess

    /** Hlavní klíč teď zapečetí a otevře nový blok: selhání se tedy týká jen jednoho souboru, ne úložiště klíčů. */
    private fun masterKeyWorksNow(): Boolean =
        runCatchingCancellable { open(seal(SAMPLE)).contentEquals(SAMPLE) }.getOrDefault(false)

    private companion object {
        val SAMPLE = ByteArray(32) { it.toByte() }
    }
}
