package com.ritesh.cashiro.fork

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.parsing.RuleLearner
import com.ritesh.cashiro.fork.debug.ForkDebugReceiver
import com.ritesh.parser.core.TransactionType
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.math.BigDecimal
import java.time.LocalDateTime

/** Teach-by-example, cash wallet and split paybacks through the real save path (synthetic SMS, made-up numbers). */
@RunWith(AndroidJUnit4::class)
class ForkNightFeaturesTest {
    private val deps by lazy {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        EntryPointAccessors.fromApplication(ctx.applicationContext, ForkDebugReceiver.Deps::class.java)
    }
    private val now = System.currentTimeMillis()

    private suspend fun rows() = deps.transactionDao().getTransactionsBetweenDatesList(LocalDateTime.now().minusDays(3), LocalDateTime.now().plusDays(1))

    @Test
    fun teachByExampleReadsTheWaitingSmsAndTheNextOne() = runBlocking {
        val body = "Rs 250.00 paid to TEA STALL from Example Wallet XX1234 on 02-11-26. Bal Rs 100.50 (Ref 99887766)"
        val result = deps.smsProcessor().processAndSaveTransaction("AX-EXWLLT-S", body, now - 60_000)
        assertTrue("no parser reads it yet", !result.success)
        deps.learning().onUnparsed("AX-EXWLLT-S", body, now - 60_000)
        val unread = deps.forkDb().smsDao().allNew().single { it.body == body }

        fun span(part: String) = body.indexOf(part).let { RuleLearner.Span(it, it + part.length) }
        val n = deps.learning().teach(unread.id, span("250.00"), span("TEA STALL"), span("1234"), TransactionType.EXPENSE, TxnKind.EXPENSE, "Example Wallet")
        assertEquals(1, n)
        assertNotNull(rows().singleOrNull { it.merchantName.contains("TEA STALL", true) && it.amount.compareTo(BigDecimal("250.00")) == 0 })

        val next = "Rs 1,200.00 paid to CITY BOOK SHOP from Example Wallet XX1234 on 15-11-26. Bal Rs 50.00 (Ref 11223344)"
        assertTrue(deps.smsProcessor().processAndSaveTransaction("JD-EXWLLT", next, now).success)
        assertNotNull(rows().singleOrNull { it.amount.compareTo(BigDecimal("1200.00")) == 0 && it.accountNumber == "1234" })
    }

    @Test
    fun atmWithdrawalMovesMoneyIntoTheCashWallet() = runBlocking {
        val atm = "Debit INR 700.00 A/c no. XXXX5678 09-12-2026 15:25:06 ATM-WDL/AXIS BANK L Bal INR 1000.00 SMS BLOCKCARD 0000 to +910000000000, if not you-Axis Bank"
        assertTrue(deps.smsProcessor().processAndSaveTransaction("AD-AXISBK-S", atm, now).success)
        val bankRow = rows().single { it.amount.compareTo(BigDecimal("700.00")) == 0 && it.bankName == "Axis Bank" }
        val cashRow = rows().single { it.amount.compareTo(BigDecimal("700.00")) == 0 && it.bankName == ForkCash.CASH_BANK }
        val links = deps.forkDb().ledgerDao().linksOf(bankRow.id)
        assertTrue(links.any { it.type == "TRANSFER" && it.toId == cashRow.id })
        assertEquals("TRANSFER", deps.forkDb().ledgerDao().meta(cashRow.id)?.kind)
    }

    @Test
    fun friendPayingBackLowersTheSharedExpense() = runBlocking {
        val dinner = "INR 1500.00 debited\nA/c no. XX5679\n09-12-26, 20:00:00\nUPI/P2M/XXXXXXXX0001/DINNER PLACE\nNot you? SMS BLOCKUPI Cust ID to XXXXXXXXXX Axis Bank"
        val back = "INR 500.00 credited\nA/c no. XX5679\n09-12-26, 21:00:00 IST\nUPI/P2A/XXXXXXXX0002/RAVI/BANK OF B - Axis Bank"
        assertTrue(deps.smsProcessor().processAndSaveTransaction("AX-AXISBK-S", dinner, now - 3_600_000).success)
        val expense = rows().single { it.amount.compareTo(BigDecimal("1500.00")) == 0 }
        deps.actions().markSplit(expense.id, BigDecimal("1000.00"))
        assertTrue(deps.smsProcessor().processAndSaveTransaction("AX-AXISBK-S", back, now).success)
        val credit = rows().single { it.amount.compareTo(BigDecimal("500.00")) == 0 }
        assertTrue("payback suggested", deps.forkDb().reviewDao().all().any { it.type == "SPLIT_PAYBACK" && it.txnId == credit.id })
        assertEquals(listOf(expense.id), deps.actions().paybackCandidates(credit.id).map { it.first.id })

        deps.actions().linkPayback(credit.id, expense.id)
        assertEquals("REFUND", deps.forkDb().ledgerDao().meta(credit.id)?.kind)
        assertTrue(deps.forkDb().ledgerDao().linksOf(expense.id).any { it.type == "REIMBURSEMENT" && it.amount.compareTo(BigDecimal("500.00")) == 0 })
    }
}
