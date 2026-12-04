package com.ritesh.cashiro.fork.core

import com.ritesh.parser.core.bank.BankParser
import com.ritesh.parser.core.bank.BaseIndianBankParser
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

/**
 * Upstream investment detection (patched in parser-core): keywords match whole words only, and a bare
 * NACH/ACH/ECS auto-debit is not an investment unless another investment keyword is present.
 */
class UpstreamInvestmentFixTest {

    private class Probe : BankParser() {
        override fun getBankName() = "Probe"
        override fun canHandle(sender: String) = false
        fun investment(body: String) = isInvestmentTransaction(body.lowercase())
    }

    private class IndianProbe : BaseIndianBankParser() {
        override fun getBankName() = "IndianProbe"
        override fun canHandle(sender: String) = false
        fun investment(body: String) = isInvestmentTransaction(body.lowercase())
    }

    private val probes = listOf<(String) -> Boolean>(Probe()::investment, IndianProbe()::investment)

    @Test
    fun `substring of a keyword is not an investment`() = probes.forEach { investment ->
        // "expense" contains "nse", "reach"/"each" contain "ach", "sipped" contains "sip".
        assertFalse(investment("Rs 230 debited for office expense, reach each team. Sipped coffee."))
    }

    @Test
    fun `bare NACH loan EMI is not an investment`() = probes.forEach { investment ->
        assertFalse(investment("Rs 12,345 debited by NACH towards ACME FINANCE LTD"))
        assertFalse(investment("ACH debit of Rs 999 for insurance premium"))
    }

    @Test
    fun `NACH together with an investment keyword is an investment`() = probes.forEach { investment ->
        assertTrue(investment("Rs 5,000 debited by NACH towards BSE LTD SIP"))
        assertTrue(investment("Rs 5,000 debited towards mutual fund folio 1234"))
        assertTrue(investment("Rs 2,000 paid to Zerodha"))
    }
}
