package com.ritesh.cashiro.fork.core

import com.ritesh.cashiro.fork.core.parsing.RuleLearner
import com.ritesh.cashiro.fork.core.parsing.SmsSender
import com.ritesh.cashiro.fork.core.parsing.TaughtRulesParser
import com.ritesh.cashiro.fork.core.parsing.UnreadSms
import com.ritesh.parser.core.TransactionType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal

class TaughtRulesTest {
    private val example = "Rs 250.00 paid to TEA STALL from Example Wallet XX1234 on 02-11-26. Bal Rs 100.50 (Ref 99887766)"

    private fun span(text: String, part: String): RuleLearner.Span {
        val i = text.indexOf(part); return RuleLearner.Span(i, i + part.length)
    }

    @Test
    fun `sender keys ignore operator prefix and suffix`() {
        assertEquals("EXWLLT", SmsSender.key("AX-EXWLLT-S"))
        assertEquals("EXWLLT", SmsSender.key("JD-EXWLLT"))
        assertEquals("EXWLLT", SmsSender.key("BZEXWLLT"))
    }

    @Test
    fun `a rule taught from one SMS reads the next one with different numbers and merchant`() {
        assertEquals(listOf("250.00", "100.50"), RuleLearner.amountSpans(example).map { example.substring(it.start, it.end) })
        assertEquals("1234", RuleLearner.accountSpans(example).single().let { example.substring(it.start, it.end) })
        val rule = RuleLearner.learn(
            1, "AX-EXWLLT-S", example, span(example, "250.00"), span(example, "TEA STALL"), span(example, "1234"),
            TransactionType.EXPENSE, TxnKind.EXPENSE, "Example Wallet",
        )
        val parser = TaughtRulesParser().apply { rules = listOf(rule) }
        val next = "Rs 1,200.00 paid to CITY BOOK SHOP from Example Wallet XX1234 on 15-11-26. Bal Rs 50.00 (Ref 11223344)"
        assertTrue(parser.canHandle("JD-EXWLLT"))
        val p = parser.parse(next, "JD-EXWLLT", 0L)!!
        assertEquals(0, BigDecimal("1200.00").compareTo(p.amount))
        assertEquals("CITY BOOK SHOP", p.merchant)
        assertEquals("1234", p.accountLast4)
        assertEquals(KindHint(TxnKind.EXPENSE).encode(), p.kindHint)
        assertNull(parser.parse("Rs 50 cashback credited to Example Wallet XX1234", "JD-EXWLLT", 0L))
        assertNull(parser.parse(next, "AX-OTHERS-S", 0L))
    }

    @Test
    fun `special characters in the example are matched literally`() {
        val body = "INR 99.00 debited (UPI) via app? Ref# 123 [ok]"
        val rule = RuleLearner.learn(2, "VM-EXBANK", body, span(body, "99.00"), null, null, TransactionType.EXPENSE, TxnKind.EXPENSE, "Ex Bank")
        val p = TaughtRulesParser().apply { rules = listOf(rule) }.parse("INR 1,099.00 debited (UPI) via app? Ref# 456 [ok]", "VM-EXBANK", 0L)
        assertEquals(0, BigDecimal("1099.00").compareTo(p!!.amount))
    }

    @Test
    fun `couldn't-read filter keeps money messages and drops noise`() {
        assertTrue(UnreadSms.looksFinancial(example))
        assertFalse(UnreadSms.looksFinancial("123456 is your OTP for a transaction of Rs 500 at EXAMPLE"))
        assertFalse(UnreadSms.looksFinancial("Example Store has requested money from you. Rs 200 will be debited on approval"))
        assertFalse(UnreadSms.looksFinancial("Get cashback up to Rs 500 on your next recharge! Apply now"))
        assertFalse(UnreadSms.looksFinancial("Hi, are we meeting today?"))
        assertFalse(UnreadSms.looksFinancial("Welcome! Your current txn limit of INR 50,000 will be upgraded to INR 2 lakhs after 24 hrs"))
    }
}
