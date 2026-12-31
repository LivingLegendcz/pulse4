package app.pulse4.android.data

import app.pulse4.android.BuildConfig
import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import app.pulse4.android.security.KeyVault
import net.zetetic.database.sqlcipher.SupportOpenHelperFactory

@Database(
    entities = [
        ObservationRow::class, SourceRecordRow::class, ActivityRow::class, TrackRow::class, AreaStateRow::class,
        ContactRow::class, GrantRow::class, GroupRow::class, OutboxRow::class, ReceiptRow::class, ReceivedRow::class,
        SentRow::class, PlanRevisionRow::class, ProposalRow::class, ExportRow::class, TemplateRow::class, SettingRow::class, ExcludedRow::class,
        FamilyLinkRow::class, PendingRequestRow::class, GuardianConsentRow::class, ReceivedTombstoneRow::class, DeliveredKeyRow::class,
        ActivityEditRow::class,
    ],
    version = 8,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {
    abstract fun observations(): ObservationDao
    abstract fun sources(): SourceDao
    abstract fun activities(): ActivityDao
    abstract fun activityEdits(): ActivityEditDao
    abstract fun areaStates(): AreaStateDao
    abstract fun contacts(): ContactDao
    abstract fun grants(): GrantDao
    abstract fun outbox(): OutboxDao
    abstract fun inbox(): InboxDao
    abstract fun sharedDays(): SharedDayDao
    abstract fun plans(): PlanDao
    abstract fun settings(): SettingDao
    abstract fun exclusions(): ExclusionDao
    abstract fun familyLinks(): FamilyLinkDao
    abstract fun pendingRequests(): PendingRequestDao
    abstract fun guardianConsents(): GuardianConsentDao
    abstract fun deliveredKeys(): DeliveredKeyDao
    abstract fun backup(): BackupDao
    abstract fun sharePlan(): SharePlanDao
    abstract fun identity(): IdentityDao

    companion object {
        /**
         * Povolit dotazy na hlavním vlákně. Instrumentované testy (Pulse4TestRunner) to vypnou ještě před
         * `Application.onCreate`, takže každý dotaz na hlavním vlákně spadne a smoke test ho odhalí.
         * Smoke test všech hlavních záložek prošel bez dotazu na hlavním vlákně, proto je debug build
         * přísný (dotaz na hlavním vlákně spadne hned při vývoji). Release je zatím povoluje, aby
         * neotestovaná cesta nespadla uživateli; po ověření na telefonu jde výjimka odstranit úplně.
         */
        @Volatile
        var mainThreadQueriesAllowed: Boolean = !BuildConfig.DEBUG

        /**
         * Migrace jako seznam SQL příkazů: stejné příkazy běží přes SupportSQLite (SQLCipher v produkci) i přes
         * `SQLiteConnection` (driver v JVM testech), takže celý řetězec 1 → N lze otestovat bez emulátoru.
         */
        private fun sqlMigration(from: Int, to: Int, vararg statements: String) = object : androidx.room.migration.Migration(from, to) {
            override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                statements.forEach(db::execSQL)
            }

            override fun migrate(connection: androidx.sqlite.SQLiteConnection) {
                statements.forEach { sql -> connection.prepare(sql).use { it.step() } }
            }
        }

        val MIGRATION_1_2 = sqlMigration(
            1, 2,
            "ALTER TABLE activity ADD COLUMN title TEXT",
            "ALTER TABLE activity ADD COLUMN distanceM REAL",
            "ALTER TABLE activity ADD COLUMN movingTimeS REAL",
            "ALTER TABLE activity ADD COLUMN ascentM REAL",
            "ALTER TABLE activity ADD COLUMN avgHeartRate INTEGER",
            "ALTER TABLE activity ADD COLUMN maxHeartRate INTEGER",
            "ALTER TABLE activity ADD COLUMN caloriesKcal REAL",
            "ALTER TABLE activity ADD COLUMN aerobicTe REAL",
            "ALTER TABLE activity ADD COLUMN anaerobicTe REAL",
            "ALTER TABLE activity ADD COLUMN trainingLoad REAL",
            "ALTER TABLE activity ADD COLUMN avgPowerW REAL",
            "ALTER TABLE activity ADD COLUMN avgCadence REAL",
            "ALTER TABLE activity ADD COLUMN zoneId TEXT",
        )

        val MIGRATION_2_3 = sqlMigration(
            2, 3,
            "CREATE TABLE IF NOT EXISTS `family_link` (`id` TEXT NOT NULL, `parentId` TEXT NOT NULL, `childId` TEXT NOT NULL, `status` TEXT NOT NULL, `version` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`id`))",
            "CREATE TABLE IF NOT EXISTS `pending_request` (`id` TEXT NOT NULL, `kind` TEXT NOT NULL, `fromId` TEXT NOT NULL, `toId` TEXT NOT NULL, `status` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `json` TEXT NOT NULL, PRIMARY KEY(`id`))",
        )

        /** Verified guardian consent: one new table; nothing else changes (no existing row is touched). */
        val MIGRATION_3_4 = sqlMigration(
            3, 4,
            "CREATE TABLE IF NOT EXISTS `guardian_consent` (`requestId` TEXT NOT NULL, `role` TEXT NOT NULL, `peerId` TEXT NOT NULL, `subject` TEXT NOT NULL, `subjectId` TEXT NOT NULL, `linkId` TEXT, `permissionVersion` INTEGER NOT NULL, `status` TEXT NOT NULL, `createdAtMs` INTEGER NOT NULL, `expiresAtMs` INTEGER NOT NULL, `decidedAtMs` INTEGER, `requestJson` TEXT NOT NULL, `proposedGrantJson` TEXT, `decisionJson` TEXT, PRIMARY KEY(`requestId`))",
            "CREATE INDEX IF NOT EXISTS `index_guardian_consent_role_status` ON `guardian_consent` (`role`, `status`)",
            "CREATE INDEX IF NOT EXISTS `index_guardian_consent_subjectId` ON `guardian_consent` (`subjectId`)",
        )

        /**
         * v5: tabulka delivered_key místo JSON v nastavení; tombstony odebraných sdílených objektů (pozdní starší upsert už odvolaná data nevrátí) a indexy pro
         * nejčastější dotazy (pozorování podle účtu/času a typu/dne, poslední příjem od kontaktu). Data se nemění.
         */
        val MIGRATION_4_5 = sqlMigration(
            4, 5,
            "CREATE TABLE IF NOT EXISTS `received_tombstone` (`author` TEXT NOT NULL, `objectType` TEXT NOT NULL, `objectId` TEXT NOT NULL, `version` INTEGER NOT NULL, `removedAtMs` INTEGER NOT NULL, PRIMARY KEY(`author`, `objectType`, `objectId`))",
            "CREATE INDEX IF NOT EXISTS `index_receipt_author_appliedAtMs` ON `receipt` (`author`, `appliedAtMs`)",
            "CREATE INDEX IF NOT EXISTS `index_observation_provider_accountId_startUtcMs` ON `observation` (`provider`, `accountId`, `startUtcMs`)",
            "CREATE INDEX IF NOT EXISTS `index_observation_type_localDate` ON `observation` (`type`, `localDate`)",
            "CREATE TABLE IF NOT EXISTS `delivered_key` (`grantId` TEXT NOT NULL, `recipient` TEXT NOT NULL, `objectKey` TEXT NOT NULL, PRIMARY KEY(`grantId`, `recipient`, `objectKey`))",
        )

        /** v6: úpravy aktivit (název, typ, poznámka, hodnocení, ořez) a původní podoba oříznutých. Data se nemění. */
        val MIGRATION_5_6 = sqlMigration(
            5, 6,
            "CREATE TABLE IF NOT EXISTS `activity_edit` (`activityId` TEXT NOT NULL, `json` TEXT NOT NULL, `waiting` INTEGER NOT NULL, `originalStartUtcMs` INTEGER, `originalJson` TEXT, `originalTrack` TEXT, PRIMARY KEY(`activityId`))",
        )

        /** v7: délka aktivity ve vlastním sloupci; hodnoty doplní `backfillActivitySummaries` z uložených aktivit. */
        val MIGRATION_6_7 = sqlMigration(6, 7, "ALTER TABLE activity ADD COLUMN durationS REAL")

        /** v8: přesný druh aktivity ve vlastním sloupci. Vynulovaná délka řekne `backfillActivitySummaries`, ať souhrny i názvy doplní znovu. */
        val MIGRATION_7_8 = sqlMigration(7, 8, "ALTER TABLE activity ADD COLUMN garminType TEXT", "UPDATE activity SET durationS = NULL")

        val ALL_MIGRATIONS = arrayOf(MIGRATION_1_2, MIGRATION_2_3, MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6, MIGRATION_6_7, MIGRATION_7_8)

        /**
         * Settings key written by [FRESH_INSTALL_CALLBACK] when the database file is created from scratch. A database
         * upgraded from an earlier schema (MIGRATION_x_y) never goes through `onCreate`, so the marker is absent there.
         * `ServiceMigrations.migrateGuardianConsent` uses it to tell a fresh install (asked for the age) from an
         * upgraded one (becomes ADULT automatically). The row is inserted inside the creation transaction, so it is
         * atomic with the database itself and survives process death before the service migration runs.
         */
        const val KEY_FRESH_INSTALL = "install.fresh_v4"

        private const val FRESH_INSTALL_SQL =
            "INSERT OR REPLACE INTO `setting` (`key`, `value`) VALUES ('$KEY_FRESH_INSTALL', '1')"

        /**
         * Production uses the SupportSQLite (SQLCipher) open helper -> the `SupportSQLiteDatabase` overload; the
         * driver-based path (JVM tests) uses the `SQLiteConnection` overload. The insert is idempotent, so a double
         * invocation is harmless.
         */
        val FRESH_INSTALL_CALLBACK = object : RoomDatabase.Callback() {
            override fun onCreate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
                db.execSQL(FRESH_INSTALL_SQL)
            }

            override fun onCreate(connection: androidx.sqlite.SQLiteConnection) {
                connection.prepare(FRESH_INSTALL_SQL).use { it.step() }
            }
        }

        fun open(context: Context, vault: KeyVault): AppDatabase {
            System.loadLibrary("sqlcipher")
            // Heslo předáváme jako bajty. SupportOpenHelperFactory (sqlcipher-android 4.x) si pole drží po celou
            // dobu běhu procesu, protože ho potřebuje k opětovnému otevření; nenuluje ho. Klíč je tedy v paměti
            // procesu, dokud aplikace běží (přijaté zbytkové riziko; na disku je jen zapečetěný Keystore klíčem).
            val factory = SupportOpenHelperFactory(vault.databasePassphrase())
            val builder = Room.databaseBuilder(context, AppDatabase::class.java, "pulse4.db")
                .openHelperFactory(factory)
                .addMigrations(*ALL_MIGRATIONS)
                .addCallback(FRESH_INSTALL_CALLBACK)
            if (mainThreadQueriesAllowed) builder.allowMainThreadQueries()
            // Žádné destruktivní migrace: archiv uživatele se nikdy nemaže kvůli změně schématu.
            return builder.build()
        }
    }
}
