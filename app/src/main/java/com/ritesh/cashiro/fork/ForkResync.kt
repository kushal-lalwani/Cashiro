package com.ritesh.cashiro.fork

import android.util.Log
import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.fork.data.ForkDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Non-destructive Full Resync. Upstream's resync deleted every transaction and balance row, losing manual
 * entries, edits, deletions and manual accounts. This removes only what a rescan will faithfully re-create:
 *
 * - kept: manual rows (no SMS body), soft-deleted rows (they stop deleted SMS coming back), rows the user
 *   edited (updated_at later than created_at), rows with attachments, rows linked from Lend/Borrow, sample
 *   rows, and rows the fork protects (manual kinds / manual links);
 * - deleted: every other SMS-derived row, plus SMS/transaction balance rows no longer backed by a row.
 *
 * Fork rows are re-bound to the re-created transactions by hash after the scan (ForkIngest.onScanCompleted).
 */
@Singleton
class ForkResync @Inject constructor(
    private val cashiroDb: CashiroDatabase,
    private val forkDb: ForkDatabase,
) {
    suspend fun prepare(): Boolean {
        val protected = protectedHashes()
        val db = cashiroDb.openHelper.writableDatabase
        db.beginTransaction()
        try {
            db.execSQL("CREATE TEMP TABLE IF NOT EXISTS fork_protected (hash TEXT PRIMARY KEY)")
            db.execSQL("DELETE FROM fork_protected")
            protected.forEach { db.execSQL("INSERT OR IGNORE INTO fork_protected(hash) VALUES (?)", arrayOf(it)) }
            db.execSQL(DELETE_REPARSEABLE_TRANSACTIONS)
            db.execSQL(DELETE_ORPHAN_BALANCES)
            db.execSQL("DROP TABLE IF EXISTS fork_protected")
            db.setTransactionSuccessful()
            Log.d(TAG, "Non-destructive resync prepared (${protected.size} fork-protected rows)")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Non-destructive resync failed; nothing deleted", e)
            throw e
        } finally {
            db.endTransaction()
        }
    }

    private suspend fun protectedHashes(): Set<String> {
        val dao = forkDb.ledgerDao()
        return (dao.allMeta().filter { it.source == "MANUAL" }.map { it.txnHash } +
            dao.allLinks().filter { it.source == "MANUAL" }.flatMap { listOf(it.fromHash, it.toHash) }).toSet()
    }

    companion object {
        private const val TAG = "ForkResync"

        // Only SMS rows are re-created by a rescan: statement imports (fork sender STATEMENT-*, upstream PDF import
        // with no sender) are kept. ISO-8601 timestamps compare correctly as text. SMS rows are inserted with updated_at = SMS time
        // (< created_at); any user edit sets updated_at = now (> created_at).
        internal val DELETE_REPARSEABLE_TRANSACTIONS = """
            DELETE FROM transactions
            WHERE sms_body IS NOT NULL
              AND sms_sender IS NOT NULL
              AND sms_sender NOT LIKE 'STATEMENT-%'
              AND is_deleted = 0
              AND is_sample = 0
              AND updated_at <= created_at
              AND attachments = ''
              AND transaction_hash NOT IN (SELECT hash FROM fork_protected)
              AND id NOT IN (SELECT transaction_id FROM lend_borrow_transactions WHERE transaction_id IS NOT NULL)
        """.trimIndent()

        internal val DELETE_ORPHAN_BALANCES = """
            DELETE FROM account_balances
            WHERE (source_type IS NULL OR source_type IN ('TRANSACTION', 'SMS_BALANCE', 'DELETE_REVERSAL', 'UNDO_REVERSAL'))
              AND (transaction_id IS NULL OR transaction_id NOT IN (SELECT id FROM transactions))
              AND is_sample = 0
        """.trimIndent()
    }
}
