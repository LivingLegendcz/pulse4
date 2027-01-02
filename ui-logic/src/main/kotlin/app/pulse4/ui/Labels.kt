package app.pulse4.ui

import app.pulse4.domain.runCatchingCancellable
import app.pulse4.domain.Provider
import app.pulse4.domain.tr
import app.pulse4.provider.AreaResult
import app.pulse4.provider.PARTIAL_PREFIX
import app.pulse4.provider.ProviderError
import app.pulse4.provider.RetryAction
import app.pulse4.sharing.Category
import app.pulse4.sharing.ConsentSubject
import app.pulse4.sharing.Field
import app.pulse4.sharing.MembershipAction
import app.pulse4.sharing.PlanRight
import app.pulse4.sharing.RevocationLimit
import app.pulse4.sharing.TimeScope
import java.time.LocalDate
import app.pulse4.sync.DeliveryState
import app.pulse4.training.ExportLevel
import app.pulse4.training.ProposalStatus

/** Všechny texty, které popisují stav. Stavy říkají jen to, co lze doložit. */
object Labels {
    fun delivery(s: DeliveryState) = when (s) {
        DeliveryState.QUEUED -> tr("Čeká na spojení", "Waiting for a connection")
        DeliveryState.HANDED_TO_TRANSPORT -> tr("Předáno síti (nepotvrzeno aplikací příjemce)", "Handed to the network (not confirmed by the recipient's app)")
        DeliveryState.STORED_IN_PROPAGATION -> tr("Uloženo ve schránce, čeká na vyzvednutí", "Stored in the mailbox, waiting to be picked up")
        DeliveryState.ACKED -> tr("Potvrzeno příjemcem", "Confirmed by the recipient")
        DeliveryState.CANCELLED -> tr("Zrušeno", "Cancelled")
        DeliveryState.SUPERSEDED -> tr("Nahrazeno novější verzí", "Replaced by a newer version")
        DeliveryState.EXPIRED_NEEDS_SNAPSHOT -> tr("Vypršelo / odmítnuto – pošlou se aktuální data", "Expired / rejected – current data will be sent")
        DeliveryState.FAILED_PERMANENT -> tr(
            "Neodesláno – odmítnuto serverem (zkusí se znovu po změně serveru, na Wi-Fi nebo při ruční synchronizaci)",
            "Not sent – rejected by the server (tried again after a server change, on Wi-Fi or with a manual sync)",
        )
        DeliveryState.REJECTED_BY_PEER -> tr("Odmítnuto aplikací příjemce – sama se znovu neposílá", "Rejected by the recipient's app – it is not sent again by itself")
    }

    /** Čitelný důvod chyby doručení (kódy z transportní vrstvy přeloží, ostatní nechá). */
    fun deliveryError(reason: String): String = when {
        reason.startsWith(app.pulse4.sync.TransportResult.TOO_LARGE) ->
            tr("zpráva je větší, než schránka přijímá", "the message is larger than the mailbox accepts") +
                (reason.substringAfter(':', "").trim().takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: "")
        reason.startsWith(app.pulse4.sync.TransportResult.REJECTED_BY_NODE) ->
            tr("schránka zprávu odmítla (limit velikosti nebo pravidla serveru)", "the mailbox rejected the message (size limit or server rules)")
        reason == app.pulse4.sync.RejectReason.UNKNOWN_SCHEMA.name ->
            tr(
                "aplikace příjemce této zprávě nerozumí (starší verze aplikace); odejde, až si ji příjemce aktualizuje",
                "the recipient's app does not understand this message (older app version); it goes out once the recipient updates it",
            )
        reason == app.pulse4.sync.RejectReason.INVALID_PAYLOAD.name ->
            tr("aplikace příjemce obsah zprávy nepřijala", "the recipient's app did not accept the content of the message")
        else -> TransportReasonLabels.describe(reason) ?: reason
    }

