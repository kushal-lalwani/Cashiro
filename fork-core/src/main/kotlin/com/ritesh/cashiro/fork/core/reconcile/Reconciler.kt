package com.ritesh.cashiro.fork.core.reconcile

import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime

/**
 * Balance reconciliation for one account: the user's real balance (bank app / card statement) against the app's.
 */
class Reconciler(private val duplicateWindow: Duration = Duration.ofMinutes(5)) {

    data class Suspect(val txn: LedgerTxn, val reason: String)

    data class Result(
        val entered: BigDecimal,
        val computed: BigDecimal,
        val suspects: List<Suspect>,
    ) {
        /** Positive: the real balance is higher than the app thinks. */
        val difference: BigDecimal get() = entered - computed
        val balanced: Boolean get() = difference.signum() == 0
    }

    /**
     * Suspects that commonly explain a difference, for rows of this account between the last reconciliation and
     * [asOf]: possible duplicates (same amount, same direction within 5 minutes), unmatched transfer-like rows
     * (transfer kind with no partner) and manual entries with no SMS behind them.
     */
    fun reconcile(
        entered: BigDecimal,
        computed: BigDecimal,
        accountRows: List<LedgerTxn>,
        state: SpendPolicy.State,
        since: LocalDateTime?,
        asOf: LocalDateTime,
    ): Result {
        val window = accountRows.filter { (since == null || it.dateTime.isAfter(since)) && !it.dateTime.isAfter(asOf) }.sortedBy { it.dateTime }
        val suspects = mutableListOf<Suspect>()
        for ((i, t) in window.withIndex()) {
            val dup = window.drop(i + 1).firstOrNull { o ->
                o.amount.compareTo(t.amount) == 0 && o.direction == t.direction &&
                    Duration.between(t.dateTime, o.dateTime).abs() <= duplicateWindow
            }
            if (dup != null) suspects += Suspect(dup, "Possible duplicate of ${t.merchant} (same amount within 5 min)")
            val kind = state.metaById[t.id]?.kind
            if (kind == TxnKind.TRANSFER && state.linksOf(t.id).isEmpty() && state.metaById[t.id]?.counterAccount == null) {
                suspects += Suspect(t, "Transfer with no matching leg")
            }
            if (t.isManual) suspects += Suspect(t, "Manual entry (no SMS)")
        }
        return Result(entered, computed, suspects.distinctBy { it.txn.id to it.reason })
    }

    /** Direction of the ADJUSTMENT row that closes [difference] on a bank account (balance up = credit). */
    fun bankAdjustmentDirection(difference: BigDecimal): Direction = if (difference.signum() > 0) Direction.CREDIT else Direction.DEBIT

    /** For a card the figure is the amount owed: owing more than the app thinks needs a debit (charge). */
    fun cardAdjustmentDirection(difference: BigDecimal): Direction = if (difference.signum() > 0) Direction.DEBIT else Direction.CREDIT
}
