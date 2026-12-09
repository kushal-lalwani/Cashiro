package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.ledger.UpstreamType
import com.ritesh.cashiro.fork.core.matching.MatchingEngine
import com.ritesh.parser.core.TransactionType
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Synthetic statements in the layouts of Axis (account + card), Paytm and GPay. No real data. */
class StatementImportTest {

    private fun res(name: String) = javaClass.getResource("/statements/$name")!!.readText()
    private fun hint(kind: TxnKind, tag: KindTag? = null) = KindHint(kind, tag).encode()

    @Test
    fun `axis account pdf text - balances decide debit or credit, wrapped narration, kinds`() {
        val s = StatementImporter.parse(StatementInput.Text(res("axis-account.txt")))
        assertEquals(StatementKind.BANK, s.kind)
        assertEquals("Axis Bank", s.bankName)
        assertEquals("4521", s.accountLast4)
        assertEquals(LocalDate.of(2026, 11, 1), s.periodFrom)
        assertEquals(LocalDate.of(2026, 11, 30), s.periodTo)
        assertEquals(BigDecimal("25000.00"), s.openingBalance)
        assertEquals(BigDecimal("92154.33"), s.closingBalance)
        assertEquals(7, s.lines.size, s.lines.joinToString("\n"))

        val (upi, rev, salary, cred, sip) = s.lines
        val atm = s.lines[5]; val p2a = s.lines[6]
        assertEquals(Direction.DEBIT, upi.direction); assertEquals("FRESH MART", upi.merchant); assertEquals("630512345678", upi.reference)
        assertEquals(Direction.CREDIT, salary.direction); assertEquals(BigDecimal("85000.00"), salary.amount)
        assertTrue(salary.description.contains("TECH PVT LTD"), "wrapped narration joined")
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), cred.kindHint)
        assertEquals(hint(TxnKind.INVESTMENT, KindTag.SIP), sip.kindHint)
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL), atm.kindHint)
        assertEquals(Direction.CREDIT, p2a.direction); assertNull(p2a.kindHint)
        assertEquals(hint(TxnKind.REVERSAL), rev.kindHint); assertEquals("FRESH MART", rev.merchant)
    }

    @Test
    fun `newest-first statement without opening balance is reversed and still gets directions`() {
        val text = """
            HDFC BANK  Statement of account  Account No : XXXXXXXX9001
            Date Narration Withdrawal Deposit Closing Balance
            03/11/26 UPI-ZOMATO-zomato@hdfc-630312345678 300.00 9,500.00
            02/11/26 UPI-TEST FRIEND-friend@okaxis-630212345678 800.00 9,800.00
            01/11/26 NEFT CR-ACME TECH 9,000.00 9,000.00
        """.trimIndent()
        val s = StatementImporter.parse(StatementInput.Text(text))
        assertEquals("HDFC Bank", s.bankName)
        assertEquals(listOf(1, 2, 3), s.lines.map { it.dateTime.dayOfMonth })
        assertEquals(listOf(Direction.CREDIT, Direction.CREDIT, Direction.DEBIT), s.lines.map { it.direction })
    }

    @Test
    fun `axis card pdf text - summary block, cashback column, wrapped row, payment and refund kinds`() {
        val s = StatementImporter.parse(StatementInput.Text(res("axis-card.txt")))
        assertEquals(StatementKind.CARD, s.kind)
        assertEquals("7788", s.accountLast4)
        assertEquals(BigDecimal("14845.67"), s.totalDue)
        assertEquals(BigDecimal("742.00"), s.minDue)
        assertEquals(LocalDate.of(2026, 12, 2), s.dueDate)
        assertEquals(LocalDate.of(2026, 11, 12), s.statementDate)
        assertEquals(LocalDate.of(2026, 10, 13), s.periodFrom)
        assertEquals(BigDecimal("150000.00"), s.creditLimit)
        assertEquals(6, s.lines.size, s.lines.joinToString("\n"))

        val swiggy = s.lines[0]
        assertEquals(BigDecimal("450.00"), swiggy.amount, "cashback column ignored")
        assertEquals(Direction.DEBIT, swiggy.direction)
        val refund = s.lines.single { it.description.startsWith("REFUND") }
        assertEquals(Direction.CREDIT, refund.direction); assertEquals(hint(TxnKind.REFUND), refund.kindHint)
        val payment = s.lines.single { it.description.contains("PAYMENT RECEIVED") }
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), payment.kindHint)
        assertEquals(BigDecimal("9850.00"), s.lines.single { it.description.contains("MYNTRA") }.amount)
        assertEquals(hint(TxnKind.EXPENSE, KindTag.CARD_CHARGES), s.lines.last().kindHint)
    }

    @Test
    fun `paytm pdf text - several banks, wallet, year from period, wallet top-up gets its credit leg`() {
        val s = StatementImporter.parse(StatementInput.Text(res("paytm.txt")))
        assertEquals("paytm", s.source)
        assertEquals(StatementKind.UPI_APP, s.kind)
        val chai = s.lines[0]
        assertEquals(LocalDateTime.of(2026, 11, 2, 20, 15), chai.dateTime)
        assertEquals("HDFC Bank" to "34", chai.bankName to chai.accountLast4)
        assertEquals("Chai Point", chai.merchant)
        assertEquals("630612340001", chai.reference)
        val friend = s.lines[1]
        assertEquals(Direction.CREDIT, friend.direction)
        assertEquals("State Bank of India" to "5678", friend.bankName to friend.accountLast4)
        val topUp = s.lines.filter { it.amount.compareTo(BigDecimal(1000)) == 0 }
        assertEquals(2, topUp.size, "bank debit + wallet credit leg")
        assertTrue(topUp.all { it.kindHint == hint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP) })
        assertEquals(setOf("HDFC Bank", UpiApp.WALLET), topUp.map { it.bankName }.toSet())
        val metro = s.lines.last()
        assertEquals(UpiApp.WALLET, metro.bankName); assertEquals(Direction.DEBIT, metro.direction); assertNull(metro.kindHint)
    }

    @Test
    fun `gpay pdf text - own account per row`() {
        val s = StatementImporter.parse(StatementInput.Text(res("gpay.txt")))
        assertEquals("gpay", s.source)
        assertEquals(2, s.lines.size)
        assertEquals("HDFC Bank" to "1234", s.lines[0].bankName to s.lines[0].accountLast4)
        assertEquals("Chai Point", s.lines[0].merchant)
        assertEquals(Direction.CREDIT, s.lines[1].direction)
        assertEquals("Axis Bank" to "4521", s.lines[1].bankName to s.lines[1].accountLast4)
        assertEquals(BigDecimal("2000.0"), s.lines[1].amount)
    }

    @Test
    fun `csv with separate debit and credit columns`() {
        val csv = """
            Axis Bank,,,,,
            Account No,XXXXXXXX4521,,,,
            Tran Date,CHQNO,PARTICULARS,DR,CR,BAL
            01-11-2026,,"UPI/P2M/630512345678/FRESH MART/UPI",450.00,,"24,550.00"
            02-11-2026,,NEFT/AXISN63051234/ACME TECH,,"85,000.00","1,09,550.00"
        """.trimIndent()
        val s = StatementImporter.parse(StatementInput.Table(TableReader.csv(csv)))
        assertEquals("Axis Bank", s.bankName); assertEquals("4521", s.accountLast4)
        assertEquals(listOf(Direction.DEBIT, Direction.CREDIT), s.lines.map { it.direction })
        assertEquals(BigDecimal("109550.00"), s.closingBalance)
    }

    @Test
    fun `xlsx paytm export with signed amounts and your-account column`() {
        val rows = listOf(
            listOf("Date", "Time", "Transaction Details", "Other Transaction Details (UPI ID or A/c No)", "Your Account", "Amount", "UPI Ref No."),
            listOf("02/11/2026", "20:15:00", "Paid to Chai Point", "chaipoint@ybl", "HDFC Bank - 34", "-120", "630612340001"),
            listOf("03/11/2026", "10:00:00", "Received from Test Friend", "friend@okaxis", "State Bank Of India - 5678", "+500", "630712340002"),
        )
        val s = StatementImporter.parse(StatementInput.Table(TableReader.xlsx(xlsx(rows))))
        assertEquals("paytm", s.source)
        assertEquals(listOf(Direction.DEBIT, Direction.CREDIT), s.lines.map { it.direction })
        assertEquals(LocalDateTime.of(2026, 11, 2, 20, 15), s.lines[0].dateTime)
        assertEquals("State Bank of India" to "5678", s.lines[1].bankName to s.lines[1].accountLast4)
    }

    @Test
    fun `html disguised as xls`() {
        val html = """<html><table><tr><td>Statement of account</td></tr>
            <tr><th>Txn Date</th><th>Description</th><th>Debit</th><th>Credit</th><th>Balance</th></tr>
            <tr><td>05 Nov 2026</td><td>ATM CASH WDL</td><td>2,000.00</td><td></td><td>8,000.00</td></tr></table></html>"""
        val bytes = html.toByteArray()
        assertEquals(TableReader.Format.HTML, TableReader.sniff(bytes, "stmt.xls"))
        val s = StatementImporter.parse(StatementInput.Table(TableReader.read(bytes, TableReader.Format.HTML)))
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL), s.lines.single().kindHint)
    }

    // --- matching against rows already in the app ---------------------------------------------------------------

    private var id = 100L
    private fun existing(amount: String, type: String, bank: String, last4: String, at: LocalDateTime, ref: String? = null, merchant: String = "UPI/630612340001") =
        LedgerTxn(id++, "h$id", BigDecimal(amount), type, at, bank, last4, merchant, "C", ref, isManual = false, smsBody = "sms")

    @Test
    fun `paytm lines dedupe against SMS rows of the same bank account (2-digit suffix) and reference`() {
        val s = StatementImporter.parse(StatementInput.Text(res("paytm.txt")))
        val sms = existing("120", UpstreamType.EXPENSE, "HDFC Bank", "1234", LocalDateTime.of(2026, 11, 2, 20, 16), ref = "630612340001")
        val other = existing("500", UpstreamType.INCOME, "Axis Bank", "4521", LocalDateTime.of(2026, 11, 3, 10, 0))
        val targets = mapOf(
            "HDFC Bank|34" to StatementImporter.Target("HDFC Bank", "1234"),
            "State Bank of India|5678" to StatementImporter.Target("State Bank of India", "5678"),
            "${UpiApp.WALLET}|0000" to StatementImporter.Target(UpiApp.WALLET, "0000"),
        )
        val plan = StatementImporter.plan(s, targets, listOf(sms, other))
        assertEquals(StatementImporter.Match.Duplicate(sms.id, true), plan[0].match)
        assertEquals(StatementImporter.Match.New, plan[1].match, "same amount but a different account")
        assertTrue(StatementImporter.looksRaw(sms.merchant))
        val sum = StatementImporter.summarize(plan)
        assertEquals(1, sum.duplicates); assertEquals(s.lines.size - 1, sum.new)
    }

    @Test
    fun `two identical rows on one day stay two, and one SMS row absorbs only one of them`() {
        val d = LocalDateTime.of(2026, 11, 5, 12, 0)
        val line = StatementLine(d, "UPI/P2M/TEA STALL", BigDecimal("20.00"), Direction.DEBIT)
        val s = Statement("bank-pdf", StatementKind.BANK, "Axis Bank", "4521", listOf(line, line))
        val sms = existing("20", UpstreamType.EXPENSE, "Axis Bank", "4521", d.minusHours(3))
        val plan = StatementImporter.plan(s, mapOf("Axis Bank|4521" to StatementImporter.Target("Axis Bank", "4521")), listOf(sms))
        assertEquals(listOf(StatementImporter.Match.Duplicate(sms.id, false), StatementImporter.Match.New), plan.map { it.match })
        val occ = StatementImporter.occurrences(s.lines)
        assertEquals(listOf(0, 1), occ.toList())
        val a = StatementImporter.toParsed(s, line, StatementImporter.Target("Axis Bank", "4521"), occ[0], ZoneOffset.UTC)
        val b = StatementImporter.toParsed(s, line, StatementImporter.Target("Axis Bank", "4521"), occ[1], ZoneOffset.UTC)
        assertTrue(a.generateTransactionId() != b.generateTransactionId())
    }

    @Test
    fun `card rows become card spends and credits on the card account`() {
        val s = StatementImporter.parse(StatementInput.Text(res("axis-card.txt")))
        val t = StatementImporter.Target("Axis Bank", "7788")
        val spend = StatementImporter.toParsed(s, s.lines[0], t, 0)
        assertEquals(TransactionType.CREDIT, spend.type); assertTrue(spend.isFromCard)
        val pay = StatementImporter.toParsed(s, s.lines.single { it.description.contains("PAYMENT RECEIVED") }, t, 0)
        assertEquals(TransactionType.INCOME, pay.type)
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), pay.kindHint)
    }

    /**
     * End to end in the pure layer: import the bank statement and the card statement, then run the matching engine
     * the way the app's batch pass does. The bank's CRED debit and the card's "payment received" become one card
     * payment, the card is owed exactly spends − refund − payment, and spend excludes the bill payment, ATM and SIP.
     */
    @Test
    fun `after import - card bill paid from bank is a transfer, card owed and spend are right`() {
        val bank = StatementImporter.parse(StatementInput.Text(res("axis-account.txt")))
        val card = StatementImporter.parse(StatementInput.Text(res("axis-card.txt")))
        val rows = mutableListOf<LedgerTxn>()
        val metas = mutableListOf<TxnMeta>()
        fun add(st: Statement, t: StatementImporter.Target) = st.lines.forEach { l ->
            val p = StatementImporter.toParsed(st, l, t, 0)
            val type = when (p.type) { TransactionType.CREDIT -> UpstreamType.CREDIT; TransactionType.INCOME -> UpstreamType.INCOME; else -> UpstreamType.EXPENSE }
            val row = LedgerTxn(id++, p.generateTransactionId(), p.amount, type, l.dateTime, t.bankName, t.last4, p.merchant ?: "", "C", p.reference, false, smsBody = p.smsBody)
            rows += row
            KindHint.decode(p.kindHint)?.let { metas += TxnMeta(row.id, row.hash, it.kind, it.tag) }
        }
        add(bank, StatementImporter.Target("Axis Bank", "4521"))
        add(card, StatementImporter.Target("Axis Bank", "7788"))

        val engine = MatchingEngine()
        val cards = setOf("Axis Bank|7788")
        val metaMap = metas.associateBy { it.txnId }.toMutableMap()
        val allLinks = mutableListOf<com.ritesh.cashiro.fork.core.ledger.TxnLink>()
        var state = SpendPolicy.State(metaMap.values, allLinks)
        for (r in rows.sortedBy { it.dateTime }) {
            val out = engine.match(r, rows, MatchingEngine.Context(state, cards, emptySet()))
            val links = out.filterIsInstance<MatchingEngine.Outcome.Link>()
            if (links.isNotEmpty()) {
                links.flatMap { it.metas }.forEach { metaMap[it.txnId] = it }
                allLinks += links.map { it.link }
                state = SpendPolicy.State(metaMap.values, allLinks)
            }
        }
        val cardLink = allLinks.single { it.type == LinkType.CARD_PAYMENT }
        assertEquals(BigDecimal("12345.67"), cardLink.amount.setScale(2))
        assertTrue(allLinks.any { it.type == LinkType.REVERSAL }, "UPI reversal netted against the original")

        // Card: spends 450 + 2999 + 9850 + 18 = 13317, refund 999, payment 12345.67 → owed -27.67 (in credit).
        val owed = SpendPolicy().cardOwed(rows, state, cards).getValue("Axis Bank|7788")
        assertEquals(BigDecimal("-27.67"), owed.setScale(2))

        // Bank spend: only the card spends count (450 reversed; CRED, ATM, SIP excluded).
        val totals = SpendPolicy().totals(rows, state)
        assertEquals(BigDecimal("12318.00"), totals.spend.setScale(2), "450+2999+9850+18-999 (refund) from the card only")
        assertEquals(BigDecimal("5000.00"), totals.investment.setScale(2))
    }

    private fun axisSavings() = StatementImporter.parse(StatementInput.Table(TableReader.csv(res("axis-savings.csv"))))

    @Test
    fun `axis savings csv - swapped DR CR columns fixed from balance, bank from IFSC, header facts`() {
        val s = axisSavings()
        assertEquals("Axis Bank", s.bankName); assertEquals("1234", s.accountLast4)
        assertEquals(StatementKind.BANK, s.kind)
        assertEquals(21, s.lines.size)
        assertEquals(LocalDate.of(2026, 11, 1), s.periodFrom); assertEquals(LocalDate.of(2026, 11, 18), s.periodTo)
        assertEquals(BigDecimal("50000.00"), s.openingBalance); assertEquals(BigDecimal("98751.26"), s.closingBalance)
        val interest = s.lines[0]
        assertEquals(Direction.CREDIT, interest.direction, "first row follows the majority (columns swapped)")
        assertEquals("Interest", interest.merchant)
        assertEquals(Direction.DEBIT, s.lines.single { it.description.startsWith("UPI/P2M/630600000001") }.direction)
        assertEquals(Direction.CREDIT, s.lines.single { it.description.startsWith("NEFT/") }.direction)
    }

    @Test
    fun `axis savings csv - investments, redemptions, refunds, reversal, card bill, self transfer, deposits`() {
        val s = axisSavings()
        fun line(prefix: String, dir: Direction? = null) = s.lines.single { it.description.startsWith(prefix) && (dir == null || it.direction == dir) }
        assertEquals(hint(TxnKind.INVESTMENT), line("UPI/P2M/630600000001").kindHint, "ICCL (mutual fund) purchase")
        assertEquals(hint(TxnKind.INVESTMENT), line("UPI/P2M/630600000004", Direction.DEBIT).kindHint, "Groww")
        assertEquals(hint(TxnKind.REVERSAL), line("UPI/P2M/630600000004", Direction.CREDIT).kindHint, "same ref, same amount, same day")
        val growSdk = line("UPI/P2M/630600000005")
        assertEquals(hint(TxnKind.INVESTMENT), growSdk.kindHint); assertEquals("Groww", growSdk.merchant)
        assertEquals(hint(TxnKind.TRANSFER), line("IMPS/P2A/630600000006").kindHint, "redemption is not income")
        assertEquals(hint(TxnKind.REFUND), line("UPI/P2M/630600000003", Direction.CREDIT).kindHint, "IRCTC partial refund by ref")
        assertNull(line("UPI/P2M/630600000003", Direction.DEBIT).kindHint)
        val cc = line("CreditCard Payment")
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), cc.kindHint); assertEquals("Credit Card XX7788", cc.merchant)
        assertEquals("7788", NarrationClassifier.cardNamed(cc.description))
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), line("UPI/P2M/630600000007").kindHint, "CRED Club")
        assertNull(line("UPI/P2M/630600000008").kindHint, "CREDPAY<merchant> is a purchase through CRED")
        assertEquals(hint(TxnKind.TRANSFER), line("UPI/P2A/630600000002").kindHint, "to own name at another bank")
        assertNull(line("UPI/P2A/630600000010").kindHint, "money from someone else stays income")
        assertEquals(hint(TxnKind.TRANSFER), line("100000000000001 : Closure Proceeds").kindHint)
        assertEquals(hint(TxnKind.REFUND), line("UPI/P2A/630600000009").kindHint, "PayU credit")
        val ecom = line("ECOM PUR")
        assertEquals("AmazonSellerS", ecom.merchant); assertEquals(LocalDateTime.of(2026, 11, 15, 19, 43), ecom.dateTime)
        assertEquals(false, ecom.dateOnly)
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL), line("ATM-CASH").kindHint)
        assertEquals(hint(TxnKind.EXPENSE, KindTag.CARD_CHARGES), line("Dr Card Charges").kindHint)
        assertEquals(2, s.lines.count { it.merchant == "TEA STALL" }, "two identical teas stay two")
    }

    @Test
    fun `own name matching needs first name plus surname prefix`() {
        val own = listOf("ASHA", "VERMA")
        assertTrue(StatementRefine.isOwnName("ASHA VERM", own))
        assertTrue(StatementRefine.isOwnName("Verma Asha", own))
        assertTrue(!StatementRefine.isOwnName("ASHA", own))
        assertTrue(!StatementRefine.isOwnName("ASHA KUMARI", own))
        assertTrue(!StatementRefine.isOwnName("ASHA VE", own))
    }

    @Test
    fun `after axis csv import - totals exclude investments, transfers and refunds, card bill named by last4 links`() {
        val bank = axisSavings()
        val card = StatementImporter.parse(StatementInput.Text(res("axis-card.txt")))
        val rows = mutableListOf<LedgerTxn>()
        val metas = mutableListOf<TxnMeta>()
        fun add(st: Statement, t: StatementImporter.Target) = st.lines.forEachIndexed { i, l ->
            val p = StatementImporter.toParsed(st, l, t, StatementImporter.occurrences(st.lines)[i])
            val type = when (p.type) { TransactionType.CREDIT -> UpstreamType.CREDIT; TransactionType.INCOME -> UpstreamType.INCOME; else -> UpstreamType.EXPENSE }
            val row = LedgerTxn(id++, p.generateTransactionId(), p.amount, type, l.dateTime, t.bankName, t.last4, p.merchant ?: "", "C", p.reference, false, smsBody = p.smsBody)
            rows += row
            KindHint.decode(p.kindHint)?.let { k ->
                // The app names the card for "CreditCard Payment XX 7788" (ForkMatchers.attributeCardConfirmation).
                val counter = NarrationClassifier.cardNamed(l.description)?.let { "Axis Bank|$it" }
                metas += TxnMeta(row.id, row.hash, k.kind, k.tag, counterAccount = counter)
            }
        }
        add(bank, StatementImporter.Target("Axis Bank", "1234"))
        add(card, StatementImporter.Target("Axis Bank", "7788"))
        assertEquals(rows.size, rows.map { it.hash }.toSet().size, "every row has its own hash (identical teas too)")

        val engine = MatchingEngine()
        val cards = setOf("Axis Bank|7788")
        val metaMap = metas.associateBy { it.txnId }.toMutableMap()
        val allLinks = mutableListOf<com.ritesh.cashiro.fork.core.ledger.TxnLink>()
        var state = SpendPolicy.State(metaMap.values, allLinks)
        for (r in rows.sortedBy { it.dateTime }) {
            val out = engine.match(r, rows, MatchingEngine.Context(state, cards, emptySet()))
            val links = out.filterIsInstance<MatchingEngine.Outcome.Link>()
            if (links.isNotEmpty()) {
                links.flatMap { it.metas }.forEach { metaMap[it.txnId] = it }
                allLinks += links.map { it.link }
                state = SpendPolicy.State(metaMap.values, allLinks)
            }
        }
        val cardLink = allLinks.single { it.type == LinkType.CARD_PAYMENT }
        assertEquals(BigDecimal("12345.67"), cardLink.amount.setScale(2), "bank debit naming XX7788 ↔ card payment received")
        assertTrue(allLinks.any { it.type == LinkType.REVERSAL }, "Groww payment reversed the same day")
        assertTrue(allLinks.any { it.type == LinkType.REFUND && it.amount.compareTo(BigDecimal("2206.08")) == 0 }, "IRCTC refund linked")

        val owed = SpendPolicy().cardOwed(rows, state, cards).getValue("Axis Bank|7788")
        assertEquals(BigDecimal("-27.67"), owed.setScale(2), "the bill payment is counted once")

        val totals = SpendPolicy().totals(rows, state)
        // Bank spend: 2578.15 - 2206.08 (refund) + 700 + 500 + 590 + 20 + 20 - 999 (PayU refund) = 1203.07
        // Card spend: 450 + 2999 + 9850 + 18 - 999 = 12318.00 → 13521.07
        assertEquals(BigDecimal("13521.07"), totals.spend.setScale(2))
        assertEquals(BigDecimal("19000.00"), totals.investment.setScale(2), "ICCL 4000 + Groww 15000 (1500 reversed)")
        // Income: interest 300 + salary 60000 + 5000 from someone else (+ card cashback none) = 65300
        assertEquals(BigDecimal("65300.00"), totals.income.setScale(2))
    }

    @Test
    fun `Axis Neo RuPay card layout - summary, UPI on credit card, split refund, adjustments, totals check`() {
        val s = StatementImporter.parse(StatementInput.Text(res("axis-neo-card.txt")))
        assertEquals("card-pdf", s.source)
        assertEquals("4321", s.accountLast4)
        assertEquals(11, s.lines.size)
        assertEquals(0, BigDecimal("2159.00").compareTo(s.totalDue))
        assertEquals(0, BigDecimal("110.00").compareTo(s.minDue))
        assertEquals(LocalDate.of(2026, 12, 12), s.dueDate)
        assertEquals(LocalDate.of(2026, 11, 22), s.statementDate)
        assertEquals(LocalDate.of(2026, 10, 24), s.periodFrom)
        assertEquals(0, BigDecimal("200000.00").compareTo(s.creditLimit))
        assertEquals(0, BigDecimal("197841.00").compareTo(s.availableCredit))
        assertTrue(s.warnings.isEmpty(), "lines add up to the statement totals: ${s.warnings}")

        fun line(amount: String, dir: Direction) = s.lines.single { it.amount.compareTo(BigDecimal(amount)) == 0 && it.direction == dir }
        assertEquals("RAVI KUMAR", line("40.00", Direction.DEBIT).merchant)
        assertEquals("ASSPL", line("3000.00", Direction.DEBIT).description)
        assertEquals("RELIANCE RETAIL LIMITED", line("1157.00", Direction.DEBIT).merchant)
        assertEquals(hint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT), line("1000.00", Direction.CREDIT).kindHint)
        assertEquals(hint(TxnKind.REFUND), line("2900.00", Direction.CREDIT).kindHint)
        assertEquals(hint(TxnKind.REFUND), line("100.00", Direction.CREDIT).kindHint)
        assertEquals(hint(TxnKind.REFUND), line("120.00", Direction.CREDIT).kindHint)
        assertEquals("UPI credit adjustment", line("120.00", Direction.CREDIT).merchant)
        assertEquals(hint(TxnKind.REFUND), line("50.00", Direction.CREDIT).kindHint)
        assertEquals("BURGERKING", line("50.00", Direction.CREDIT).merchant)
    }

    @Test
    fun `card totals check warns when a line is missing`() {
        val text = res("axis-neo-card.txt").lines().filterNot { it.contains("TINTERNETPRIVATELIMITED") }.joinToString("\n")
        val s = StatementImporter.parse(StatementInput.Text(text))
        assertTrue(s.warnings.any { it.contains("purchases and charges add up to 5154.00") }, "${s.warnings}")
    }

    private fun xlsx(rows: List<List<String>>): ByteArray {
        val strings = rows.flatten().distinct()
        val sheet = buildString {
            append("""<?xml version="1.0"?><worksheet><sheetData>""")
            rows.forEachIndexed { r, row ->
                append("""<row r="${r + 1}">""")
                row.forEachIndexed { c, v -> append("""<c r="${'A' + c}${r + 1}" t="s"><v>${strings.indexOf(v)}</v></c>""") }
                append("</row>")
            }
            append("</sheetData></worksheet>")
        }
        val shared = """<?xml version="1.0"?><sst>${strings.joinToString("") { "<si><t>${it.replace("&", "&amp;")}</t></si>" }}</sst>"""
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            z.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml")); z.write(sheet.toByteArray()); z.closeEntry()
            z.putNextEntry(ZipEntry("xl/sharedStrings.xml")); z.write(shared.toByteArray()); z.closeEntry()
        }
        return bos.toByteArray()
    }
}