    /** Krátký štítek vedle názvu tréninku; co přesně se ví o hodinkách, říká věta pod ním. */
    fun export(l: ExportLevel) = when (l) {
        ExportLevel.LOCAL_ONLY -> tr("Jen v telefonu", "Only on the phone")
        ExportLevel.IN_GARMIN_CONNECT -> tr("Uloženo v Garmin Connect", "Saved in Garmin Connect")
        ExportLevel.SCHEDULED, ExportLevel.DEVICE_REQUESTED -> tr("V kalendáři Garminu", "In the Garmin calendar")
        ExportLevel.DEVICE_VERIFIED -> tr("V hodinkách", "On the watch")
    }

    fun proposal(s: ProposalStatus) = when (s) {
        ProposalStatus.PENDING -> tr("Čeká na přijetí vlastníkem", "Waiting for the owner to accept")
        ProposalStatus.ACCEPTED -> tr("Přijato", "Accepted")
        ProposalStatus.REJECTED -> tr("Zamítnuto", "Rejected")
        ProposalStatus.CONFLICT -> tr("Konflikt: změna vychází ze starší verze plánu", "Conflict: the change is based on an older version of the plan")
    }

    fun provider(p: Provider) = when (p) {
        Provider.WITHINGS_API -> "Withings"
        Provider.WITHINGS_DIRECT -> tr("Withings (přímo z hodinek)", "Withings (directly from the watch)")
        Provider.GARMIN_DIRECT -> tr("Garmin (přímo z hodinek)", "Garmin (directly from the watch)")
        Provider.COROS -> "Coros"
        Provider.POLAR_DIRECT -> tr("Polar (přímo z hodinek)", "Polar (directly from the watch)")
        Provider.SUUNTO_DIRECT -> tr("Suunto (přímo z hodinek)", "Suunto (directly from the watch)")
        Provider.HEALTH_CONNECT -> "Health Connect"
        Provider.MANUAL -> tr("CSV / ruční", "CSV / manual")
        Provider.GARMIN_PERSONAL -> "Garmin"
        Provider.GARMIN_EXTENDED -> tr("Garmin (doplněk)", "Garmin (add-on)")
        Provider.BLE_HEART_RATE -> tr("Bluetooth pás / hodinky", "Bluetooth strap / watch")
    }

    val field: Map<Field, String> get() = mapOf(
        Field.SLEEP_DURATION to tr("Spánek: délka", "Sleep: duration"), Field.SLEEP_SCORE to tr("Spánek: skóre", "Sleep: score"), Field.SLEEP_STAGES to tr("Spánek: fáze", "Sleep: stages"),
        Field.BB_LAST to tr("Body Battery: denní maximum", "Body Battery: daily maximum"),
        Field.BB_MIN_MAX to "Body Battery: min/max",
        Field.BB_SERIES to tr("Body Battery: průběh", "Body Battery: course of the day"),
        Field.HR_DAILY to tr("Tep: klidový tep", "Heart rate: resting"), Field.HR_SERIES to tr("Tep: detailní řada", "Heart rate: detailed series"),
        Field.HRV_DAILY to tr("HRV: denní souhrn", "HRV: daily summary"), Field.HRV_SERIES to tr("HRV: detailní řada", "HRV: detailed series"),
        Field.ACT_SUMMARY to tr("Aktivita: souhrn", "Activity: summary"), Field.ACT_CHARTS to tr("Aktivita: grafy", "Activity: charts"), Field.ACT_ROUTE to tr("Aktivita: trasa", "Activity: route"),
        Field.ACT_FULL_RECORD to tr("Aktivita: trasa (dříve „úplný záznam“)", "Activity: route (formerly “full recording”)"), Field.ACT_EXACT_TIME to tr("Aktivita: přesný čas", "Activity: exact time"),
        Field.WEIGHT to tr("Váha (výchozí vypnuto)", "Weight (off by default)"), Field.BODY_FAT to tr("Tělesný tuk (výchozí vypnuto)", "Body fat (off by default)"),
        Field.STEPS_DAILY to tr("Kroky: počet za den", "Steps: daily count"),
    )

    fun field(f: Field) = field[f] ?: f.name

