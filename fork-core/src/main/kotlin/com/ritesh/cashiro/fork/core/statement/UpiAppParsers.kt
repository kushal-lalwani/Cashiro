package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal
import java.time.LocalDate

/** Shared helpers for payments-app statements (Paytm, GPay), whose lines each name the bank account used. */
object UpiApp {
    const val WALLET_LAST4 = "0000"

    /** "HDFC Bank - 34", "State Bank Of India - 1234", "Paid by HDFC Bank 1234", "Paytm Wallet", "UPI Lite". */
    fun account(text: String): Pair<String, String>? = accountMatch(text)?.first

    /** Own account named in a payments-app row, plus the text range it occupies (so it can be cut from the details). */
    fun accountMatch(text: String): Pair<Pair<String, String>, IntRange>? {
        val digits = Regex("""(?i)\bBank(?:\s+of\s+[A-Za-z]+)?(?:\s+Ltd\.?)?\s*[-–•xX*]*\s*(\d{2,4})\b""").find(text)
        if (digits != null) {
            val head = text.substring(0, digits.range.first + 4)
            val known = StatementText.findBank(head.takeLast(60).let { it } + text.substring(digits.range.first + 4, digits.range.last + 1))
            val offset = maxOf(0, head.length - 60)
            if (known != null) return (known.first to digits.groupValues[1]) to ((offset + known.second.first)..digits.range.last)
            val words = Regex("""([A-Za-z][A-Za-z.&]*\s+){1,2}$""").find(text.substring(0, digits.range.first))
            val start = words?.range?.first ?: digits.range.first
            return ("${text.substring(start, digits.range.first).trim()} Bank" to digits.groupValues[1]) to (start..digits.range.last)
        }
        Regex("""\b(SBI|HDFC|ICICI|Axis|Kotak|IDFC\s*First|PNB|BOB|Yes)\s*[-–•xX*]+\s*(\d{2,4})\b""", RegexOption.IGNORE_CASE).find(text)?.let { m ->
            return ((StatementText.detectBank(m.groupValues[1] + " Bank") ?: m.groupValues[1]) to m.groupValues[2]) to m.range
        }
        Regex("""(?i)paytm\s+wallet""").find(text)?.let { return (WALLET to WALLET_LAST4) to it.range }
        Regex("""(?i)\bupi\s*lite\b""").find(text)?.let { return ("UPI Lite" to WALLET_LAST4) to it.range }
        return null
    }

    const val WALLET = "Paytm Wallet"

    /**
     * Paytm lists a wallet top-up once ("Added to Paytm Wallet", debit from the bank). Add the wallet's credit leg so the
     * wallet balance is right; the transfer matcher then links the two legs.
     */
    fun addWalletLegs(lines: List<StatementLine>): List<StatementLine> {
        val out = mutableListOf<StatementLine>()
        for (l in lines) {
            out += l
            val topUp = l.direction == Direction.DEBIT && l.bankName != WALLET &&
                Regex("""(?i)added\s+to\s+(?:paytm\s+)?wallet|add\s+money""").containsMatchIn(l.description)
            val hasLeg = lines.any { it.bankName == WALLET && it.direction == Direction.CREDIT && it.amount.compareTo(l.amount) == 0 && it.dateTime == l.dateTime }
            if (topUp && !hasLeg) out += l.copy(
                direction = Direction.CREDIT, bankName = WALLET, accountLast4 = WALLET_LAST4,
                description = "Wallet top-up from ${l.bankName ?: "bank"}", merchant = "Paytm Wallet top-up",
                kindHint = KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP).encode(), balance = null,
            )
        }
        return out
    }

    fun hintFor(details: String, direction: Direction, accountBank: String?): String? {
        val d = details.lowercase()
        val wallet = accountBank == WALLET
        return when {
            Regex("""added\s+to\s+(?:paytm\s+)?wallet|add\s+money""").containsMatchIn(d) && !wallet -> KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP)
            Regex("""added\s+to\s+(?:paytm\s+)?wallet|add\s+money""").containsMatchIn(d) && wallet -> KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP)
            Regex("""upi\s*lite""").containsMatchIn(d) && Regex("""add|load|top""").containsMatchIn(d) -> KindHint(TxnKind.EXPENSE, KindTag.UPI_LITE_TOPUP)
            Regex("""self\s+transfer|to\s+self|own\s+account""").containsMatchIn(d) -> KindHint(TxnKind.TRANSFER)
            Regex("""refund""").containsMatchIn(d) && direction == Direction.CREDIT -> KindHint(TxnKind.REFUND)
            Regex("""cash\s*back|reward""").containsMatchIn(d) && direction == Direction.CREDIT -> KindHint(TxnKind.INCOME)
            Regex("""credit\s*card|card\s*bill|\bcred\b""").containsMatchIn(d) && direction == Direction.DEBIT -> KindHint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT)
            else -> null
        }?.encode() ?: if (wallet) null // a spend from the wallet itself is an ordinary expense
        else NarrationClassifier.classify(details, direction, StatementKind.BANK).hint
    }

    fun merchant(details: String): String? =
        Regex("""(?i)(?:paid\s+to|received\s+from|money\s+sent\s+to|sent\s+to|transfer(?:red)?\s+to|refund\s+from|cashback\s+from|paid\s+by|money\s+received\s+from)\s+(.+?)(?=\s{2,}|\s+UPI\b|\s+(?:Paid|Received)\b|$)""")
            .find(details)?.groupValues?.get(1)?.trim()?.trimEnd('.', ',')?.take(48)

    val UPI_REF = Regex("""(?i)UPI\s*(?:Ref(?:erence)?|Transaction\s*ID|Txn\s*ID)\.?\s*(?:No\.?|Number)?\s*:?\s*(\d{9,14})""")
}

