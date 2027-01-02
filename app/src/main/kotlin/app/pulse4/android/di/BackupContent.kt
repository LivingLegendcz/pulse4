package app.pulse4.android.di

import app.pulse4.android.data.ActivityEditRow
import app.pulse4.android.data.ActivityRow
import app.pulse4.android.data.ExcludedRow
import app.pulse4.android.data.ExportRow
import app.pulse4.android.data.ObservationRow
import app.pulse4.android.data.PlanRevisionRow
import app.pulse4.android.data.SettingRow
import app.pulse4.android.data.Settings
import app.pulse4.android.data.ShareChangeLog
import app.pulse4.android.data.TemplateRow
import app.pulse4.android.data.TrackRow
import app.pulse4.android.data.ZoneMode
import app.pulse4.android.data.ZoneModes
import app.pulse4.android.ui.KEY_HR_MAX
import app.pulse4.ui.SyncProvider
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.json.Json

/**
 * Obsah zálohy verze 2: které tabulky a nastavení archiv nese a jak vypadá jejich řádek.
 *
 * Archiv začíná položkou [MANIFEST], za ní jdou tabulky jako JSON Lines (jeden řádek tabulky = jeden řádek textu se
 * všemi sloupci). Čtení neznámé položky i neznámá pole ignoruje, takže pozdější verze může obsah rozšířit (například
 * o volitelnou část s identitou); [BackupManifest.minReaderSchema] řekne starší aplikaci, zda archiv ještě smí obnovit.
 *
 * Datová část nenese nic, co je vázané na identitu nebo zařízení: tokeny a klíče, soukromá Reticulum identita, věk,
 * souhlasy zástupců, rodinné vazby, kontakty, sdílení ani kruhy (viz [excludedTables]). Review G-01: to, co patří
 * k identitě, nese jen volitelná část s identitou pro přesun na nový telefon ([IdentityBackupContent]); bez ní je
 * obnovený telefon novou identitou jako dosud.
 */
internal object BackupContent {
    /** Verze obsahu. Zvyšuje se se změnou, kterou starší čtení nesmí přehlédnout (pak roste i `minReaderSchema`). */
    const val SCHEMA = 1
    const val APP = "pulse4"

    const val MANIFEST = "manifest.json"
    const val OBSERVATIONS = "observations.jsonl"
    const val EXCLUSIONS = "exclusions.jsonl"
    const val ACTIVITIES = "activities.jsonl"
    const val TRACKS = "tracks.jsonl"
    const val ACTIVITY_EDITS = "activity_edits.jsonl"
    const val PLANS = "plans.jsonl"
    const val TEMPLATES = "templates.jsonl"
    const val EXPORTS = "exports.jsonl"
    const val PREFERENCES = "preferences.jsonl"

    /** Položky zálohy verze 1 (celé tabulky jako jedno pole JSON, bez `origin`, bez smazaných řádků). */
    const val V1_OBSERVATIONS = "observations.json"
    const val V1_ACTIVITIES = "activities.json"
    const val V1_PLANS = "plans.json"
    const val V1_TRACK_PREFIX = "tracks/"
    const val V1_TRACK_SUFFIX = ".json"
    const val LINES_SUFFIX = ".jsonl"

