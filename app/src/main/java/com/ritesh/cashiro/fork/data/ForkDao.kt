package com.ritesh.cashiro.fork.data

import androidx.room.Dao
import androidx.room.Delete
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ForkLedgerDao {
    // --- meta ---
    @Query("SELECT * FROM txn_meta")
    fun observeMeta(): Flow<List<TxnMetaEntity>>

    @Query("SELECT * FROM txn_meta")
    suspend fun allMeta(): List<TxnMetaEntity>

    @Query("SELECT * FROM txn_meta WHERE txn_id = :txnId")
    suspend fun meta(txnId: Long): TxnMetaEntity?

    @Query("SELECT * FROM txn_meta WHERE txn_hash = :hash")
    suspend fun metaByHash(hash: String): TxnMetaEntity?

    @Upsert
    suspend fun upsertMeta(meta: TxnMetaEntity)

    @Query("DELETE FROM txn_meta WHERE txn_id = :txnId")
    suspend fun deleteMeta(txnId: Long)

    @Query("UPDATE txn_meta SET txn_id = :newId WHERE txn_hash = :hash")
    suspend fun rebindMeta(hash: String, newId: Long)

    // --- links ---
    @Query("SELECT * FROM txn_link")
    fun observeLinks(): Flow<List<TxnLinkEntity>>

    @Query("SELECT * FROM txn_link")
    suspend fun allLinks(): List<TxnLinkEntity>

    @Query("SELECT * FROM txn_link WHERE from_id = :id OR to_id = :id")
    suspend fun linksOf(id: Long): List<TxnLinkEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertLink(link: TxnLinkEntity): Long

    @Delete
    suspend fun deleteLink(link: TxnLinkEntity)

    @Query("UPDATE txn_link SET from_id = :newId WHERE from_hash = :hash")
    suspend fun rebindLinkFrom(hash: String, newId: Long)

    @Query("UPDATE txn_link SET to_id = :newId WHERE to_hash = :hash")
    suspend fun rebindLinkTo(hash: String, newId: Long)

    // --- never match ---
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertNeverMatch(entry: NeverMatchEntity)

    @Query("SELECT * FROM never_match")
    suspend fun allNeverMatch(): List<NeverMatchEntity>

    // --- orphans (ids no longer present upstream) ---
    @Query("DELETE FROM txn_meta WHERE txn_id NOT IN (:liveIds)")
    suspend fun deleteMetaNotIn(liveIds: List<Long>)

    @Query("DELETE FROM txn_link WHERE from_id NOT IN (:liveIds) OR to_id NOT IN (:liveIds)")
    suspend fun deleteLinksNotIn(liveIds: List<Long>)

    @Transaction
    suspend fun rebind(hash: String, newId: Long) {
        rebindMeta(hash, newId)
        rebindLinkFrom(hash, newId)
        rebindLinkTo(hash, newId)
    }
}

@Dao
interface ForkAccountDao {
    @Query("SELECT * FROM account_profile")
    fun observeProfiles(): Flow<List<AccountProfileEntity>>

    @Query("SELECT * FROM account_profile")
    suspend fun allProfiles(): List<AccountProfileEntity>

    @Query("SELECT * FROM account_profile WHERE account_key = :key")
    suspend fun profile(key: String): AccountProfileEntity?

    @Upsert
    suspend fun upsertProfile(profile: AccountProfileEntity)

    @Query("SELECT * FROM reconciliation_log WHERE account_key = :key ORDER BY as_of DESC, id DESC")
    fun observeReconciliations(key: String): Flow<List<ReconciliationLogEntity>>

    @Query("SELECT * FROM reconciliation_log")
    suspend fun allReconciliations(): List<ReconciliationLogEntity>

    @Insert
    suspend fun insertReconciliation(entry: ReconciliationLogEntity): Long
}

@Dao
interface ForkTrackerDao {
    @Query("SELECT * FROM ipo_application ORDER BY block_date DESC")
    fun observeIpos(): Flow<List<IpoApplicationEntity>>

    @Query("SELECT * FROM ipo_application")
    suspend fun allIpos(): List<IpoApplicationEntity>

    @Upsert
    suspend fun upsertIpo(ipo: IpoApplicationEntity): Long