/**
 * Paytm UPI statement, PDF text form. Rows look like (one or two text lines each):
 * `05 Apr  7:45 PM  Paid to Fresh Mart  HDFC Bank - 34  - Rs.250  UPI Ref No: 409612345678`.
 * The year comes from the statement period when rows omit it.
 */
class PaytmTextParser : StatementParser {
    override val id = "paytm"

    override fun canParse(input: StatementInput): Boolean {
        val t = (input as? StatementInput.Text)?.text ?: return false
        return Regex("""(?i)\bpaytm\b""").containsMatchIn(t) && Regex("""(?i)paid\s+to|received\s+from|money\s+sent""").containsMatchIn(t)
    }

    private val SIGNED = Regex("""([+-])\s*(?:Rs\.?|₹|INR)\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d{1,2}))?""")

    override fun parse(input: StatementInput): Statement? {
        val text = (input as? StatementInput.Text)?.text ?: return null
        val period = StatementText.detectPeriod(text) ?: periodApostrophe(text)
        val year = period?.second?.year
        val blocks = mutableListOf<StringBuilder>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isBlank()) continue
            if (StatementText.LEADING_DATE.containsMatchIn(line) && Regex("""(?i)paid|received|sent|added|refund|cashback|transfer""").containsMatchIn(line + (if (SIGNED.containsMatchIn(line)) " paid" else ""))) blocks += StringBuilder(line)
            else blocks.lastOrNull()?.takeIf { it.length < 400 }?.append("  ")?.append(line)
        }
        var skipped = 0
        val lines = blocks.mapNotNull { b ->
            val s = b.toString()
            val dateTok = StatementText.LEADING_DATE.find(s)?.groupValues?.get(1) ?: return@mapNotNull null
            val date = StatementText.parseDate(dateTok, defaultYear = year) ?: run { skipped++; return@mapNotNull null }
            val amt = SIGNED.find(s) ?: run { skipped++; return@mapNotNull null }
            val amount = BigDecimal("${amt.groupValues[2].replace(",", "")}.${amt.groupValues[3].ifEmpty { "0" }}")
            val dir = if (amt.groupValues[1] == "+") Direction.CREDIT else Direction.DEBIT
            val time = StatementText.parseTime(s.substring(dateTok.length))
            val noAmt = s.replace(amt.value, " ")
            val am = UpiApp.accountMatch(noAmt)
            val acct = am?.first
            val forMerchant = StatementText.squash(am?.let { noAmt.removeRange(it.second) } ?: noAmt).replaceFirst(dateTok, "")
            val details = StatementText.squash(s.replaceFirst(dateTok, "").replace(amt.value, " "))
            StatementLine(
                dateTime = time?.let { date.atTime(it) } ?: StatementText.atNoon(date),
                description = details, amount = amount, direction = dir,
                reference = UpiApp.UPI_REF.find(s)?.groupValues?.get(1),
                merchant = UpiApp.merchant(StatementText.TIME.replace(forMerchant, " ").let(StatementText::squash)),
                bankName = acct?.first, accountLast4 = acct?.second,
                kindHint = UpiApp.hintFor(details, dir, acct?.first),
                dateOnly = time == null,
            )
        }
        if (lines.isEmpty()) return null
        return Statement(
            source = id, kind = StatementKind.UPI_APP, bankName = null, accountLast4 = null, lines = UpiApp.addWalletLegs(lines),
            periodFrom = period?.first ?: lines.minOf { it.dateTime }.toLocalDate(),
            periodTo = period?.second ?: lines.maxOf { it.dateTime }.toLocalDate(),
            warnings = buildList {
                if (skipped > 0) add("$skipped row(s) could not be read")
                val noAcct = lines.count { it.accountLast4 == null }
                if (noAcct > 0) add("$noAcct row(s) don't say which account was used; pick one in the preview")
            },
        )
    }

    /** "01 Apr'24 - 30 Apr'24". */
    private fun periodApostrophe(text: String): Pair<LocalDate, LocalDate>? {
        val m = Regex("""(\d{1,2}\s+[A-Za-z]{3}'\d{2})\s*(?:-|to)\s*(\d{1,2}\s+[A-Za-z]{3}'\d{2})""").find(text) ?: return null
        val a = StatementText.parseDate(m.groupValues[1]) ?: return null
        val b = StatementText.parseDate(m.groupValues[2]) ?: return null
        return a to b
    }
}

