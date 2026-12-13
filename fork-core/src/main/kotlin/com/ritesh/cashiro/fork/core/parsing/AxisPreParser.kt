package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParserFactory

/**
 * Axis Bank formats found in the SMS audit that upstream misreads or skips:
 * IPO mandates ("Funds blocked"), term deposits opened from the app, ATM withdrawals, card notices that are not
 * transactions, and merchant / reference clean-up for NEFT and UPI credits.
 *
 * Runs before [MoneyFlowPreParser]; returns null when it has nothing to add, so generic rules still apply.
 */
/**
 * A bank's own fork rules (kinds) plus clean-up of merchant / reference fields. Falls back to the generic
 * [MoneyFlowPreParser] rules for the kind, and claims an upstream result only when the clean-up changed it.
 */
abstract class BankPreParser(private val moneyFlow: MoneyFlowPreParser) : PreParser() {

    /** Merchant / reference fixes that never change the kind. */
    protected open fun tidy(p: ParsedTransaction): ParsedTransaction = p

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        val own = super.parse(smsBody, sender, timestamp) ?: fallbackForRuleWithoutUpstream(smsBody, sender, timestamp)
        if (own != null) return tidy(own)
        val generic = moneyFlow.parse(smsBody, sender, timestamp)
        if (generic != null) return tidy(generic)
        val upstream = BankParserFactory.getBuiltInParsers(sender)
            .firstNotNullOfOrNull { runCatching { it.parse(smsBody, sender, timestamp) }.getOrNull() } ?: return null
        val tidied = tidy(upstream)
        // Only claim the message when the clean-up changed something; otherwise let upstream save it as is.
        return if (tidied != upstream) tidied.copy(kindHint = tidied.kindHint ?: KindHint(kindOf(tidied.type)).encode()) else null
    }

    /** Axis ATM / TD debits come in a format upstream skips; parse the basics here. */
    protected fun fallbackForRuleWithoutUpstream(body: String, sender: String, timestamp: Long): ParsedTransaction? {
        val lower = body.lowercase()
        val rule = rules.firstOrNull { !it.ignore && it.matches(sender, lower) } ?: return null
        val amount = (DEBIT_AMOUNT.find(body)?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() } ?: GenericExtract.amount(body)?.toPlainString())
            ?.replace(",", "")?.toBigDecimalOrNull() ?: return null
        val base = ParsedTransaction(
            amount = amount, type = rule.type ?: TransactionType.EXPENSE, merchant = null, reference = null,
            accountLast4 = GenericExtract.accountLast4(body), balance = BALANCE.find(body)?.groupValues?.get(1)?.replace(",", "")?.toBigDecimalOrNull(),
            smsBody = body, sender = sender, timestamp = timestamp, bankName = getBankName(),
        )
        return rule.apply(base, parsedUpstream = false)
    }

    private fun kindOf(t: TransactionType): TxnKind = when (t) {
        TransactionType.INCOME -> TxnKind.INCOME
        TransactionType.TRANSFER -> TxnKind.TRANSFER
        TransactionType.INVESTMENT -> TxnKind.INVESTMENT
        TransactionType.BALANCE_UPDATE -> TxnKind.ADJUSTMENT
        else -> TxnKind.EXPENSE
    }

    protected companion object {
        val DEBIT_AMOUNT = Regex("""(?i)(?:debit|debited)\s+INR\s*([0-9][0-9,]*(?:\.[0-9]+)?)|INR\s*([0-9][0-9,]*(?:\.[0-9]+)?)\s+debited""")
        val BALANCE = Regex("""(?i)(?:Avl\.?\s*)?Bal(?:ance)?\s*:?\s*(?:INR|Rs\.?)\s*([0-9][0-9,]*(?:\.[0-9]+)?)""")
    }
}

class AxisPreParser(moneyFlow: MoneyFlowPreParser = MoneyFlowPreParser()) : BankPreParser(moneyFlow) {

