package com.ritesh.cashiro.fork

import android.util.Log
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import com.ritesh.parser.core.ParsedTransaction
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Receives every inserted transaction (SMS receiver, inbox scan, manual add) and records the fork kind from the
 * pre-parser hint. Matching (transfers, refunds, reversals, card payments, IPO, SIP) plugs in via [matchers].
 * All work runs under one mutex: the SMS receiver and the inbox worker can insert concurrently.
 */
@Singleton
class ForkIngest @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val matchers: ForkMatchers,
    private val trackers: ForkTrackers,
    private val settings: ForkSettingsService,
    private val accounts: ForkAccountInference,
    private val cash: ForkCash,
    private val actions: ForkActions,
) {
    private val mutex = Mutex()

    suspend fun onInserted(rowId: Long, entity: TransactionEntity, parsed: ParsedTransaction?) = mutex.withLock {
        try {
            if (dropNotificationDuplicate(entity.copy(id = rowId))) return@withLock
            settings.applyAliasesTo(entity.copy(id = rowId))
            recordHint(entity.copy(id = rowId), parsed?.kindHint)
            val row = accounts.inferAccount(entity.copy(id = rowId))
            cash.onRow(row)
            matchers.attributeCardConfirmation(row)
            matchers.onInserted(row)
            if (row.smsBody == null || row.dateTime.isAfter(LocalDateTime.now().minusDays(2))) {
                trackers.onRow(row)
                suggestPayback(row)
            }
        } catch (e: Exception) {
            Log.e(TAG, "fork ingest failed for $rowId", e)
        }
    }

    suspend fun onScanCompleted() = mutex.withLock {
        try {
            rebindByHash()
            accounts.inferAll()
            cash.onBatch()
            matchers.onBatch()
            trackers.onBatch()
        } catch (e: Exception) {
            Log.e(TAG, "fork post-scan failed", e)
        }
    }

    /**
     * A payment-app notification and the bank SMS for the same payment: keep the SMS (it names the account).
     * Returns true when [row] itself was the duplicate and has been hidden.
     */
    private suspend fun dropNotificationDuplicate(row: TransactionEntity): Boolean {
        val window = java.time.Duration.ofMinutes(15)
        val dir = row.toLedger().direction
        val near = transactionDao.getTransactionsBetweenDatesList(row.dateTime.minus(window), row.dateTime.plus(window))
            .filter { it.id != row.id && !it.isDeleted && it.amount.compareTo(row.amount) == 0 && it.toLedger().direction == dir }
        val fromApp = com.ritesh.cashiro.fork.core.parsing.WalletApps.isNotification(row.smsSender)
        // Spends from the app's own wallet have no bank SMS: never a duplicate.
        fun walletFunded(t: TransactionEntity) = t.bankName?.endsWith(" wallet") == true
        return if (fromApp) {
            if (walletFunded(row) || near.none { !com.ritesh.cashiro.fork.core.parsing.WalletApps.isNotification(it.smsSender) }) false
            else { transactionDao.updateTransaction(row.copy(isDeleted = true)); true }
        } else {
            near.filter { com.ritesh.cashiro.fork.core.parsing.WalletApps.isNotification(it.smsSender) && !walletFunded(it) }
                .forEach { transactionDao.updateTransaction(it.copy(isDeleted = true)) }
            false
        }
    }

    /** A credit that could be a friend paying back a shared expense: ask, never link on our own. */
    private suspend fun suggestPayback(row: TransactionEntity) {
        if (row.toLedger().direction != com.ritesh.cashiro.fork.core.ledger.Direction.CREDIT) return
        val kind = forkDb.ledgerDao().meta(row.id)?.kind ?: com.ritesh.cashiro.fork.core.ledger.derivedKind(row.transactionType.name)?.name
        if (kind != com.ritesh.cashiro.fork.core.TxnKind.INCOME.name) return
        val (expense, _) = actions.paybackCandidates(row.id).firstOrNull() ?: return
        forkDb.reviewDao().insert(
            com.ritesh.cashiro.fork.data.ReviewItemEntity(
                type = "SPLIT_PAYBACK", txnId = row.id, txnHash = row.transactionHash,
                message = "${com.ritesh.cashiro.fork.ui.money(row.amount)} from ${row.merchantName}: paying you back for " +
                    "${expense.merchantName}? Open it and tap \"Someone paying me back\".",
                dedupeKey = "SPLIT_PAYBACK:${row.id}",
            )
        )
    }

    private suspend fun recordHint(row: TransactionEntity, rawHint: String?) {
        val hint = KindHint.decode(rawHint) ?: return
        val dao = forkDb.ledgerDao()
        val existing = dao.meta(row.id) ?: dao.metaByHash(row.transactionHash)
        if (existing?.source == "MANUAL") {
            // The user decided this row's kind; only re-bind it to the (possibly new) row id.
            if (existing.txnId != row.id) dao.rebind(row.transactionHash, row.id)
            return
        }
        dao.upsertMeta(
            TxnMetaEntity(
                txnId = row.id,
                txnHash = row.transactionHash,
                kind = hint.kind.name,
                tag = hint.tag?.name,
                source = "AUTO",
                updatedAt = LocalDateTime.now(),
            )
        )
    }

    /**
     * After a resync or restore, upstream rows can come back with new ids. Fork rows carry the transaction
     * hash, so re-point them; drop fork rows whose transaction no longer exists at all.
     */
    private suspend fun rebindByHash() {
        val dao = forkDb.ledgerDao()
        val hashes = (dao.allMeta().map { it.txnHash } +
            dao.allLinks().flatMap { listOf(it.fromHash, it.toHash) }).toSet()
        val live = mutableListOf<Long>()
        for (hash in hashes) {
            val txn = transactionDao.getTransactionByHash(hash) ?: continue
            dao.rebind(hash, txn.id)
            live += txn.id
        }
        if (hashes.isNotEmpty()) {
            dao.deleteMetaNotIn(live)
            dao.deleteLinksNotIn(live)
        }
    }

    companion object {
        private const val TAG = "ForkIngest"
    }
}