    /** Vlastní konfigurace: záloha musí unést i hodnotu, kterou přenosový formát odmítá (NaN v měření). */
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        explicitNulls = false
        allowSpecialFloatingPointValues = true
    }

    /** Tabulky, jejichž řádky záloha nese celé. Test porovnává sloupce se schématem Room, takže nový sloupec nezapadne. */
    val exportedTables: Map<String, SerialDescriptor> = mapOf(
        "observation" to ObservationLine.serializer().descriptor,
        "excluded_measurement" to ExclusionLine.serializer().descriptor,
        "activity" to ActivityLine.serializer().descriptor,
        "track" to TrackLine.serializer().descriptor,
        "activity_edit" to ActivityEditLine.serializer().descriptor,
        "plan_revision" to PlanRevisionLine.serializer().descriptor,
        "workout_template" to TemplateLine.serializer().descriptor,
        "export_record" to ExportLine.serializer().descriptor,
        // Z nastavení jen klíče z [preferenceKeys].
        "setting" to SettingLine.serializer().descriptor,
    )

    /** Tabulky, které se záměrně nezálohují, s důvodem. Nová tabulka musí přibýt sem, nebo do [exportedTables]. */
    val excludedTables: Map<String, String> = mapOf(
        "source_record" to "surové odpovědi poskytovatelů slouží jen k diagnostice posledních importů",
        "area_state" to "kurzory synchronizace patří k účtu připojenému na tomto zařízení; nový telefon stahuje od začátku",
        "contact" to "nová identita nedědí starou důvěru, kontakty se ověřují znovu; s identitou je nese jen část s identitou",
        "share_grant" to "sdílení se po obnově potvrzuje znovu, nikdy se neobnovuje jako aktivní; s identitou ho nese jen část s identitou",
        "grp" to "kruhy jsou vázané na identity členů; po obnově se zakládají nebo přijímají znovu; s identitou je nese jen část s identitou",
        "outbox" to "fronta zpráv podepsaných starou identitou",
        "receipt" to "evidence přijatých zpráv staré identity",
        "received_object" to "data sdílená jinými lidmi; po obnovení sdílení přijdou znovu",
        "received_tombstone" to "evidence odvolaných sdílených objektů staré identity",
        "sent_projection" to "evidence odeslaného sdílení staré identity",
        "delivered_key" to "evidence odeslaného sdílení staré identity",
        "proposal" to "návrhy změn plánu od lidí, se kterými se sdílení potvrzuje znovu",
        "family_link" to "rodinné vazby jsou vázané na podpisové klíče a identitu; přenáší je jen část s identitou",
        "pending_request" to "čekající žádosti rodinných vazeb staré identity",
        "guardian_consent" to "souhlas zástupce je vázán na klíče zástupců a na identitu dítěte; přenáší ho jen část s identitou",
    )

    /**
     * Tabulky, které si aplikace zakládá sama mimo schéma Room (test je hledá ve skutečné databázi). Záloha je nenese.
     */
    val excludedRawTables: Map<String, String> = mapOf(
        ShareChangeLog.TABLE to "pracovní evidence změněných dnů a aktivit pro plánovač sdílení; při obnově ji plní triggery nad vkládanými řádky",
    )

    /**
     * Nastavení, která záloha nese: jen volby uživatele nezávislé na zařízení. Věk, souhlasy, tokeny, spárovaná
     * zařízení, síťová konfigurace, stav migrací a kurzory importu sem nepatří.
     *
     * Časové pásmo se přenáší jen jako výslovná volba ([ZONE_MODE] = pevné pásmo a k němu [FIXED_ZONE]); pásmo,
     * které jen kopíruje telefon, patří k zařízení a v záloze není (viz [exportable]). Mapový podklad se nepřenáší
     * záměrně: jeho volba je souhlas s tím, že se právě tento telefon spojí se serverem dlaždic, a adresa vlastního
     * zdroje může nést klíč k cizí službě.
     */
    val preferenceKeys: List<String> = listOf(
        "displayName", PRIVACY_ZONES, "unitSystem", "showChartPoints", "showAllTodayWidgets", "todayWidgetOrder",
        "metricsFilterState", "weightFilterEnabled", "weightFilterMinKg", "weightFilterMaxKg",
        CONFIRMED_WEIGHINGS, "body3dGenderOverride", "hcHiddenOrigins", "ble.hr.morningDurationMs", KEY_HR_MAX, ZONE_MODE,
        FIXED_ZONE, Settings.KEY_THRESHOLD_PACE, Settings.KEY_FTP, Settings.KEY_CHOICE_ORDER, Settings.KEY_EQUIPMENT, Settings.KEY_MOBILITY_ON_WATCH, Settings.KEY_ILLNESS, Settings.KEY_RUN_GOAL,
        Settings.KEY_BREATHING_RATE, Settings.KEY_BREATHING_DURATION, Settings.KEY_BREATHING_VIBRATION,
    ) + SyncProvider.entries.map { "sync.${it.key}.intervalMin" }

    /**
     * Nastavení, která záloha dřív nesla a aplikace je už nemá (H2-11: neměla žádný zápis ani UI, chovala se jako
     * konstanty). Starší záloha je může obsahovat: obnova je mlčky vynechá a nepočítá je mezi položky, „které tato
     * verze neumí přečíst“. Ta hláška uživatele posílá aktualizovat aplikaci, a tady není co aktualizovat.
     */
    val retiredPreferenceKeys: Set<String> = setOf("weightPref", "childWeightAutoForward", "childWeightMinKg", "childWeightMaxKg")

    const val PRIVACY_ZONES = "privacyZones"

    /** Vážení potvrzená jako „Moje“: seznam rozhodnutí, obnova ho sjednocuje s místním. */
    const val CONFIRMED_WEIGHINGS = "confirmedWeighings"
    const val ZONE_MODE = ZoneModes.KEY
    const val FIXED_ZONE = "zoneId"

    /** Z uložených nastavení jen to, co smí telefon opustit: režim pásma a pásmo jen tehdy, když je uživatel zafixoval. */
    fun exportable(rows: List<SettingRow>): List<SettingRow> {
        val zoneIsFixed = rows.any { it.key == ZONE_MODE && it.value == ZoneMode.FIXED.name }
        return rows.filter { zoneIsFixed || (it.key != ZONE_MODE && it.key != FIXED_ZONE) }
    }

    /** Poslední revize plánu ze zálohy, jejíž jednotky už byly přeneseny do místního plánu s jiným ID. */
    fun importedPlanKey(planId: String) = "training.restoredPlan.$planId"
}

