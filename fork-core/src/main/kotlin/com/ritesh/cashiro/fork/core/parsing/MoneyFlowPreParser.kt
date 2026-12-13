package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParserFactory

/**
 * Bank-agnostic money-flow rules for Indian SMS: card bill payments, refunds, reversals,
 * IPO ASBA blocks, SIP / loan-EMI auto-debits and wallet / UPI Lite top-ups.
 *
 * Rules are deliberately conservative: anything not matched passes through to upstream parsing.
 * Bank-specific rules (from the SMS audit) go in their own files and are listed before this one.
 */
class MoneyFlowPreParser(
    private val extraSenders: Set<String> = DEFAULT_EXTRA_SENDERS,
) : PreParser() {

    override fun canHandle(sender: String): Boolean {
        val upper = sender.uppercase()
        // Only senders upstream already knows, plus a few IPO/registrar senders upstream has no parser for.
        // Never claim unknown -S/-T senders: that would hide them from upstream's "unrecognized SMS" list.
        return BankParserFactory.getBuiltInParsers(sender).isNotEmpty() ||
            extraSenders.any { upper.contains(it) }
    }

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        super.parse(smsBody, sender, timestamp)?.let { return it }
        // Upstream sometimes accepts a zero-amount notice (e.g. a recharge summary); never save those.
        val zero = BankParserFactory.getBuiltInParsers(sender)
            .firstNotNullOfOrNull { runCatching { it.parse(smsBody, sender, timestamp) }.getOrNull() }
            ?.takeIf { it.amount.signum() == 0 } ?: return null
        return zero.copy(kindHint = KindHint.IGNORE)
    }

    override val rules: List<KindRule> = listOf(
        // Reminders / future debits some upstream parsers accept as real transactions.
        KindRule(
            id = "future-notice",
            hint = null,
            ignore = true,
            all = listOf(FUTURE),
            none = listOf(word("has been debited", "has been credited", "is debited", "is credited", "was debited", "was credited")),
        ),
        // Fund-house confirmations ("SIP purchase ... processed at the NAV"): the bank's debit SMS is the record.
        KindRule(
            id = "mf-confirmation",
            hint = null,
            ignore = true,
            all = listOf(word("nav", "units", "folio")),
            any = listOf(word("purchase", "sip purchase", "allotted", "processed", "redemption")),
            none = listOf(word("debited from", "has been debited", "credited to your a/c", "credited to your account")),
        ),
        // Failed / unsuccessful attempts with no money moved.
        KindRule(
            id = "failed-attempt",
            hint = null,
            ignore = true,
            all = emptyList(),
            any = listOf(word("unsuccessful", "payment attempt", "has failed", "please try again")),
            none = listOf(word("credited", "refunded", "reversed", "refund", "reversal", "debited")),
        ),
        // Bank marketing that mentions an amount ("spend Rs 2000 with your debit card ...").
        KindRule(
            id = "promo",
            hint = null,
            ignore = true,
            all = emptyList(),
            any = listOf(word("reward points", "offer", "hurry", "valid till", "t&cs apply", "t&c apply", "cashback up to", "apply now")),
            none = listOf(word("debited", "credited", "spent", "withdrawn", "sent to", "received", "paid to", "txn", "transaction of")),
        ),
        // Mandate set-up / revoke / pause notices (autopay, subscriptions): no money moved.
        KindRule(
            id = "mandate-notice",
            hint = null,
            ignore = true,
            all = listOf(word("mandate")),
            any = listOf(word("revoked", "paused", "successfully created", "has been created", "use your upi app to block", "upi request")),
            none = listOf(word("funds blocked", "has been debited", "debited from", "is debited"), IPO_STRICT),
        ),
        // ATM / cash withdrawal: money moves to cash, it is not spent yet.
        KindRule(
            id = "atm-withdrawal",
            hint = KindHint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL),
            all = listOf(DEBIT_WORD),
            any = listOf(rx("atm-wdl|atm wdl|atm/cash|cash wdl|cash withdrawal|withdrawn at atm|atm withdrawal")),
            none = listOf(FUTURE),
            merchant = { "ATM withdrawal" },
        ),
        // Cash paid in at a cash deposit machine or branch: money moved from cash into the bank.
        KindRule(
            id = "cash-deposit",
            hint = KindHint(TxnKind.TRANSFER, KindTag.CASH_DEPOSIT),
            all = listOf(CREDIT_WORD),
            any = listOf(rx("deposit of cash|cash deposit|cash deposited|by cash\\b|(?<![a-z])cdm(?![a-z])")),
            none = listOf(FUTURE, word("reversal", "reversed", "refund")),
            type = TransactionType.INCOME,
            merchant = { "Cash deposit" },
        ),
        // Card side: "payment of Rs X received towards your credit card ..."
        KindRule(
            id = "card-payment-received",
            hint = KindHint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
            all = listOf(word("payment", "payments"), CREDIT_WORD),
            any = listOf(rx("credit\\s*card"), rx("card\\s*(?:ending|no\\.?|number|xx|\\*\\*)")),
            none = listOf(SPEND_WORD, FUTURE),
            type = TransactionType.INCOME,
            keepUpstreamTypes = setOf(TransactionType.TRANSFER),
            isCard = true,
        ),
        // Bank side: debit from savings towards a credit card bill (direct, NEFT, or via CRED / bill-pay apps).
        KindRule(
            id = "bank-to-card-payment",
            hint = KindHint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
            all = listOf(DEBIT_WORD),
            any = listOf(
                rx("towards\\s+(?:your\\s+)?[a-z ]{0,25}credit\\s*card"),
                rx("credit\\s*card\\s*(?:bill|payment|dues|outstanding)"),
                rx("(?<![a-z0-9])cc\\s*(?:bill|payment)"),
                word("cred", "cred club", "credclub", "dreamplug"),
            ),
            none = listOf(SPEND_WORD, FUTURE),
        ),
        // IPO allotment: the blocked money is actually debited for the shares allotted (an investment).
        KindRule(
            id = "ipo-allotment-debit",
            hint = KindHint(TxnKind.INVESTMENT, KindTag.IPO),
            all = listOf(IPO_CONTEXT, word("allotment", "allotted", "allot"), DEBIT_WORD),
            none = listOf(FUTURE, word("blocked", "unblocked", "released", "revoked")),
            type = TransactionType.INVESTMENT,
            merchant = ::ipoName,
        ),
        // IPO / ASBA release must be checked before block.
        KindRule(
            id = "asba-unblock",
            hint = KindHint(TxnKind.UNBLOCK, KindTag.IPO),
            all = listOf(IPO_STRICT),
            any = listOf(word("unblocked", "unblock", "released", "revoked", "lien removed", "lien released")),
            type = TransactionType.INCOME,
            merchant = ::ipoName,
        ),
        KindRule(
            id = "asba-block",
            hint = KindHint(TxnKind.BLOCK, KindTag.IPO),
            all = listOf(IPO_CONTEXT, word("blocked", "block", "lien marked", "earmarked")),
            none = listOf(FUTURE, rx("block\\s+(?:your\\s+)?(?:debit\\s+|credit\\s+)?card"), rx("sms\\s+block"), word("use your upi app to block", "upi request")),
            type = TransactionType.EXPENSE,
            merchant = { b -> ipoName(b) ?: towardsName(b) },
        ),
        // Reversal of a failed/declined payment (money comes back, usually same day).
        KindRule(
            id = "reversal",
            hint = KindHint(TxnKind.REVERSAL),
            all = listOf(CREDIT_WORD),
            any = listOf(word("reversed", "reversal", "reverted", "refunded back"), rx("failed.{0,60}(?:credited|reversed)")),
            none = listOf(FUTURE),
            type = TransactionType.INCOME,
        ),
        // Merchant refund (days/weeks later, may be partial).
        KindRule(
            id = "refund",
            hint = KindHint(TxnKind.REFUND),
            all = listOf(word("refund", "refunded", "refund of")),
            any = listOf(CREDIT_WORD),
            none = listOf(FUTURE, rx("refund\\s+(?:request|initiated|will)")),
            type = TransactionType.INCOME,
        ),
        // SIP / mutual fund auto-debit (before loan EMI so SIP-over-NACH is an investment).
        KindRule(
            id = "sip",
            hint = KindHint(TxnKind.INVESTMENT, KindTag.SIP),
            all = listOf(DEBIT_WORD),
            any = listOf(
                word("sip", "mutual fund", "mutual funds", "iccl", "nsccl", "indian clearing corporation", "bse ltd", "bse star", "bsestarmf", "cams", "kfintech", "amc"),
            ),
            none = listOf(FUTURE, word("emi", "loan")),
            type = TransactionType.INVESTMENT,
        ),
        // Loan EMI over NACH/ACH/ECS is an expense, not an investment.
        KindRule(
            id = "loan-emi",
            hint = KindHint(TxnKind.EXPENSE, KindTag.LOAN_EMI),
            all = listOf(DEBIT_WORD, word("emi", "loan", "loan a/c", "finance ltd")),
            none = listOf(FUTURE),
            type = TransactionType.EXPENSE,
        ),
        KindRule(
            id = "upi-lite-topup",
            hint = KindHint(TxnKind.EXPENSE, KindTag.UPI_LITE_TOPUP),
            all = listOf(word("upi lite", "upilite")),
            any = listOf(DEBIT_WORD, word("added", "loaded", "top up", "topup", "top-up")),
            none = listOf(FUTURE),
            type = TransactionType.EXPENSE,
        ),
        KindRule(
            id = "amazon-pay-topup",
            hint = KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP),
            all = listOf(word("amazon pay balance", "amazon pay wallet", "apay wallet", "apay balance")),
            any = listOf(DEBIT_WORD, word("added", "loaded")),
            none = listOf(FUTURE, SPEND_AT),
        ),
        KindRule(
            id = "card-charges",
            hint = KindHint(TxnKind.EXPENSE, KindTag.CARD_CHARGES),
            all = listOf(rx("card"), word("debited", "charged", "levied", "billed", "applied", "dr")),
            any = listOf(word("finance charge", "finance charges", "late payment fee", "late fee", "annual fee", "joining fee", "gst on", "interest charged", "overlimit fee")),
            none = listOf(FUTURE, word("waived", "reversed", "thank you for applying", "applying")),
        ),
    )

    companion object {
        /** IPO / depository / registrar senders with no upstream parser (extended from the SMS audit). */
        val DEFAULT_EXTRA_SENDERS = setOf("NSEIPO", "BSEIPO", "NSESMS", "BSESMS", "CDSLIN", "NSDLIN", "KFINTK", "CAMSPL")

        private val DEBIT_WORD = word("debited", "withdrawn", "deducted", "paid", "sent", "dr", "debit")
        private val CREDIT_WORD = word("credited", "received", "deposited", "cr", "credit of", "credit for", "credit by", "has credit", "has been credited", "refunded", "reversed")
        private val SPEND_WORD = word("spent", "purchase", "purchased")
        private val SPEND_AT = rx("(?<![a-z0-9])at\\s+[a-z]")
        private val FUTURE = word("will be debited", "will be credited", "is due", "due on", "due date", "scheduled", "upcoming", "will be reversed", "will be refunded")
        private val IPO_STRICT = word("asba", "ipo", "public issue", "application no", "bid", "lien")
        private val IPO_CONTEXT = word("asba", "ipo", "upi mandate", "mandate", "public issue", "bid", "application no", "lien")

        private val ipoNameRx = Regex("""(?i)(?:for|towards|in)\s+([A-Za-z0-9&.\- ]{2,40}?)\s+(?:ipo|public issue|issue)""")

        private val towardsRx = Regex("""(?i)(?:created|revoked)\s+towards\s+(.+?)\s+for\s+(?:INR|Rs)""")
        fun towardsName(body: String): String? = towardsRx.find(body)?.groupValues?.get(1)?.trim()

        /** IPO name if the SMS states it; the IPO tracker shows "Unnamed IPO" otherwise. */
        fun ipoName(body: String): String? = ipoNameRx.find(body)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotBlank() }
    }
}