    override fun canHandle(sender: String): Boolean = sender.uppercase().contains("AXISBK")

    override fun getBankName(): String = "Axis Bank"

    override val rules: List<KindRule> = listOf(
        KindRule(
            id = "axis-card-notice",
            hint = null,
            ignore = true,
            all = emptyList(),
            any = listOf(
                word("thank you for applying"),
                rx("credit limit .{0,60}increased"),
                rx("statement for axis bank credit card"),
                rx("is due on .{0,40}minimum amount due"),
                rx("is the bal for"),
            ),
        ),
        KindRule(
            id = "axis-ipo-block",
            hint = KindHint(TxnKind.BLOCK, KindTag.IPO),
            all = listOf(word("mandate"), word("funds blocked")),
            type = TransactionType.EXPENSE,
            merchant = { b -> TOWARDS.find(b)?.groupValues?.get(1)?.trim() },
        ),
        KindRule(
            id = "axis-term-deposit",
            hint = KindHint(TxnKind.TRANSFER),
            all = listOf(rx("(?<![a-z])(?:mob-td|ib-td|td booking|fd booking)(?![a-z])")),
            type = TransactionType.EXPENSE,
            merchant = { "Fixed deposit" },
        ),
        KindRule(
            id = "axis-atm",
            hint = KindHint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL),
            all = listOf(rx("atm-wdl|atm wdl|atm/cash|cash wdl")),
            type = TransactionType.EXPENSE,
            merchant = { "ATM withdrawal" },
        ),
    )

    /** Merchant and reference fixes that do not change the kind. */
    override fun tidy(p: ParsedTransaction): ParsedTransaction {
        val body = p.smsBody
        NEFT_CREDIT.find(body)?.let { m ->
            return p.copy(merchant = m.groupValues[2].trim().trimEnd('.').ifBlank { p.merchant }, reference = m.groupValues[1])
        }
        IFT_CREDIT.find(body)?.let { m -> return p.copy(merchant = m.groupValues[1].trim()) }
        UPI_PARTY.find(body)?.let { m ->
            val name = m.groupValues[1].trim()
            if (name.isNotBlank() && p.merchant != name) return p.copy(merchant = name)
        }
        if (p.merchant.isNullOrBlank()) TOWARDS_DEBIT.find(body)?.let { return p.copy(merchant = it.groupValues[1].trim()) }
        return p
    }

    companion object {
        private val TOWARDS = Regex("""(?i)created\s+towards\s+(.+?)\s+for\s+INR""")
        private val TOWARDS_DEBIT = Regex("""(?i)debited\s+towards\s+(.+?)\s+for\s+INR""")
        /** "Ref: NEFT/<UTR>/<REMITTER>" in credit SMS. */
        private val NEFT_CREDIT = Regex("""(?i)(?:Ref:|Info\s*-)\s*(?:NEFT|RTGS|IMPS)/([A-Z0-9]+)/([^./\n]+)""")
        /** "Info - IFT/<name>/<ref>": a transfer from another Axis account. */
        private val IFT_CREDIT = Regex("""(?i)Info\s*-\s*IFT/([^/\n]+)/""")
        /** "UPI/P2A/<ref>/<NAME>/<BANK> - Axis Bank" or "UPI/P2M/<ref>/<NAME> Not you?" */
        private val UPI_PARTY = Regex("""(?i)UPI/P2[AM]/[X0-9]+/([^/\n]+?)(?:/[^/\n]*)?\s*(?:-\s*Axis Bank|Not you\?|$)""")
    }
}

/** SBI formats from the SMS audit: UPI credits upstream books as debits, IPO mandate block/revoke, promos, names. */
class SbiPreParser(moneyFlow: MoneyFlowPreParser = MoneyFlowPreParser()) : BankPreParser(moneyFlow) {