/**
 * Jednorázové opravy uložených dat. Řádky obnovené ze zálohy, která vznikla před opravou, jí musí projít znovu:
 * manifest proto nese opravy, které zdrojová databáze už měla hotové, a obnova u ostatních smaže místní příznak.
 */
internal enum class ContentMigration(
    val flag: String,
    val entry: String,
    val extraKeys: List<String> = emptyList(),
    /** Hodnota příznaku po dokončení opravy; `null` = dokončení značí pouhá přítomnost klíče. */
    val doneValue: String? = "true",
) {
    BODY_BATTERY_DEDUP("migration.bb_dedup_v1", BackupContent.OBSERVATIONS),
    DAILY_METRICS_DEDUP(GarminDailyMetrics.RESTORE_FLAG, BackupContent.OBSERVATIONS),
    MULTISPORT_REPAIR("migration.multisport_repair_v1", BackupContent.ACTIVITIES),
    MULTISPORT_NET_REPAIR(ImportService.MULTISPORT_NET_REPAIR_FLAG, BackupContent.ACTIVITIES),
    ACTIVITY_KINDS(ActivityKindRepair.FLAG, BackupContent.ACTIVITIES),
    FABRICATED_CLEANUP(
        ServiceMigrations.KEY_FABRICATED_CLEANUP_V2,
        BackupContent.ACTIVITIES,
        ServiceMigrations.FABRICATED_CLEANUP_STATE_KEYS,
        doneValue = null,
    ),

    /** Noci uložené dvakrát (spánek, noční HRV): záloha z doby před sloučením je přinese znovu. */
    NIGHT_COLLAPSE(GarminDailyMetrics.NIGHT_COLLAPSE_FLAG, BackupContent.OBSERVATIONS),

    /** Body Battery jako denní maximum: řádky ze starší zálohy nesou ještě poslední hodnotu dne a stáhnou se znovu. */
    BODY_BATTERY_DAY_PEAK(BodyBatteryHistory.REFRESH_FLAG, BackupContent.OBSERVATIONS),

    /** Aktivity stažené z hodinek a uložené dřív jako ruční import; přeznačení jde jen podle kopií souborů v telefonu. */
    WATCH_IMPORT_RELABEL(GarminDirectService.RELABEL_FLAG, BackupContent.ACTIVITIES, doneValue = "1"),

    /** Kroky z hodinek započtené o půlnoci i do dalšího dne: starší záloha je přinese znovu. */
    WATCH_DAY_COUNTERS(GarminDirectService.DAY_COUNTERS_FLAG, BackupContent.OBSERVATIONS),

    /** Zdravotní snímky z hodinek uložené dřív mezi aktivitami: starší záloha je přinese znovu. */
    WATCH_SNAPSHOTS(GarminDirectService.SNAPSHOTS_FLAG, BackupContent.ACTIVITIES),
    ;

    /** Je oprava ve zdrojové databázi hotová? */
    fun isDone(value: String?): Boolean = if (doneValue == null) value != null else value == doneValue

    val keys: List<String> get() = listOf(flag) + extraKeys
}

