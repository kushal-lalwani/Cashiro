package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.domain.usecase.AddTransactionUseCase
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.reconcile.Reconciler
import com.ritesh.cashiro.fork.data.AccountProfileEntity
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ReconciliationLogEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import java.math.BigDecimal
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/** Per-account reconciliation: compare, explain, adjust, lock, and keep a history. */
@Singleton
class ForkReconcileService @Inject constructor(
    private val cashiroDb: CashiroDatabase,
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val accounts: ForkAccounts,
    private val ledger: ForkLedger,
    private val addTransaction: AddTransactionUseCase,
) {
    private val reconciler = Reconciler()

    /** The app's figure as of [asOf]: balance history for bank/wallet accounts, amount owed for credit cards. */
    suspend fun computed(account: ForkAccounts.Account, asOf: LocalDateTime): BigDecimal {
        if (account.role == "CREDIT_CARD") {
            val rows = transactionDao.getTransactionsBetweenDatesList(LocalDateTime.of(2000, 1, 1, 0, 0), asOf)
                .filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
            val snap = ledger.snapshot.value
            return snap.policy.cardOwed(rows, snap.state, setOf(account.key))[account.key] ?: BigDecimal.ZERO
        }
        val sql = "SELECT balance FROM account_balances WHERE bank_name = ? AND account_last4 = ? AND timestamp <= ? ORDER BY timestamp DESC, id DESC LIMIT 1"
        return cashiroDb.openHelper.readableDatabase.query(sql, arrayOf(account.bankName, account.last4, asOf.toString())).use { c ->
            if (c.moveToFirst()) c.getString(0).toBigDecimalOrNull() ?: BigDecimal.ZERO else BigDecimal.ZERO
        }
    }

    suspend fun check(account: ForkAccounts.Account, entered: BigDecimal, asOf: LocalDateTime): Reconciler.Result {
        val since = account.profile?.reconciledUntil
        val rows = transactionDao.getTransactionsBetweenDatesList(since ?: asOf.minusMonths(3), asOf)
            .filter { !it.isDeleted && !it.isSample && it.bankName == account.bankName && it.accountNumber == account.last4 }
            .map { it.toLedger() }
        return reconciler.reconcile(entered, computed(account, asOf), rows, ledger.snapshot.value.state, since, asOf)
    }

    /** Books an ADJUSTMENT row for the remaining difference (not counted as spend or income). */
    suspend fun adjust(account: ForkAccounts.Account, result: Reconciler.Result, asOf: LocalDateTime): Long? {
        val diff = result.difference
        if (diff.signum() == 0) return null
        val direction = if (account.role == "CREDIT_CARD") reconciler.cardAdjustmentDirection(diff) else reconciler.bankAdjustmentDirection(diff)
        val id = addTransaction.execute(
            amount = diff.abs(),
            merchant = "Reconciliation adjustment",
            category = "Adjustment",
            type = if (direction == Direction.CREDIT) TransactionType.INCOME else TransactionType.EXPENSE,
            date = asOf,
            notes = "Difference between entered and app balance on ${asOf.toLocalDate()}",
            bankName = account.bankName,
            accountLast4 = account.last4,
            createSubscription = false,
        )
        val hash = transactionDao.getTransactionById(id)?.transactionHash ?: return id
        forkDb.ledgerDao().upsertMeta(TxnMetaEntity(id, hash, TxnKind.ADJUSTMENT.name, source = "MANUAL"))
        forkDb.accountDao().insertReconciliation(
            ReconciliationLogEntity(accountKey = account.key, asOf = asOf, enteredBalance = result.entered,
                computedBalance = result.computed, difference = diff, adjustmentAmount = diff, adjustmentTxnId = id)
        )
        return id
    }

    /** Records a balanced reconciliation and locks transactions up to [asOf]. */
    suspend fun lock(account: ForkAccounts.Account, result: Reconciler.Result, asOf: LocalDateTime) {
        forkDb.accountDao().insertReconciliation(
            ReconciliationLogEntity(accountKey = account.key, asOf = asOf, enteredBalance = result.entered,
                computedBalance = result.computed, difference = result.difference, locked = true)
        )
        val profile = account.profile ?: AccountProfileEntity(account.key, account.role)
        forkDb.accountDao().upsertProfile(profile.copy(reconciledUntil = asOf))
    }

    suspend fun unlock(account: ForkAccounts.Account) {
        account.profile?.let { forkDb.accountDao().upsertProfile(it.copy(reconciledUntil = null)) }
    }

    fun history(accountKey: String) = forkDb.accountDao().observeReconciliations(accountKey)
}
