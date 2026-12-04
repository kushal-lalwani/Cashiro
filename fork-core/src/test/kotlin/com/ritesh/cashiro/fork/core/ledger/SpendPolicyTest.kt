package com.ritesh.cashiro.fork.core.ledger

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

/** Spec acceptance tests, expressed at the totals level. */
class SpendPolicyTest {
    private val policy = SpendPolicy()
    private val t0 = LocalDateTime.of(2026, 11, 1, 10, 0)
    private var nextId = 1L

    private fun txn(
        amount: Int, type: String, bank: String = "Bank 1", last4: String = "1111",
        category: String = "Shopping", at: LocalDateTime = t0,
    ) = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = at,
        bankName = bank, accountLast4 = last4, merchant = "M", category = category, reference = null, isManual = false,
    )

    private fun meta(t: LedgerTxn, kind: TxnKind, tag: KindTag? = null) = TxnMeta(t.id, t.hash, kind, tag)
    private fun bd(v: Int) = BigDecimal(v)
    private fun assertMoney(expected: Int, actual: BigDecimal) = assertEquals(0, bd(expected).compareTo(actual), "expected $expected, got $actual")

    @Test
    fun `transfer between own accounts shows in neither spend nor income`() {
        val out = txn(5000, UpstreamType.EXPENSE)
        val inn = txn(5000, UpstreamType.INCOME, bank = "Bank 2", last4 = "2222")
        val state = SpendPolicy.State(
            listOf(meta(out, TxnKind.TRANSFER), meta(inn, TxnKind.TRANSFER)),
            listOf(TxnLink(out.id, inn.id, LinkType.TRANSFER, bd(5000), MatchSource.AUTO)),
        )
        val totals = policy.totals(listOf(out, inn), state)
        assertMoney(0, totals.spend)
        assertMoney(0, totals.income)
    }

    @Test
    fun `card swipe then bill paid via CRED - spend once and bucket zero`() {
        val swipe = txn(1000, UpstreamType.CREDIT, bank = "HDFC Card", last4 = "4321")
        val bankDebit = txn(1000, UpstreamType.EXPENSE)
        val cardCredit = txn(1000, UpstreamType.INCOME, bank = "HDFC Card", last4 = "4321")
        val state = SpendPolicy.State(
            listOf(meta(bankDebit, TxnKind.TRANSFER, KindTag.CARD_PAYMENT), meta(cardCredit, TxnKind.TRANSFER, KindTag.CARD_PAYMENT)),
            listOf(TxnLink(bankDebit.id, cardCredit.id, LinkType.CARD_PAYMENT, bd(1000), MatchSource.AUTO)),
        )
        val all = listOf(swipe, bankDebit, cardCredit)
        assertMoney(1000, policy.totals(all, state).spend)
        assertMoney(0, policy.cardOwed(all, state, setOf(swipe.accountKey)).getValue(swipe.accountKey))
    }

    @Test
    fun `bank-side card payment without card SMS still clears the bucket`() {
        val swipe = txn(1000, UpstreamType.CREDIT, bank = "HDFC Card", last4 = "4321")
        val partial = txn(400, UpstreamType.EXPENSE)
        val state = SpendPolicy.State(
            listOf(meta(partial, TxnKind.TRANSFER, KindTag.CARD_PAYMENT).copy(counterAccount = swipe.accountKey)),
            emptyList(),
        )
        val all = listOf(swipe, partial)
        assertMoney(1000, policy.totals(all, state).spend)
        assertMoney(600, policy.cardOwed(all, state, setOf(swipe.accountKey)).getValue(swipe.accountKey))
    }

    @Test
    fun `bank debit, CRED confirmation and card credit count as one payment`() {
        val swipe = txn(2000, UpstreamType.CREDIT, bank = "Axis Card", last4 = "9999")
        val bankDebit = txn(2000, UpstreamType.EXPENSE)
        val cred = txn(2000, UpstreamType.TRANSFER, bank = "CRED", last4 = "")
        val cardCredit = txn(2000, UpstreamType.INCOME, bank = "Axis Card", last4 = "9999")
        val state = SpendPolicy.State(
            listOf(
                meta(bankDebit, TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
                meta(cred, TxnKind.TRANSFER, KindTag.CARD_PAYMENT).copy(counterAccount = swipe.accountKey),
                meta(cardCredit, TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
            ),
            listOf(
                TxnLink(bankDebit.id, cred.id, LinkType.CARD_PAYMENT, bd(2000), MatchSource.AUTO),
                TxnLink(bankDebit.id, cardCredit.id, LinkType.CARD_PAYMENT, bd(2000), MatchSource.AUTO),
            ),
        )
        val all = listOf(swipe, bankDebit, cred, cardCredit)
        assertMoney(2000, policy.totals(all, state).spend)
        assertMoney(0, policy.cardOwed(all, state, setOf(swipe.accountKey)).getValue(swipe.accountKey))
    }

    @Test
    fun `failed UPI plus reversal nets to zero`() {
        val pay = txn(499, UpstreamType.EXPENSE)
        val back = txn(499, UpstreamType.INCOME)
        val state = SpendPolicy.State(
            listOf(meta(pay, TxnKind.EXPENSE), meta(back, TxnKind.REVERSAL)),
            listOf(TxnLink(pay.id, back.id, LinkType.REVERSAL, bd(499), MatchSource.AUTO)),
        )
        val totals = policy.totals(listOf(pay, back), state)
        assertMoney(0, totals.spend)
        assertMoney(0, totals.income)
    }

    @Test
    fun `partial refund 300 on 1000 order leaves 700 spend in the original category`() {
        val order = txn(1000, UpstreamType.EXPENSE, category = "Shopping")
        val refund = txn(300, UpstreamType.INCOME, category = "Refunds", at = t0.plusDays(10))
        val state = SpendPolicy.State(listOf(meta(refund, TxnKind.REFUND)),
            listOf(TxnLink(order.id, refund.id, LinkType.REFUND, bd(300), MatchSource.AUTO)))
        val all = listOf(order, refund)
        val totals = policy.totals(all, state)
        assertMoney(700, totals.spend)
        assertMoney(0, totals.income)
        val e = policy.effective(refund, state) { id -> all.first { it.id == id } }!!
        assertEquals("Shopping", e.category)
        assertEquals(refund.dateTime, e.dateTime) // default: month the refund arrives
    }

    @Test
    fun `IPO block leaves spend unchanged`() {
        val block = txn(15000, UpstreamType.EXPENSE)
        val unblock = txn(15000, UpstreamType.INCOME, at = t0.plusDays(6))
        val state = SpendPolicy.State(listOf(meta(block, TxnKind.BLOCK, KindTag.IPO), meta(unblock, TxnKind.UNBLOCK, KindTag.IPO)), emptyList())
        val totals = policy.totals(listOf(block, unblock), state)
        assertMoney(0, totals.spend)
        assertMoney(0, totals.income)
    }

    @Test
    fun `SIP debit is excluded from spend and counted as investment`() {
        val sip = txn(5000, UpstreamType.EXPENSE)
        val state = SpendPolicy.State(listOf(meta(sip, TxnKind.INVESTMENT, KindTag.SIP)), emptyList())
        val totals = policy.totals(listOf(sip), state)
        assertMoney(0, totals.spend)
        assertMoney(5000, totals.investment)
    }

    @Test
    fun `rows without fork state keep upstream behaviour`() {
        val a = txn(100, UpstreamType.EXPENSE)
        val b = txn(50, UpstreamType.INCOME)
        val c = txn(70, UpstreamType.LENT)
        val totals = policy.totals(listOf(a, b, c), SpendPolicy.State.EMPTY)
        assertMoney(170, totals.spend)
        assertMoney(50, totals.income)
        assertEquals(null, policy.effective(a, SpendPolicy.State.EMPTY) { null })
    }

    @Test
    fun `upi lite and wallet top-up settings`() {
        val lite = txn(500, UpstreamType.EXPENSE)
        val wallet = txn(800, UpstreamType.EXPENSE)
        val state = SpendPolicy.State(listOf(meta(lite, TxnKind.EXPENSE, KindTag.UPI_LITE_TOPUP), meta(wallet, TxnKind.TRANSFER, KindTag.WALLET_TOPUP)), emptyList())
        assertMoney(500, policy.totals(listOf(lite, wallet), state).spend)
        val flipped = SpendPolicy(SpendPolicy.Settings(upiLiteTopUpIsSpend = false, walletTopUpIsSpend = true))
        assertMoney(800, flipped.totals(listOf(lite, wallet), state).spend)
    }
}