    fun category(c: Category) = when (c) {
        Category.SLEEP -> tr("Spánek", "Sleep")
        Category.BODY_BATTERY -> "Body Battery"
        Category.HEART_RATE -> tr("Tep", "Heart rate")
        Category.HRV -> "HRV"
        Category.ACTIVITY -> tr("Aktivity", "Activities")
        Category.BODY_COMPOSITION -> tr("Tělesné složení", "Body composition")
        Category.STEPS -> tr("Kroky", "Steps")
    }

    /** Krátký název pole bez předpony kategorie ("Spánek: délka" -> "délka"). */
    fun fieldShort(f: Field): String = field(f).substringAfter(": ").substringBefore(" (")

    fun planRight(r: PlanRight) = when (r) {
        PlanRight.VIEW -> "zobrazit"
        PlanRight.COPY -> tr("kopírovat", "copy")
        PlanRight.PROPOSE -> tr("navrhovat změny", "suggest changes")
        PlanRight.EDIT -> tr("upravovat", "edit")
    }

    private fun czDate(iso: String?): String =
        iso?.let { runCatchingCancellable { LocalDate.parse(it) }.getOrNull() }?.let { dates("d. M. yyyy", "d MMM yyyy").format(it) } ?: "?"

    /** Časové období sdílení lidsky ("průběžně od 1. 3. 2026"). */
    fun scope(s: TimeScope) = when (s.kind) {
        TimeScope.Kind.ONCE -> tr("jednorázově ${czDate(s.from)} až ${czDate(s.to)}", "one-time ${czDate(s.from)} to ${czDate(s.to)}")
        TimeScope.Kind.FROM -> "od ${czDate(s.from)}"
        TimeScope.Kind.CONTINUOUS -> tr("průběžně od ${czDate(s.from)}", "ongoing since ${czDate(s.from)}")
    }

    /** Zdroje dat; `null` = všechny. */
    fun sources(p: Set<Provider>?): String =
        if (p == null) tr("všechny zdroje", "all sources") else p.map(::provider).sorted().joinToString(", ").ifEmpty { tr("žádný zdroj", "no source") }

    /** Typ žádosti dítěte o souhlas, jak ho vidí rodič. */
    fun consentSubject(subject: ConsentSubject, action: MembershipAction? = null) = when (subject) {
        ConsentSubject.SHARE_GRANT -> tr("Sdílení metrik", "Sharing metrics")
        ConsentSubject.CIRCLE_MEMBERSHIP -> if (action == MembershipAction.CREATE) tr("Založení kruhu", "Creating a circle") else tr("Vstup do kruhu", "Joining the circle")
        ConsentSubject.GUARDIAN_ADD -> tr("Přidání dalšího rodiče", "Adding another parent")
    }

    /** Poznámka u odvolání / zúžení: co P2P nemůže zaručit. */
    val DELIVERED_DATA_NOTE get() = tr("Data, která už byla doručena, nemusí jít vzít zpět.", "Data already delivered may not be possible to take back.")

    /** Omezení odvolání se popisují přesně a bez slibů navíc. */
    fun revocation(l: RevocationLimit) = when (l) {
        RevocationLimit.ALREADY_DELIVERED_CANNOT_BE_RECALLED -> tr(
            "Už doručená data nelze spolehlivě vzít zpět; příjemci byl odeslán požadavek na odstranění.",
            "Data already delivered cannot be reliably taken back; the recipient was sent a request to delete it.",
        )
        RevocationLimit.MESSAGES_ON_FOREIGN_NODE_MAY_REMAIN -> tr(
            "Zprávy čekající v cizí schránce nemusí jít odvolat.",
            "Messages waiting in someone else's mailbox may not be possible to withdraw.",
        )
        RevocationLimit.OFFLINE_RECIPIENT_LEARNS_LATER -> tr(
            "Offline zařízení se o odvolání dozví až po doručení nového stavu.",
            "Offline devices learn about the revocation only after the new state is delivered.",
        )
    }

    fun revocation(ls: Collection<RevocationLimit>) = RevocationLimit.entries.filter { it in ls }.map(::revocation)

