package com.ritesh.cashiro.fork.core.reconcile

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.ledger.UpstreamType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

class ReconcilerTest {
    private val r = Reconciler()
    private val t0 = LocalDateTime.of(2026, 11, 10, 12, 0)
    private var nextId = 1L
    private fun txn(amount: Int, type: String = UpstreamType.EXPENSE, minutes: Long = 0, manual: Boolean = false) = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = t0.plusMinutes(minutes),
        bankName = "Bank", accountLast4 = "1111", merchant = "M$nextId", category = "C", reference = null, isManual = manual,
        smsBody = if (manual) null else "sms",
    )

    @Test
    fun `correct balance reconciles with zero difference`() {
        val res = r.reconcile(BigDecimal(1000), BigDecimal(1000), listOf(txn(100)), SpendPolicy.State.EMPTY, null, t0.plusDays(1))
        assertTrue(res.balanced)
    }

    @Test
    fun `difference lists duplicates, unmatched transfers and manual rows`() {
        val a = txn(250)
        val dup = txn(250, minutes = 2)
        val lonely = txn(5000, minutes = 60)
        val manual = txn(80, minutes = 120, manual = true)
        val state = SpendPolicy.State(listOf(TxnMeta(lonely.id, lonely.hash, TxnKind.TRANSFER)), emptyList())
        val res = r.reconcile(BigDecimal(1250), BigDecimal(1000), listOf(a, dup, lonely, manual), state, null, t0.plusDays(1))
        assertEquals(0, BigDecimal(250).compareTo(res.difference))
        val reasons = res.suspects.associate { it.txn.id to it.reason }
        assertTrue(reasons[dup.id]!!.startsWith("Possible duplicate"))
        assertEquals("Transfer with no matching leg", reasons[lonely.id])
        assertEquals("Manual entry (no SMS)", reasons[manual.id])
    }

    @Test
    fun `rows before the last reconciliation are not suspects`() {
        val old = txn(250, minutes = -600)
        val res = r.reconcile(BigDecimal(0), BigDecimal(1), listOf(old, txn(250, minutes = -598)), SpendPolicy.State.EMPTY, t0, t0.plusDays(1))
        assertTrue(res.suspects.isEmpty())
    }

    @Test
    fun `adjustment directions for bank and card`() {
        assertEquals(Direction.CREDIT, r.bankAdjustmentDirection(BigDecimal(10)))
        assertEquals(Direction.DEBIT, r.bankAdjustmentDirection(BigDecimal(-10)))
        assertEquals(Direction.DEBIT, r.cardAdjustmentDirection(BigDecimal(10)))
    }

    @Test
    fun `card adjustment closes the amount owed`() {
        val policy = SpendPolicy()
        val swipe = LedgerTxn(100, "s", BigDecimal(1000), UpstreamType.CREDIT, t0, "Card", "4321", "Shop", "C", null, false)
        val fee = LedgerTxn(101, "f", BigDecimal(59), UpstreamType.EXPENSE, t0, "Card", "4321", "Adjustment", "C", null, true)
        val state = SpendPolicy.State(listOf(TxnMeta(fee.id, fee.hash, TxnKind.ADJUSTMENT)), emptyList())
        val owed = policy.cardOwed(listOf(swipe, fee), state, setOf(swipe.accountKey)).getValue(swipe.accountKey)
        assertEquals(0, BigDecimal(1059).compareTo(owed))
        @Suppress("UNUSED_VARIABLE") val unused = KindTag.CARD_CHARGES
    }
}
