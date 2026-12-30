package app.pulse4.android.di

import app.pulse4.android.data.AreaStateRow
import app.pulse4.domain.Provider
import app.pulse4.provider.SyncArea
import java.security.MessageDigest

/**
 * Hlídá, ke kterému účtu Garmin Connect patří uložená data (H2-V03).
 *
 * Identifikátor účtu v datech je konstanta, takže po přihlášení k jinému účtu (omyl, účet partnera, starý účet)
 * by se historie dvou lidí slila a kurzory by novému účtu zakryly starší data. Guard si proto pamatuje otisk
 * přihlášeného účtu; při změně vynuluje kurzory, a než se cokoli stáhne, nechá uživatele rozhodnout, zda data
 * předchozího účtu ponechat, nebo odstranit.
 *
 * Otisk je zkrácený SHA-256 e-mailu (malými písmeny); samotný e-mail se do nastavení neukládá.
 */
internal class GarminAccountGuard(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
    private val data: Data,
) {
    /** Zásahy do uložených dat; oddělené kvůli testům bez databáze. */
    interface Data {
        /** Vynuluje kurzory oblastí Garminu, aby se historie nového účtu načetla od začátku. */
        fun resetCursors()

        /** Odstraní data stažená z Garmin Connect (měření i aktivity); data přímo z hodinek a ruční importy nechá. */
        fun removeCloudData()
    }

    val pending: Boolean get() = read(K_PENDING) == "1"

    /** Od kdy smí synchronizace mazat aktivity chybějící v seznamu: starší mohou patřit ponechanému předchozímu účtu. */
    val deleteFloorMs: Long? get() = read(K_SWITCHED_AT)?.toLongOrNull()

    /** Zapamatuje účet starší instalace, která otisk ještě nemá (aby šlo pozdější přepojení poznat). */
    fun rememberCurrent(email: String?) {
        val now = fingerprint(email) ?: return
        if (read(K_FINGERPRINT).isNullOrBlank()) write(K_FINGERPRINT, now)
    }

    /**
     * Volá se po úspěšném přihlášení, před první synchronizací. Vrací true, když se čeká na rozhodnutí uživatele
     * ([keepPrevious] / [removePrevious]); při změně účtu se zároveň vynulují kurzory.
     */
    fun onLogin(email: String?, nowMs: Long): Boolean {
        val now = fingerprint(email) ?: return pending
        val before = read(K_FINGERPRINT)
        write(K_FINGERPRINT, now)
        if (!before.isNullOrBlank() && before != now) {
            write(K_SWITCHED_AT, nowMs.toString())
            write(K_PENDING, "1")
            data.resetCursors()
        }
        return pending
    }

    /** Uživatel chce data předchozího účtu ponechat. */
    fun keepPrevious() = write(K_PENDING, "0")

    /** Uživatel chce data předchozího účtu odstranit; kurzory se nulují znovu, kdyby mezitím proběhla synchronizace. */
    fun removePrevious() {
        data.removeCloudData()
        data.resetCursors()
        write(K_PENDING, "0")
    }

    companion object {
        const val K_FINGERPRINT = "garmin.accountFingerprint"
        const val K_PENDING = "garmin.accountChangePending"
        const val K_SWITCHED_AT = "garmin.accountSwitchedAtMs"
        private const val FINGERPRINT_BYTES = 8
        private const val CHUNK = 500

        fun fingerprint(email: String?): String? {
            val clean = email?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return MessageDigest.getInstance("SHA-256").digest(clean.toByteArray())
                .take(FINGERPRINT_BYTES).joinToString("") { "%02x".format(it) }
        }

        fun of(sl: ServiceLocator): GarminAccountGuard = GarminAccountGuard(
            read = sl.settings::getRaw,
            write = sl.settings::put,
            data = object : Data {
                override fun resetCursors() {
                    // Váha má vlastní zdroj (Withings) a vlastní hlídání profilu.
                    for (area in SyncArea.entries.filter { it != SyncArea.WEIGHT }) {
                        sl.db.areaStates().put(AreaStateRow(area.name, null, null, null, null, null))
                    }
                }

                override fun removeCloudData() = sl.db.runInTransaction {
                    val observations = sl.db.observations()
                    for (provider in listOf(Provider.GARMIN_PERSONAL, Provider.GARMIN_EXTENDED)) {
                        // Měkké smazání: příjemci sdílení dostanou odvolání stejnou cestou jako u jiných smazaných měření.
                        observations.idsForAccount(provider.name, sl.settings.accountId).chunked(CHUNK).forEach(observations::markDeleted)
                    }
                    val activities = sl.db.activities()
                    for (id in (activities.allIds() + sl.db.activityEdits().deleted().map { it.activityId }).filter { it.startsWith("garmin-") }) {
                        activities.delete(id)
                        activities.deleteTrack(id)
                        sl.db.activityEdits().delete(id)
                    }
                }
            },
        )
    }
}
