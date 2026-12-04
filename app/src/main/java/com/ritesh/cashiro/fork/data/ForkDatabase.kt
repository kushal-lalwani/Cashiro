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

    companion object {
        const val VERSION = 1
        const val NAME = "fork_ledger.db"
    }
}

/** Migrations for [ForkDatabase]; append one per version bump and cover it in ForkMigrationTest. */
object ForkMigrations {
    val ALL = arrayOf<androidx.room.migration.Migration>()
}

class ForkConverters {
    @TypeConverter fun fromBigDecimal(v: BigDecimal?): String? = v?.toPlainString()
    @TypeConverter fun toBigDecimal(v: String?): BigDecimal? = v?.let(::BigDecimal)
    @TypeConverter fun fromDateTime(v: LocalDateTime?): String? = v?.toString()
    @TypeConverter fun toDateTime(v: String?): LocalDateTime? = v?.let(LocalDateTime::parse)
    @TypeConverter fun fromDate(v: LocalDate?): String? = v?.toString()
    @TypeConverter fun toDate(v: String?): LocalDate? = v?.let(LocalDate::parse)
}
