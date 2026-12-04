package com.ritesh.cashiro.fork.core.trackers

import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.UpstreamType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth

class TrackersTest {
    private var nextId = 1L
    private val t0 = LocalDateTime.of(2026, 11, 2, 10, 0)

    private fun txn(amount: Int, type: String, at: LocalDateTime = t0, ref: String? = null, merchant: String = "M", body: String? = null) = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = at,
        bankName = "SBI", accountLast4 = "4567", merchant = merchant, category = "C", reference = ref, isManual = false, smsBody = body,
    )

    private val ipo = IpoTracker()

    private fun created(d: IpoTracker.Decision) = (d as IpoTracker.Decision.Create).ipo.copy(id = nextId++)

    @Test
    fun `block then unblock restores the application`() {
        val block = txn(15000, UpstreamType.EXPENSE)
        val app = created(ipo.onBlock(block, "ACME TECH", emptyList()))
        assertEquals(IpoStatus.BLOCKED, app.status)
        val unblock = txn(15000, UpstreamType.INCOME, at = t0.plusDays(6))
        val upd = ipo.onUnblock(unblock, listOf(app)) as IpoTracker.Decision.Update
        assertEquals(IpoStatus.UNBLOCKED, upd.ipo.status)
        assertEquals(0, BigDecimal(15000).compareTo(upd.ipo.released))
    }

    @Test
    fun `partial allotment books investment and releases the rest`() {
        val app = created(ipo.onBlock(txn(15000, UpstreamType.EXPENSE), "ACME", emptyList()))
        val debit = txn(14200, UpstreamType.INVESTMENT, at = t0.plusDays(5), body = "Rs 14200 debited for ACME IPO allotment")
        assertTrue(IpoTracker.looksLikeAllotment(debit.smsBody))
        val upd = ipo.onAllotmentDebit(debit, listOf(app)) as IpoTracker.Decision.Update
        assertEquals(IpoStatus.PARTIALLY_ALLOTTED, upd.ipo.status)
        assertEquals(0, BigDecimal(800).compareTo(upd.ipo.released))
        assertTrue(upd.needsSyntheticUnblock) // no release SMS seen: the full block must be released
    }

    @Test
    fun `same-day same-amount applications are disambiguated by mandate reference`() {
        val a = created(ipo.onBlock(txn(15000, UpstreamType.EXPENSE, ref = "MANDATE111"), "A", emptyList()))
        val b = created(ipo.onBlock(txn(15000, UpstreamType.EXPENSE, ref = "MANDATE222"), "B", listOf(a)))
        assertTrue(ipo.onUnblock(txn(15000, UpstreamType.INCOME, at = t0.plusDays(6)), listOf(a, b)) is IpoTracker.Decision.Ambiguous)
        val upd = ipo.onUnblock(txn(15000, UpstreamType.INCOME, at = t0.plusDays(6), ref = "MANDATE222"), listOf(a, b)) as IpoTracker.Decision.Update
        assertEquals("B", upd.ipo.name)
    }

    @Test
    fun `unnamed IPO and seven-day reminder`() {
        val app = created(ipo.onBlock(txn(15000, UpstreamType.EXPENSE), null, emptyList()))
        assertEquals("Unnamed IPO", app.displayName)
        assertTrue(ipo.overdue(listOf(app), t0.plusDays(6)).isEmpty())
        assertEquals(1, ipo.overdue(listOf(app), t0.plusDays(7)).size)
    }

    @Test
    fun `duplicate block SMS does not create a second application`() {
        val block = txn(15000, UpstreamType.EXPENSE)
        val app = created(ipo.onBlock(block, "A", emptyList()))
        assertEquals(IpoTracker.Decision.None, ipo.onBlock(block, "A", listOf(app)))
    }

    private val sip = SipTracker()

    @Test
    fun `SIP debits group into a plan and a missed month is flagged`() {
        val sep = txn(5000, UpstreamType.INVESTMENT, at = LocalDateTime.of(2026, 9, 5, 9, 0), merchant = "Acme Bluechip Fund")
        val oct = txn(5000, UpstreamType.INVESTMENT, at = LocalDateTime.of(2026, 10, 5, 9, 0), merchant = "Acme Bluechip Fund")
        val plan = sip.plans(listOf(sep, oct)).single()
        assertEquals(5, plan.debitDay)
        assertEquals(0, BigDecimal(10000).compareTo(plan.totalInvested))
        assertFalse(sip.status(plan, YearMonth.of(2026, 10), LocalDate.of(2026, 10, 20)).missed)
        assertFalse(sip.status(plan, YearMonth.of(2026, 11), LocalDate.of(2026, 11, 7)).missed) // within grace
        assertTrue(sip.status(plan, YearMonth.of(2026, 11), LocalDate.of(2026, 11, 9)).missed)
    }

    @Test
    fun `UMRN groups debits even when merchant text differs`() {
        val a = txn(2000, UpstreamType.INVESTMENT, merchant = "BSE LTD", body = "NACH debit UMRN HDFC0000000012345678 Rs 2000")
        val b = txn(2000, UpstreamType.INVESTMENT, at = t0.plusMonths(1), merchant = "ICCL", body = "NACH debit UMRN HDFC0000000012345678 Rs 2000")
        assertEquals(1, sip.plans(listOf(a, b)).size)
    }
}
