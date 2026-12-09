package com.ritesh.cashiro.fork.core.ledger

import com.ritesh.cashiro.fork.core.TxnKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

class SplitsTest {
    private var nextId = 1L
    private val t0 = LocalDateTime.of(2026, 11, 10, 20, 0)
    private fun txn(amount: Int, type: String, at: LocalDateTime = t0) = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = at,
        bankName = "Bank", accountLast4 = "1111", merchant = "M", category = "Food", reference = null, isManual = false,
    )
    private fun same(e: Int, a: BigDecimal) = assertEquals(0, BigDecimal(e).compareTo(a), "expected $e got $a")

    @Test
    fun `dinner split three ways - paybacks lower spend and are not income`() {
        val dinner = txn(1200, UpstreamType.EXPENSE)
        same(800, Splits.othersShare(dinner.amount, 3))
        val p1 = txn(400, UpstreamType.INCOME, t0.plusDays(1))
        val p2 = txn(400, UpstreamType.INCOME, t0.plusDays(2))
        val metas = listOf(
            TxnMeta(dinner.id, dinner.hash, TxnKind.EXPENSE, status = TxnStatus.SPLIT_PENDING, pendingAmount = BigDecimal(800)),
            TxnMeta(p1.id, p1.hash, TxnKind.REFUND, source = MatchSource.MANUAL),
        )
        val links = listOf(TxnLink(dinner.id, p1.id, LinkType.REIMBURSEMENT, BigDecimal(400), MatchSource.MANUAL))
        val state = SpendPolicy.State(metas, links)

        val open = Splits.open(dinner, state)!!
        same(400, open.remaining)
        assertEquals(listOf(dinner.id), Splits.candidates(p2, listOf(dinner, p1), state).map { it.expense.id })
        assertTrue(Splits.candidates(txn(500, UpstreamType.INCOME, t0.plusDays(3)), listOf(dinner), state).isEmpty())

        val totals = SpendPolicy().totals(listOf(dinner, p1), state)
        same(800, totals.spend)
        same(0, totals.income)
    }
}