    override fun canHandle(sender: String): Boolean {
        val s = sender.uppercase()
        return listOf("SBIUPI", "CBSSBI", "SBIBNK", "SBIPSG", "SBIINB", "ATMSBI", "SBMSMS").any { s.contains(it) }
    }

    override fun getBankName(): String = "State Bank of India"

    override val rules: List<KindRule> = listOf(
        KindRule(
            id = "sbi-upi-credit",
            hint = KindHint(TxnKind.INCOME),
            all = listOf(rx("a/c\\s*x?[0-9]{3,6}\\s*-?\\s*credited by")),
            none = listOf(word("reversal", "reversed", "refund", "refunded")),
            type = TransactionType.INCOME,
        ),
        KindRule(
            id = "sbi-mandate-revoked",
            hint = KindHint(TxnKind.UNBLOCK, KindTag.IPO),
            all = listOf(rx("upi-mandate successfully revoked")),
            type = TransactionType.INCOME,
            merchant = { b -> SBI_TOWARDS.find(b)?.groupValues?.get(1)?.trim() },
        ),
        KindRule(
            id = "sbi-mandate-blocked",
            hint = KindHint(TxnKind.BLOCK, KindTag.IPO),
            all = listOf(rx("upi-mandate successfully created"), word("funds blocked")),
            type = TransactionType.EXPENSE,
            merchant = { b -> SBI_TOWARDS.find(b)?.groupValues?.get(1)?.trim() },
        ),
    )

    override fun tidy(p: ParsedTransaction): ParsedTransaction {
        val body = p.smsBody
        SBI_FROM.find(body)?.let { return p.copy(merchant = it.groupValues[1].trim()) }
        SBI_UPI_PARTY.find(body)?.let { return p.copy(merchant = it.groupValues[1].trim()) }
        SBI_NEFT.find(body)?.let { return p.copy(merchant = it.groupValues[2].trim(), reference = p.reference ?: it.groupValues[1]) }
        return p
    }

    companion object {
        private val SBI_TOWARDS = Regex("""(?i)towards\s+(.+?)\s+for\s+Rs""")
        private val SBI_FROM = Regex("""(?i)transfer\s+from\s+(.+?)\s+Ref\s+No""")
        private val SBI_UPI_PARTY = Regex("""(?i)credit\s+for\s+UPI/([^/]+)/""")
        private val SBI_NEFT = Regex("""(?i)NEFT\s+with\s+UTR\s+([A-Z0-9X]+)\s+by\s+(.+?),\s*INFO""")
    }
}

/** IPO registrar SMS (KFintech, CAMS…): "Your bank is instructed to unblock Rs X for <NAME> IPO …". */
class IpoRegistrarParser : com.ritesh.parser.core.bank.BankParser() {
    override fun getBankName(): String = "IPO registrar"

    override fun canHandle(sender: String): Boolean {
        val s = sender.uppercase()
        return listOf("KFINCR", "KFINTK", "KFINTC", "CAMSPL", "LINKIN", "BIGSHR").any { s.contains(it) }
    }

    private val unblock = Regex("""(?i)instructed\s+to\s+unblock\s+Rs\.?\s?([0-9][0-9,]*(?:\.[0-9]+)?)\s+for\s*(.+?)\s+IPO\s+appl?\s*no\.?\s*([A-Z0-9]+)""")

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        // Part-allotment notices are skipped: the bank's own debit SMS books the allotment.
        if (smsBody.contains("part-allotment", ignoreCase = true)) return null
        val m = unblock.find(smsBody) ?: return null
        return ParsedTransaction(
            amount = m.groupValues[1].replace(",", "").toBigDecimal(),
            type = TransactionType.INCOME,
            merchant = m.groupValues[2].trim(),
            reference = m.groupValues[3],
            accountLast4 = null,
            balance = null,
            smsBody = smsBody, sender = sender, timestamp = timestamp, bankName = getBankName(),
            kindHint = KindHint(TxnKind.UNBLOCK, KindTag.IPO).encode(),
        )
    }
}