@Serializable
internal data class BackupManifest(
    val app: String = BackupContent.APP,
    /** Verze kontejneru (1 = jeden blok v paměti, 2 = proudový archiv). */
    val format: Int = 0,
    /** Verze obsahu; 0 = záloha verze 1 bez popisu obsahu. */
    val schema: Int = 0,
    /** Nejnižší [BackupContent.SCHEMA], se kterou jde archiv správně obnovit. */
    val minReaderSchema: Int = 0,
    val createdAtMs: Long = 0,
    val appVersion: String? = null,
    val owner: Owner? = null,
    /** [ContentMigration.flag] oprav, které zdrojová databáze měla při záloze hotové. */
    val dataMigrations: List<String> = emptyList(),
    val counts: Map<String, Int> = emptyMap(),
) {
    /** Komu data patřila: podle toho obnova pozná vlastní tréninkový plán. Identitu samotnou záloha nenese. */
    @Serializable
    data class Owner(val selfId: String? = null, val ownPlanId: String? = null)
}

@Serializable
internal data class ObservationLine(
    val id: String, val provider: String, val accountId: String, val externalId: String? = null, val type: String,
    val startUtcMs: Long, val endUtcMs: Long? = null, val value: Double, val zoneId: String, val localDate: String? = null,
    val quality: String, val sourceVersion: Int, val deleted: Boolean = false, val origin: String? = null,
) {
    fun toRow() = ObservationRow(
        id, provider, accountId, externalId, type, startUtcMs, endUtcMs, value, zoneId, localDate, quality, sourceVersion, deleted, origin,
    )
}

internal fun ObservationRow.toLine() = ObservationLine(
    id, provider, accountId, externalId, type, startUtcMs, endUtcMs, value, zoneId, localDate, quality, sourceVersion, deleted, origin,
)

@Serializable
internal data class ExclusionLine(val observationId: String, val excludedAtMs: Long) {
    fun toRow() = ExcludedRow(observationId, excludedAtMs)
}

internal fun ExcludedRow.toLine() = ExclusionLine(observationId, excludedAtMs)

@Serializable
internal data class ActivityLine(
    val id: String, val startUtcMs: Long, val sport: String, val json: String, val title: String? = null,
    val distanceM: Double? = null, val movingTimeS: Double? = null, val ascentM: Double? = null,
    val avgHeartRate: Int? = null, val maxHeartRate: Int? = null, val caloriesKcal: Double? = null,
    val aerobicTe: Double? = null, val anaerobicTe: Double? = null, val trainingLoad: Double? = null,
    val avgPowerW: Double? = null, val avgCadence: Double? = null, val zoneId: String? = null, val durationS: Double? = null,
    val garminType: String? = null,
) {
    fun toRow() = ActivityRow(
        id, startUtcMs, sport, json, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal,
        aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType,
    )
}

internal fun ActivityRow.toLine() = ActivityLine(
    id, startUtcMs, sport, json, title, distanceM, movingTimeS, ascentM, avgHeartRate, maxHeartRate, caloriesKcal,
    aerobicTe, anaerobicTe, trainingLoad, avgPowerW, avgCadence, zoneId, durationS, garminType,
)

/** Trasa tak, jak je uložená (komprimovaný text `gz1:`), aby se v archivu nerozbalovala. */
@Serializable
internal data class TrackLine(val activityId: String, val json: String) {
    fun toRow() = TrackRow(activityId, json)
}

/** Úprava aktivity; u oříznuté nese i původní podobu, aby šel ořez vrátit i na novém telefonu. */
@Serializable
internal data class ActivityEditLine(
    val activityId: String, val json: String, val waiting: Boolean = false, val originalStartUtcMs: Long? = null,
    val originalJson: String? = null, val originalTrack: String? = null,
) {
    fun toRow() = ActivityEditRow(activityId, json, waiting, originalStartUtcMs, originalJson, originalTrack)
}

internal fun ActivityEditRow.toLine() = ActivityEditLine(activityId, json, waiting, originalStartUtcMs, originalJson, originalTrack)