/**
 * Google Pay statement (PDF text). Rows: `05 Apr, 2024  07:45 PM  Paid to Fresh Mart  UPI Transaction ID: 4096...
 * Paid by HDFC Bank 1234  ₹250`. Received rows say "Received from ... Paid to <Bank> <last4>".
 */
class GPayTextParser : StatementParser {
    override val id = "gpay"

    override fun canParse(input: StatementInput): Boolean {
        val t = (input as? StatementInput.Text)?.text ?: return false
        return Regex("""(?i)g\s*pay|google\s*pay""").containsMatchIn(t) && Regex("""(?i)UPI\s*Transaction\s*ID""").containsMatchIn(t)
    }

    private val ROW_START = Regex("""(\d{1,2}\s+[A-Za-z]{3},?\s+\d{4})\s*(\d{1,2}:\d{2}\s*[AP]M)?""", RegexOption.IGNORE_CASE)
    private val AMOUNT = Regex("""(?:₹|Rs\.?)\s*(\d{1,3}(?:,\d{2,3})*|\d+)(?:\.(\d{1,2}))?""")

    override fun parse(input: StatementInput): Statement? {
        val text = (input as? StatementInput.Text)?.text ?: return null
        val starts = ROW_START.findAll(text).toList()
        val lines = starts.mapIndexedNotNull { i, m ->
            val end = if (i + 1 < starts.size) starts[i + 1].range.first else text.length
            val row = StatementText.squash(text.substring(m.range.first, end))
            if (!Regex("""(?i)paid\s+to|received\s+from|self\s+transfer""").containsMatchIn(row)) return@mapIndexedNotNull null
            val date = StatementText.parseDate(m.groupValues[1]) ?: return@mapIndexedNotNull null
            val time = m.groupValues[2].takeIf { it.isNotBlank() }?.let(StatementText::parseTime)
            val amt = AMOUNT.findAll(row).lastOrNull() ?: return@mapIndexedNotNull null
            val amount = BigDecimal("${amt.groupValues[1].replace(",", "")}.${amt.groupValues[2].ifEmpty { "0" }}")
            val income = Regex("""(?i)received\s+from""").containsMatchIn(row)
            val dir = if (income) Direction.CREDIT else Direction.DEBIT
            // Own account: "Paid by <bank> <last4>" for debits, "Paid to <bank> <last4>" (second "Paid to") for credits.
            val acctRx = Regex("""(?i)${if (income) "paid\\s+to" else "paid\\s+by"}\s+(.+?)\s+(\d{4})(?=\s*(?:₹|Rs|$))""")
            val acct = acctRx.findAll(row).lastOrNull()?.let { (StatementText.detectBank(it.groupValues[1]) ?: it.groupValues[1].trim()) to it.groupValues[2] }
            val details = row.substring(m.value.length).replace(amt.value, " ").let(StatementText::squash)
            val merchant = Regex("""(?i)(?:paid\s+to|received\s+from)\s+(.+?)(?=\s+UPI\s+Transaction|\s+Paid\s+(?:to|by)|$)""").find(details)?.groupValues?.get(1)?.trim()
            StatementLine(
                dateTime = time?.let { date.atTime(it) } ?: StatementText.atNoon(date),
                description = details, amount = amount, direction = dir,
                reference = UpiApp.UPI_REF.find(row)?.groupValues?.get(1),
                merchant = merchant, bankName = acct?.first, accountLast4 = acct?.second,
                kindHint = UpiApp.hintFor(details, dir, acct?.first), dateOnly = time == null,
            )
        }
        if (lines.isEmpty()) return null
        return Statement(
            source = id, kind = StatementKind.UPI_APP, bankName = null, accountLast4 = null, lines = lines,
            periodFrom = lines.minOf { it.dateTime }.toLocalDate(), periodTo = lines.maxOf { it.dateTime }.toLocalDate(),
        )
    }
}
