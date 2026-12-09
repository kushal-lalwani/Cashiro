package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.repository.AccountBalanceRepository
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.data.ForkDatabase
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Some alerts name no account ("Your A/c has been debited towards …", IPO registrar SMS). Without an account the
 * row never touches a balance, so a SIP debit or an IPO allotment would leave the savings balance too high.
 * This books such rows on the right account: the one an IPO was blocked on, or the bank's only savings account.
 */
@Singleton
class ForkAccountInference @Inject constructor(
    private val cashiroDb: CashiroDatabase,
    private val transactionDao: TransactionDao,
    private val balances: AccountBalanceRepository,
    private val forkDb: ForkDatabase,
) {
    /** Moves an account-less row onto [bank]/[last4] and records its balance effect. No-op if it already has one. */
    suspend fun adopt(row: TransactionEntity, bank: String, last4: String): TransactionEntity {
        val fresh = transactionDao.getTransactionById(row.id) ?: row
        if (!fresh.accountNumber.isNullOrBlank() || bank.isBlank() || last4.isBlank()) return fresh
        val moved = fresh.copy(bankName = bank, accountNumber = last4)
        transactionDao.updateTransaction(moved)
        balances.insertTransactionBalance(
            bankName = bank, accountLast4 = last4, amount = moved.amount, transactionType = moved.transactionType,
            explicitBalance = null, timestamp = moved.dateTime, transactionId = moved.id, creditLimit = null,
            isCreditCard = false, smsSource = "Cashiro K: account inferred", currency = moved.currency,
        )
        return moved
    }

    suspend fun adopt(row: TransactionEntity, accountKey: String): TransactionEntity {
        val (bank, last4) = accountKey.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        return adopt(row, bank, last4)
    }

    /**
     * An SMS row with a bank but no account: if that bank has exactly one non-card account, book it there.
     * IPO block/unblock rows are left to the IPO tracker (a release must land where the block was).
     */
    suspend fun inferAccount(row: TransactionEntity): TransactionEntity {
        if (!row.accountNumber.isNullOrBlank() || row.smsBody == null || row.bankName.isNullOrBlank()) return row
        val kind = forkDb.ledgerDao().meta(row.id)?.kind
        if (kind == TxnKind.BLOCK.name || kind == TxnKind.UNBLOCK.name) return row
        val only = savingsAccounts(row.bankName).singleOrNull() ?: return row
        return adopt(row, row.bankName, only)
    }

    /** Account-less SMS rows after an inbox scan (the bank's account may only be known once the scan is done). */
    suspend fun inferAll() {
        val rows = cashiroDb.openHelper.readableDatabase.query(
            "SELECT id FROM transactions WHERE (account_number IS NULL OR account_number = '') AND sms_body IS NOT NULL " +
                "AND bank_name IS NOT NULL AND bank_name != '' AND is_deleted = 0"
        ).use { c -> buildList { while (c.moveToNext()) add(c.getLong(0)) } }
        for (id in rows) transactionDao.getTransactionById(id)?.let { inferAccount(it) }
    }

    private fun savingsAccounts(bank: String): List<String> =
        cashiroDb.openHelper.readableDatabase.query(
            "SELECT DISTINCT account_last4 FROM account_balances WHERE bank_name = ? AND is_credit_card = 0 " +
                "AND account_last4 IS NOT NULL AND account_last4 != ''",
            arrayOf(bank),
        ).use { c -> buildList { while (c.moveToNext()) add(c.getString(0)) } }
}
