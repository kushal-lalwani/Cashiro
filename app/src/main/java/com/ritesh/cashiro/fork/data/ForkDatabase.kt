package com.ritesh.cashiro.fork.data

import androidx.room.Database
import androidx.room.RoomDatabase
import androidx.room.TypeConverter
import androidx.room.TypeConverters
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

/**
 * Fork-owned database (file `fork_ledger.db`). Independent version line: bump [VERSION] and add a
 * Migration in [ForkMigrations] for every schema change; schemas are exported to app/schemas.
 */
@Database(
    entities = [
        TxnMetaEntity::class,
        TxnLinkEntity::class,
        NeverMatchEntity::class,
        AccountProfileEntity::class,
        ReconciliationLogEntity::class,
        IpoApplicationEntity::class,
        SipPlanEntity::class,
        MerchantAliasEntity::class,
        ReviewItemEntity::class,
        ForkSettingEntity::class,
        StatementRecordEntity::class,
    ],
    version = ForkDatabase.VERSION,
    exportSchema = true,
)
@TypeConverters(ForkConverters::class)
abstract class ForkDatabase : RoomDatabase() {
    abstract fun ledgerDao(): ForkLedgerDao
    abstract fun accountDao(): ForkAccountDao
    abstract fun trackerDao(): ForkTrackerDao
    abstract fun reviewDao(): ForkReviewDao
    abstract fun statementDao(): ForkStatementDao

    companion object {
        const val VERSION = 2
        const val NAME = "fork_ledger.db"
    }
}

/** Migrations for [ForkDatabase]; append one per version bump and cover it in ForkMigrationTest. */
object ForkMigrations {
    val MIGRATION_1_2 = object : androidx.room.migration.Migration(1, 2) {
        override fun migrate(db: androidx.sqlite.db.SupportSQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS `statement_record` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `account_key` TEXT NOT NULL, `source` TEXT NOT NULL, `kind` TEXT NOT NULL, `file_name` TEXT, `period_from` TEXT, `period_to` TEXT, `statement_date` TEXT, `due_date` TEXT, `total_due` TEXT, `min_due` TEXT, `credit_limit` TEXT, `opening_balance` TEXT, `closing_balance` TEXT, `line_count` INTEGER NOT NULL, `imported_count` INTEGER NOT NULL, `duplicate_count` INTEGER NOT NULL, `imported_at` TEXT NOT NULL)")
            db.execSQL("CREATE INDEX IF NOT EXISTS `index_statement_record_account_key` ON `statement_record` (`account_key`)")
        }
    }

    val ALL = arrayOf<androidx.room.migration.Migration>(MIGRATION_1_2)
}

class ForkConverters {
    @TypeConverter fun fromBigDecimal(v: BigDecimal?): String? = v?.toPlainString()
    @TypeConverter fun toBigDecimal(v: String?): BigDecimal? = v?.let(::BigDecimal)
    @TypeConverter fun fromDateTime(v: LocalDateTime?): String? = v?.toString()
    @TypeConverter fun toDateTime(v: String?): LocalDateTime? = v?.let(LocalDateTime::parse)
    @TypeConverter fun fromDate(v: LocalDate?): String? = v?.toString()
    @TypeConverter fun toDate(v: String?): LocalDate? = v?.let(LocalDate::parse)
}
