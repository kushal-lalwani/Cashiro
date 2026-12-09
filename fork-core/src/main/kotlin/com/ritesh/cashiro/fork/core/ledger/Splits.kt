package com.ritesh.cashiro.fork.core.ledger

import java.math.BigDecimal
import java.time.Duration

/**
 * Shared expenses: you paid, friends owe you part of it. A payback credit is linked to the expense with a
 * [LinkType.REIMBURSEMENT] link and counted as a refund of it (not income), so your spend is only your share.
 */
object Splits {
    data class OpenSplit(val expense: LedgerTxn, val owed: BigDecimal, val received: BigDecimal) {
        val remaining: BigDecimal get() = (owed - received).max(BigDecimal.ZERO)
    }

    /** What friends still owe on [expense], or null when it is not a shared expense. */
    fun open(expense: LedgerTxn, state: SpendPolicy.State): OpenSplit? {
        val meta = state.metaById[expense.id] ?: return null
        if (meta.status != TxnStatus.SPLIT_PENDING) return null
        val owed = meta.pendingAmount ?: return null
        val received = state.linksOf(expense.id).filter { it.type == LinkType.REIMBURSEMENT && it.fromId == expense.id }
            .fold(BigDecimal.ZERO) { a, l -> a + l.amount }
        return OpenSplit(expense, owed, received)
    }

    /**
     * Shared expenses a credit could be paying back: before it, within [window], with at least the credit's amount
     * still owed. Newest first. Never linked automatically: a friend can send money for other reasons.
     */
    fun candidates(credit: LedgerTxn, expenses: List<LedgerTxn>, state: SpendPolicy.State, window: Duration = Duration.ofDays(60)): List<OpenSplit> =
        expenses.asSequence()
            .filter { it.id != credit.id && !it.dateTime.isAfter(credit.dateTime) && Duration.between(it.dateTime, credit.dateTime) <= window }
            .mapNotNull { open(it, state) }
            .filter { it.remaining >= credit.amount }
            .sortedByDescending { it.expense.dateTime }
            .toList()

    /** Others' share when [people] split [amount] equally (you are one of them). */
    fun othersShare(amount: BigDecimal, people: Int): BigDecimal {
        require(people >= 2)
        val mine = amount.divide(BigDecimal(people), 2, java.math.RoundingMode.HALF_UP)
        return amount - mine
    }
}
