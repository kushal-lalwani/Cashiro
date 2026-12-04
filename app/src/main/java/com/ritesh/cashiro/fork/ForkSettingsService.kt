package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ForkSettingEntity
import com.ritesh.cashiro.fork.data.MerchantAliasEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/** Money-flow settings and merchant aliases (UPI ID → readable name + category). */
@Singleton
class ForkSettingsService @Inject constructor(
    private val forkDb: ForkDatabase,
    private val cashiroDb: CashiroDatabase,
) {
    fun observeSettings() = forkDb.reviewDao().observeSettings()
    fun observeAliases() = forkDb.trackerDao().observeAliases()

    suspend fun put(key: String, value: String) = forkDb.reviewDao().putSetting(ForkSettingEntity(key, value))

    /**
     * Saves an alias and applies it to every existing row whose merchant equals [matchKey] or whose SMS mentions it
     * (UPI IDs are often dropped from the merchant field). Updated rows count as user-edited, so a Full Resync
     * keeps them. Returns the number of rows updated.
     */
    suspend fun saveAlias(matchKey: String, displayName: String, category: String?): Int = withContext(Dispatchers.IO) {
        val key = matchKey.trim()
        forkDb.trackerDao().upsertAlias(MerchantAliasEntity(key.lowercase(), displayName.trim(), category?.trim()?.ifBlank { null }))
        val db = cashiroDb.openHelper.writableDatabase
        val now = LocalDateTime.now().toString()
        val args = arrayOf<Any?>(displayName.trim(), category?.trim()?.ifBlank { null }, now, key.lowercase(), "%${key.lowercase()}%")
        db.execSQL(
            """
            UPDATE transactions SET merchant_name = ?, category = COALESCE(?, category), updated_at = ?
            WHERE is_deleted = 0 AND (LOWER(merchant_name) = ? OR LOWER(sms_body) LIKE ?)
            """.trimIndent(), args,
        )
        db.query("SELECT changes()").use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }

    suspend fun deleteAlias(key: String) = forkDb.trackerDao().deleteAlias(key)

    /** Applies stored aliases to a freshly inserted row (called from ForkIngest). */
    suspend fun applyAliasesTo(row: TransactionEntity) {
        val aliases = forkDb.trackerDao().allAliases()
        if (aliases.isEmpty()) return
        val merchant = row.merchantName.lowercase()
        val body = row.smsBody?.lowercase().orEmpty()
        val alias = aliases.firstOrNull { it.matchKey == merchant || (it.matchKey.length >= 4 && body.contains(it.matchKey)) } ?: return
        cashiroDb.openHelper.writableDatabase.execSQL(
            "UPDATE transactions SET merchant_name = ?, category = COALESCE(?, category) WHERE id = ?",
            arrayOf<Any?>(alias.displayName, alias.category, row.id),
        )
    }
}