    /** Chyba poskytovatele srozumitelně; žádné vymyšlené „chyba serveru“, když jde o konfiguraci. */
    fun error(e: ProviderError) = when (e) {
        is ProviderError.Unauthorized -> tr(
            "Přihlášení nebo klíč už neplatí – vložte nový klíč / přihlaste se znovu.",
            "The sign-in or key is no longer valid – enter a new key / sign in again.",
        )
        is ProviderError.Forbidden -> tr("Služba odmítla přístup (403). Nic se neopakuje.", "The service refused access (403). Nothing is retried.")
        is ProviderError.RateLimited -> e.retryAfterS?.let { tr("Limit služby, další pokus za $it s.", "Service limit, next attempt in $it s.") } ?: tr("Limit služby, zkusí se později.", "Service limit, will be tried later.")
        is ProviderError.Network -> tr("Síť není dostupná.", "The network is not available.")
        is ProviderError.MfaRequired -> tr("Je potřeba ověřovací kód.", "A verification code is needed.")
        is ProviderError.NotConfigured -> tr("Není nakonfigurováno: ${e.what}", "Not configured: ${e.what}")
        is ProviderError.Server -> tr("Chyba služby (${e.code}).", "Service error (${e.code}).")
        is ProviderError.Timeout -> tr("Odpověď nedorazila; výsledek je nejistý.", "No answer arrived; the result is uncertain.")
    }

    /** UX-5: Lidská zpráva pro chyby přihlášení bez technických detailů (`e::class.simpleName` / `e.message`). */
    fun loginError(e: Throwable): String = when (e) {
        is ProviderError.MfaRequired -> tr(
            "Garmin vyžaduje dvoufázový kód – zadejte ho do pole Ověřovací kód a potvrďte.",
            "Garmin requires a two-step code – enter it in the Verification code field and confirm.",
        )
        is ProviderError.Unauthorized -> tr(
            "Neplatný e-mail, heslo nebo ověřovací kód. Zkontrolujte údaje a zkuste to znovu.",
            "Invalid email, password or verification code. Check the details and try again.",
        )
        is ProviderError.Forbidden -> tr("Přístup byl službou odepřen. Zkuste se přihlásit později.", "The service denied access. Try signing in later.")
        is ProviderError.RateLimited -> e.retryAfterS?.let {
            tr("Příliš mnoho pokusů o přihlášení. Zkuste to znovu za $it s.", "Too many sign-in attempts. Try again in $it s.")
        } ?: tr("Příliš mnoho pokusů o přihlášení. Počkejte prosím několik minut a zkuste to znovu.", "Too many sign-in attempts. Please wait a few minutes and try again.")
        is ProviderError.Network -> tr(
            "Nepodařilo se připojit ke službě. Zkontrolujte připojení k internetu a zkuste to znovu.",
            "Could not connect to the service. Check your internet connection and try again.",
        )
        is ProviderError.Timeout -> tr("Spojení se službou vypršelo. Zkuste to znovu.", "The connection to the service timed out. Try again.")
        is ProviderError.NotConfigured -> tr("Přihlášení není správně nastaveno. Zkontrolujte údaje účtu.", "The sign-in is not set up correctly. Check the account details.")
        is ProviderError.Server -> tr("Služba je dočasně nedostupná. Zkuste to prosím za chvíli.", "The service is temporarily unavailable. Please try again in a moment.")
        is java.net.UnknownHostException, is java.net.ConnectException ->
            tr("Nepodařilo se připojit k internetu. Zkontrolujte síť a zkuste to znovu.", "Could not connect to the internet. Check the network and try again.")
        is java.net.SocketTimeoutException ->
            tr("Spojení vypršelo. Zkuste to znovu.", "The connection timed out. Try again.")
        else -> tr("Přihlášení se nezdařilo. Zkontrolujte údaje a připojení a zkuste to znovu.", "Sign-in failed. Check the details and the connection and try again.")
    }

