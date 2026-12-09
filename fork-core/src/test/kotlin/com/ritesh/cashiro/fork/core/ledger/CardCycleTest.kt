package com.ritesh.cashiro.fork.core.ledger

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

class CardCycleTest {
    private var nextId = 1L
    private val card = "Axis Bank|4321"

    private fun txn(amount: String, type: String, day: LocalDate, last4: String = "4321") = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = day.atTime(12, 0),
        bankName = "Axis Bank", accountLast4 = last4, merchant = "M", category = "C", reference = null, isManual = false,
    )

    private fun bd(s: String) = BigDecimal(s)
    private fun same(expected: String, actual: BigDecimal?) = assertEquals(0, bd(expected).compareTo(actual), "expected $expected, got $actual")

    private val stmt = CardStatementInfo(
        statementDate = LocalDate.of(2026, 11, 22), dueDate = LocalDate.of(2026, 12, 12),
        totalDue = bd("2159.00"), minDue = bd("110.00"), creditLimit = bd("200000.00"),
    )

    @Test
    fun `bill, payments since the statement, unbilled spends and refunds`() {
        val beforeStatement = txn("999", UpstreamType.CREDIT, LocalDate.of(2026, 11, 20))
        val spend = txn("500", UpstreamType.CREDIT, LocalDate.of(2026, 11, 25))
        val refund = txn("100", UpstreamType.INCOME, LocalDate.of(2026, 11, 26))
        val payment = txn("1000", UpstreamType.INCOME, LocalDate.of(2026, 12, 1))
        val state = SpendPolicy.State(
            listOf(TxnMeta(refund.id, refund.hash, TxnKind.REFUND), TxnMeta(payment.id, payment.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT)),
            emptyList(),
        )
        val v = CardCycle.view(card, listOf(stmt), listOf(beforeStatement, spend, refund, payment), state, setOf(card), today = LocalDate.of(2026, 12, 9))
        same("2159.00", v.billed)
        same("1000", v.paidSinceStatement)
        same("1159.00", v.remainingDue)
        same("400", v.unbilled)
        assertEquals(DueStatus.MIN_PAID, v.status)
        assertEquals(3L, v.daysToDue)
        assertTrue(CardCycle.shouldRemind(v))
        same("198441.00", v.availableEstimate)
        assertEquals(LocalDate.of(2026, 12, 22), v.nextStatementDate)
    }

    @Test
    fun `fully paid, overdue and no statement`() {
        val pay = txn("2159", UpstreamType.INCOME, LocalDate.of(2026, 12, 2))
        val state = SpendPolicy.State(listOf(TxnMeta(pay.id, pay.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT)), emptyList())
        val paid = CardCycle.view(card, listOf(stmt), listOf(pay), state, setOf(card), today = LocalDate.of(2026, 12, 9))
        assertEquals(DueStatus.PAID, paid.status)
        assertFalse(CardCycle.shouldRemind(paid))

        val overdue = CardCycle.view(card, listOf(stmt), emptyList(), SpendPolicy.State(emptyList(), emptyList()), setOf(card), today = LocalDate.of(2026, 12, 14))
        assertEquals(DueStatus.OVERDUE, overdue.status)

        val none = CardCycle.view(card, emptyList(), emptyList(), SpendPolicy.State(emptyList(), emptyList()), setOf(card), statementDay = 22, today = LocalDate.of(2026, 12, 9))
        assertEquals(DueStatus.NO_STATEMENT, none.status)
        assertEquals(LocalDate.of(2026, 11, 23), none.cycleStart)
        assertEquals(LocalDate.of(2026, 12, 22), none.nextStatementDate)
    }

    @Test
    fun `an old statement is not this cycle's bill - the cycle rolls forward on the same day`() {
        val old = stmt.copy(statementDate = LocalDate.of(2026, 6, 23), dueDate = LocalDate.of(2026, 7, 12), totalDue = bd("0"))
        val spendJuly = txn("700", UpstreamType.CREDIT, LocalDate.of(2026, 7, 10))
        val spendNow = txn("300", UpstreamType.CREDIT, LocalDate.of(2026, 11, 30))
        val v = CardCycle.view(card, listOf(old), listOf(spendJuly, spendNow), SpendPolicy.State(emptyList(), emptyList()), setOf(card), today = LocalDate.of(2026, 12, 9))
        assertEquals(DueStatus.NO_STATEMENT, v.status)
        assertEquals(LocalDate.of(2026, 11, 24), v.cycleStart)
        assertEquals(LocalDate.of(2026, 12, 23), v.nextStatementDate)
        same("300", v.unbilled)
        assertNull(v.billed)
    }

    @Test
    fun `issuer notices - statement generated, due reminder, limit change`() {
        val at = LocalDateTime.of(2026, 7, 22, 9, 0)
        val gen = CardNoticeParser.parse("Your statement for Axis Bank Credit Card no. XX4321 is generated. Due on: 12-08-26 Total amt: INR 5,000.00 Min amt due: INR 250.00 Pay at axis.bank.in/ccpaynow", at)
        assertNotNull(gen); gen!!
        assertTrue(gen.statementGenerated)
        assertEquals("4321", gen.last4)
        assertEquals(LocalDate.of(2026, 8, 12), gen.dueDate)
        same("5000.00", gen.totalDue)
        same("250.00", gen.minDue)

        val due = CardNoticeParser.parse("Payment of INR 119 for Axis Bank Credit Card no. XX4321 is due on 11-02-26 with minimum amount due of INR 100. Ignore if paid.", at)!!
        assertFalse(due.statementGenerated)
        assertEquals(LocalDate.of(2026, 2, 11), due.dueDate)
        same("119", due.totalDue)
        same("100", due.minDue)

        val limit = CardNoticeParser.parse("Credit limit across your Axis Bank Credit Card(s) has been increased to INR 225000 with immediate effect.", at)!!
        same("225000", limit.creditLimit)
        assertNull(limit.dueDate)

        assertNull(CardNoticeParser.parse("Spent INR 60 using Axis Bank Credit Card no. XX4321 at Example Store", at))
    }
}
