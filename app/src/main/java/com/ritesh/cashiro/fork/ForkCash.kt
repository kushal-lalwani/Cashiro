package com.ritesh.cashiro.fork

import com.ritesh.cashiro.R
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.AccountBalanceEntity
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.data.repository.AccountBalanceRepository
import com.ritesh.cashiro.domain.usecase.AddTransactionUseCase
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import java.math.BigDecimal
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cash as an account: an ATM withdrawal moves money from the bank into the Cash wallet (a linked transfer, not
 * spending), a cash deposit moves it back, and cash spends you add against the Cash wallet are spending.
 * Uses upstream's own default wallet ("Cash" / "wallet"), so it shows up everywhere accounts do.
 */
@Singleton
class ForkCash @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val addTransaction: AddTransactionUseCase,
    private val balances: AccountBalanceRepository,
) {
    suspend fun enabled(): Boolean =
        forkDb.reviewDao().allSettings().firstOrNull { it.key == KEY_CASH_FROM_ATM }?.value?.toBooleanStrictOrNull() ?: true

    /** Books the cash side of an ATM withdrawal or cash deposit once (idempotent by link). */
    suspend fun onRow(row: TransactionEntity) {
        if (row.isDeleted || row.isSample || !enabled()) return
        val meta = forkDb.ledgerDao().meta(row.id) ?: return
        val toCash = meta.tag == KindTag.CASH_WITHDRAWAL.name
        val fromCash = meta.tag == KindTag.CASH_DEPOSIT.name
        if (meta.kind != TxnKind.TRANSFER.name || (!toCash && !fromCash)) return
        if (row.bankName == CASH_BANK) return
        if (forkDb.ledgerDao().linksOf(row.id).any { it.type == LinkType.TRANSFER.name }) return
        ensureWallet()
        val legId = addTransaction.execute(
            amount = row.amount,
            merchant = if (toCash) "Cash from ATM" else "Cash deposited",
            category = "Transfer",
            type = if (toCash) TransactionType.INCOME else TransactionType.EXPENSE,
            date = row.dateTime,
            notes = "Created by Cashiro K: other side of ${row.bankName ?: "bank"} ••${row.accountNumber.orEmpty()}",
            bankName = CASH_BANK,
            accountLast4 = CASH_LAST4,
            createSubscription = false,
        )
        val leg = transactionDao.getTransactionById(legId) ?: return
        forkDb.ledgerDao().upsertMeta(TxnMetaEntity(leg.id, leg.transactionHash, TxnKind.TRANSFER.name, meta.tag, source = "AUTO"))
        val (from, to) = if (toCash) row to leg else leg to row
        forkDb.ledgerDao().insertLink(
            TxnLinkEntity(fromId = from.id, toId = to.id, fromHash = from.transactionHash, toHash = to.transactionHash,
                type = LinkType.TRANSFER.name, amount = row.amount, source = "AUTO", reason = if (toCash) "ATM withdrawal" else "Cash deposit")
        )
    }

    suspend fun onBatch() {
        if (!enabled()) return
        val tagged = forkDb.ledgerDao().allMeta().filter { it.tag == KindTag.CASH_WITHDRAWAL.name || it.tag == KindTag.CASH_DEPOSIT.name }
        for (m in tagged) transactionDao.getTransactionById(m.txnId)?.let { onRow(it) }
    }

    private suspend fun ensureWallet() {
        if (balances.getLatestBalance(CASH_BANK, CASH_LAST4) != null) return
        balances.insertBalance(
            AccountBalanceEntity(
                bankName = CASH_BANK, accountLast4 = CASH_LAST4, balance = BigDecimal.ZERO, timestamp = LocalDateTime.of(2000, 1, 1, 0, 0),
                sourceType = "MANUAL", isWallet = true, iconResId = R.drawable.type_finance_dollar_banknote,
                iconName = "type_finance_dollar_banknote", color = "#4CAF50",
            )
        )
    }

    companion object {
        const val KEY_CASH_FROM_ATM = "cash_from_atm"
        /** Upstream's default wallet (ManageAccountsViewModel.initializeDefaultWallet). */
        const val CASH_BANK = "Cash"
        const val CASH_LAST4 = "wallet"
    }
}