    /** Převod stabilního kódu chyby synchronizace uloženého v `AreaState.lastError` na čitelný český text. */
    fun syncError(code: String): String = when (code) {
        "Unauthorized" -> tr("Přihlášení nebo klíč už neplatí – přihlaste se znovu.", "The sign-in or key is no longer valid – sign in again.")
        "Forbidden" -> tr("Služba odmítla přístup (403).", "The service refused access (403).")
        "RateLimited" -> tr("Limit požadavků služby, zkusí se později.", "Service request limit, will be tried later.")
        "Network" -> tr("Síť není dostupná.", "The network is not available.")
        "MfaRequired" -> tr("Je potřeba ověřovací kód.", "A verification code is needed.")
        "NotConfigured" -> tr("Chybí ověřené nastavení.", "Verified settings are missing.")
        "Server" -> tr("Chyba serveru služby.", "Error on the service's server.")
        "Timeout" -> tr("Spojení vypršelo.", "The connection timed out.")
        "EmptyResponse" -> tr("Služba nevrátila žádná data.", "The service returned no data.")
        "Unreadable" -> tr("Data přišla v podobě, kterou aplikace neumí přečíst.", "The data came in a form the app cannot read.")
        else -> if (code.startsWith(PARTIAL_PREFIX)) partialSyncError(code.removePrefix(PARTIAL_PREFIX)) else code
    }

    /** `RESTING_HEART_RATE=Forbidden,STEPS=EmptyResponse` → čitelný český výčet metrik, které se nestáhly nebo přišly prázdné. */
    private fun partialSyncError(list: String): String {
        val parts = list.split(',').filter { it.isNotBlank() }.map { item ->
            val metric = item.substringBefore('=')
            val code = item.substringAfter('=', "")
            "${metricName(metric)}: ${syncError(code)}"
        }
        return tr("Část metrik se nestáhla – ", "Some metrics were not downloaded – ") + parts.joinToString("; ")
    }

    private fun metricName(name: String): String = when (name) {
        "RESTING_HEART_RATE" -> tr("Klidový tep", "Resting heart rate")
        "STEPS" -> tr("Kroky", "Steps")
        "STRESS" -> tr("Stres", "Stress")
        "BODY_BATTERY" -> "Body Battery"
        "SPO2" -> "SpO2"
        "HRV" -> "HRV"
        "WEIGHT" -> tr("Váha", "Weight")
        "BODY_FAT" -> tr("Tělesný tuk", "Body fat")
        "SLEEP" -> tr("Spánek", "Sleep")
        "ECG" -> "EKG"
        "WORKOUTS" -> tr("Tréninky", "Workouts")
        else -> name
    }

    fun action(a: RetryAction) = when (a) {
        RetryAction.RefreshTokenOnce -> tr("Obnovuje se přístup", "Access is being renewed")
        RetryAction.NeedNewApiKey -> tr("Je potřeba nový klíč / nové přihlášení", "A new key / new sign-in is needed")
        is RetryAction.WaitAndRetry -> tr("Zkusí se znovu za ${a.delayMs / 1000} s", "Will be tried again in ${a.delayMs / 1000} s")
        RetryAction.ShowForbidden -> tr("Přístup odepřen (403)", "Access denied (403)")
        RetryAction.PauseForMfa -> tr("Čeká na ověřovací kód", "Waiting for a verification code")
        RetryAction.ShowNetworkUnavailable -> tr("Síť není dostupná", "The network is not available")
        RetryAction.ShowNotConfigured -> tr("Chybí ověřené nastavení", "Verified settings are missing")
    }

    fun result(r: AreaResult?) = when (r) {
        null -> tr("Nespuštěno", "Not run")
        is AreaResult.Success -> "${CzechPlural.word(r.saved, "Stažen", "Staženy", "Staženo", "Downloaded", "Downloaded")} ${CzechPlural.records(r.saved)}"
        is AreaResult.Deferred -> tr("Odloženo (limit služby)", "Postponed (service limit)")
        is AreaResult.NeedsUser -> action(r.action)
        is AreaResult.Failed -> error(r.error)
        AreaResult.Skipped -> tr("Přeskočeno (čeká se na odložení)", "Skipped (waiting for the delay)")
    }
}