@Serializable
internal data class PlanRevisionLine(val planId: String, val revision: Long, val json: String) {
    fun toRow() = PlanRevisionRow(planId, revision, json)
}

internal fun PlanRevisionRow.toLine() = PlanRevisionLine(planId, revision, json)

@Serializable
internal data class TemplateLine(val id: String, val name: String, val json: String) {
    fun toRow() = TemplateRow(id, name, json)
}

internal fun TemplateRow.toLine() = TemplateLine(id, name, json)

@Serializable
internal data class ExportLine(val exportId: String, val planId: String, val scheduledWorkoutId: String, val json: String) {
    fun toRow() = ExportRow(exportId, planId, scheduledWorkoutId, json)
}

internal fun ExportRow.toLine() = ExportLine(exportId, planId, scheduledWorkoutId, json)

@Serializable
internal data class SettingLine(val key: String, val value: String) {
    fun toRow() = SettingRow(key, value)
}

internal fun SettingRow.toLine() = SettingLine(key, value)

/** Řádek pozorování zálohy verze 1: bez `origin`. */
@Serializable
internal data class LegacyObservation(
    val id: String, val provider: String, val accountId: String, val externalId: String? = null, val type: String,
    val startUtcMs: Long, val endUtcMs: Long? = null, val value: Double, val zoneId: String, val localDate: String? = null,
    val quality: String, val sourceVersion: Int, val deleted: Boolean = false,
) {
    fun toLine() = ObservationLine(
        id, provider, accountId, externalId, type, startUtcMs, endUtcMs, value, zoneId, localDate, quality, sourceVersion, deleted, null,
    )
}

/** Co obnova udělala; počty jsou nově vložené řádky, [alreadyPresent] řádky, které v telefonu už byly. */
data class RestoreSummary(
    val archiveVersion: Int = 0,
    val observations: Int = 0,
    val exclusions: Int = 0,
    val activities: Int = 0,
    val tracks: Int = 0,
    val planRevisions: Int = 0,
    val templates: Int = 0,
    val exportRecords: Int = 0,
    val preferences: Int = 0,
    val alreadyPresent: Int = 0,
    /** Položky, které tato verze aplikace neumí přečíst (například typ měření z novější verze); obnova je vynechala. */
    val skipped: Int = 0,
    /** Vlastní tréninkový plán byl převeden na současnou identitu. */
    val planAdopted: Boolean = false,
    /** Review G-01: identita, kterou telefon ze zálohy převzal; platí od příštího spuštění aplikace. */
    val identityTakenOver: String? = null,
    /**
     * Místní měření, která obnova skryla, protože je záloha nese jako vyloučená („není moje“). Jediný případ, kdy
     * obnova změní řádek, který v telefonu už byl; jinak místní data nepřepisuje ani nemaže.
     */
    val hiddenLocally: Int = 0,
) {
    val restored: Int get() = observations + exclusions + activities + tracks + planRevisions + templates + exportRecords + preferences
}

/**
 * Šestý bezpečnostní audit, nález 15: co by obnova vybrané zálohy udělala, zjištěno bez jediného zápisu. Karta to
 * ukáže a obnovu spustí až po výslovném potvrzení.
 */
data class RestorePlan(
    val info: BackupInfo,
    /** Přesně to, co by teď vrátila obnova: kolik řádků přidá, kolik jich v telefonu už je a kolik místních skryje. */
    val changes: RestoreSummary,
    /**
     * Jen při převzetí identity: [TakeoverCheck.OK], nebo [TakeoverCheck.OLD_PHONE_NOT_CONFIRMED], když starý telefon
     * identitu nepředal a uživatel musí potvrdit, že ho už nemá. Jiný stav převzetí náhled vůbec nevydá.
     */
    val takeover: TakeoverCheck? = null,
)

/** Co je v archivu, zjištěné bez zápisu do databáze (heslo i celistvost jsou tím ověřené). */
data class BackupInfo(
    val archiveVersion: Int,
    val entries: Int,
    val createdAtMs: Long?,
    val appVersion: String?,
    val counts: Map<String, Int>,
    /** Review G-01: archiv nese i identitu (přesun na nový telefon). */
    val identity: IdentitySummary? = null,
)