    @Query("DELETE FROM ipo_application WHERE id = :id")
    suspend fun deleteIpo(id: Long)

    @Query("SELECT * FROM sip_plan ORDER BY name")
    fun observeSips(): Flow<List<SipPlanEntity>>

    @Query("SELECT * FROM sip_plan")
    suspend fun allSips(): List<SipPlanEntity>

    @Upsert
    suspend fun upsertSip(sip: SipPlanEntity): Long

    @Query("SELECT * FROM merchant_alias")
    fun observeAliases(): Flow<List<MerchantAliasEntity>>

    @Query("SELECT * FROM merchant_alias")
    suspend fun allAliases(): List<MerchantAliasEntity>

    @Upsert
    suspend fun upsertAlias(alias: MerchantAliasEntity)

    @Query("DELETE FROM merchant_alias WHERE match_key = :key")
    suspend fun deleteAlias(key: String)
}

@Dao
interface ForkReviewDao {
    @Query("SELECT * FROM review_item WHERE resolved = 0 ORDER BY created_at DESC")
    fun observeOpen(): Flow<List<ReviewItemEntity>>

    @Query("SELECT COUNT(*) FROM review_item WHERE resolved = 0")
    fun observeOpenCount(): Flow<Int>

    @Query("SELECT * FROM review_item")
    suspend fun all(): List<ReviewItemEntity>

    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insert(item: ReviewItemEntity): Long

    @Query("UPDATE review_item SET resolved = 1 WHERE id = :id")
    suspend fun resolve(id: Long)

    @Query("UPDATE review_item SET resolved = 1 WHERE dedupe_key = :key")
    suspend fun resolveByKey(key: String)

    @Query("SELECT * FROM fork_setting")
    fun observeSettings(): Flow<List<ForkSettingEntity>>

    @Query("SELECT * FROM fork_setting")
    suspend fun allSettings(): List<ForkSettingEntity>

    @Upsert
    suspend fun putSetting(setting: ForkSettingEntity)
}

@Dao
interface ForkStatementDao {
    @Insert
    suspend fun insert(record: StatementRecordEntity): Long

    @Query("SELECT * FROM statement_record ORDER BY imported_at DESC")
    fun observeAll(): Flow<List<StatementRecordEntity>>

    @Query("SELECT * FROM statement_record ORDER BY imported_at DESC")
    suspend fun all(): List<StatementRecordEntity>

    @Query("SELECT * FROM statement_record WHERE account_key = :key ORDER BY COALESCE(statement_date, period_to) DESC")
    suspend fun forAccount(key: String): List<StatementRecordEntity>

    @Query("DELETE FROM statement_record")
    suspend fun clear()

    @Insert
    suspend fun insertAll(records: List<StatementRecordEntity>)
}

@Dao
interface ForkSmsDao {
    @Insert(onConflict = OnConflictStrategy.IGNORE)
    suspend fun insertUnread(sms: UnreadSmsEntity): Long

    @Query("SELECT * FROM unread_sms WHERE status = 'NEW' ORDER BY received_at DESC")
    fun observeNew(): Flow<List<UnreadSmsEntity>>

    @Query("SELECT * FROM unread_sms WHERE status = 'NEW' ORDER BY received_at DESC")
    suspend fun allNew(): List<UnreadSmsEntity>

    @Query("SELECT COUNT(*) FROM unread_sms WHERE status = 'NEW'")
    fun observeNewCount(): Flow<Int>

    @Query("SELECT * FROM unread_sms WHERE id = :id")
    suspend fun unread(id: Long): UnreadSmsEntity?

    @Query("UPDATE unread_sms SET status = :status WHERE id IN (:ids)")
    suspend fun setStatus(ids: List<Long>, status: String)

    @Insert
    suspend fun insertRule(rule: SmsRuleEntity): Long

    @Query("SELECT * FROM sms_rule ORDER BY id")
    suspend fun rules(): List<SmsRuleEntity>

    @Query("SELECT * FROM sms_rule ORDER BY id DESC")
    fun observeRules(): Flow<List<SmsRuleEntity>>

    @Query("DELETE FROM sms_rule WHERE id = :id")
    suspend fun deleteRule(id: Long)
}
