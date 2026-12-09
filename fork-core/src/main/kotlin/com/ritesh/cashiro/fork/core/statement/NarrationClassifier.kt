package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import java.time.LocalTime

/**
 * Turns a statement narration ("UPI/P2M/409612345678/SWIGGY/...", "ACH-DR-BSE LTD-...", "PAYMENT RECEIVED - THANK YOU")
 * into a fork kind hint, a clean merchant name and a reference. Same kinds/tags as the SMS pre-parsers so imported
 * rows behave exactly like SMS rows afterwards.
 */
object NarrationClassifier {

    data class Result(val hint: String?, val merchant: String?, val reference: String?, val time: LocalTime? = null)

    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private val CARD_BILL = rx("""\bCC\s*(?:PAY|PMT|BILL)|CREDIT\s*CARD|\bCARD\s*(?:BILL|PAYMENT|PMT|DUES?)|\bCRED\b|CREDCLUB|CRED\s*CLUB|BBPS.*\b(?:CARD|CC)\b|AUTOPAY.*CARD|CARD.*AUTOPAY|\bCCPAY""")
    private val CARD_PAYMENT_IN = rx("""PAYMENT\s*(?:RECEIVED|RECD|REC'D|THANK)|THANK\s*YOU|\bBBPS\b|AUTO\s*-?\s*DEBIT|AUTOPAY|\bNEFT\b|\bIMPS\b|\bRTGS\b|\bUPI\b|\bCRED\b|^\s*PAYMENT\b|PAYMENT\s*-\s*(?:ONLINE|NET|MOBILE)|NETBANKING|NET\s*BANKING""")
    private val REVERSAL = rx("""\bREV(?:ERSAL|ERSED)?\b|\bRET(?:URN(?:ED)?)?\b|\bFAILED\b|\bCHARGEBACK\b|\bRVSL\b""")
    private val REFUND = rx("""\bREFUND|\bRFND\b|MERCHANT\s*CREDIT|\bREFUNDED\b""")
    private val CASHBACK = rx("""CASH\s*BACK|CASHBACK|REWARD""")
    private val FEES = rx("""\b(?:I|C|S)?GST\b|\bFEES?\b|\bCHARGES?\b|\bINTEREST\b|FINANCE\s*CHARGE|LATE\s*PAY|MARK\s*-?\s*UP|SURCHARGE|OVER\s*LIMIT|\bCESS\b""")
    private val SIP = rx("""\bSIP\b|(?:\bN?ACH\b|\bECS\b).*(?:\bBSE\b|ICCL|INDIAN\s*CLEARING|NSE\s*CLEAR|NSE\s*MF|\bCAMS\b|KFIN|KARVY|MUTUAL|\bMF\b|\bAMC\b|\bFUND\b)""")
    private val LOAN = rx("""(?:\bN?ACH\b|\bECS\b|\bSI\b).*(?:LOAN|\bEMI\b|FINANCE|FINSERV|HOME\s*FIN|CAPITAL)|\bEMI\b|LOAN\s*(?:REPAY|INST)""")
    private val IPO = rx("""\bASBA\b|\bIPO\b""")
    private val UPI_LITE = rx("""UPI\s*-?\s*LITE""")
    private val WALLET = rx("""AMAZON\s*PAY.*(?:ADD|TOP|LOAD|WALLET)|ADD(?:ED)?\s*(?:MONEY|TO)\s*(?:PAYTM\s*)?WALLET|PAYTM\s*WALLET|WALLET\s*(?:LOAD|TOP\s*-?\s*UP|RECHARGE)|\bAPAY\s*WALLET""")
    /** Money into a broker / mutual-fund platform (Groww, ICCL = the clearing house MF purchases settle through). */
    private val INVEST_DEST = rx("""\bICCL\b|INDIAN\s*CLEARING|CLEARING\s*CORP|NSE\s*CLEARING|MUTUAL\s*FUNDS?\b|\bGROWW|GROWWINV|GROWSDK|ZERODHA|UPSTOX|KUVERA|PAYTM\s*MONEY|ANGEL\s*(?:ONE|BROKING)|NEXTBILLION|INDMONEY|\bBSE\s*(?:LTD|LIMITED)""")
    /** Money back from a broker / fund (paid out by bank transfer, not a merchant refund). */
    private val REDEMPTION = rx("""REDEMPTION|\bREDEEM|(?:\bP2A\b|\bIMPS\b|\bNEFT\b|\bRTGS\b|\bN?ACH\b).*(?:\bGROWW|GROWWINV|ZERODHA|UPSTOX|KUVERA|\bICCL\b|CLEARING|MUTUAL\s*FUND|\bAMC\b)""")
    /** Own fixed/recurring deposits and sweeps. "REV SWEEP" is interest on the sweep deposit, so it is not here. */
    private val DEPOSIT = rx("""CLOSURE\s*PROCEEDS|(?<!REV\s)\bSWEEP\b|AUTO\s*SWEEP|\b(?:FD|TD|RD)\b[^/]{0,20}(?:CLOSURE|CLOSED|MATURITY|MATURED|INSTALL?MENT)|DEPOSIT\s*(?:CLOS|MATUR)|\bTO\s*(?:FD|RD)\b""")
    private val GATEWAY_REFUND = rx("""\bPAYU\b|BILLDESK|CCAVENUE""")
    private val P2M = rx("""\bUPI[/\-]P2M\b""")
    private val CARD_UPI_MERCHANT_CREDIT = rx("""^UPI\s*PAYMENT\s*RECEIVED\s*/""")
    private val CARD_UPI_ADJUSTMENT = rx("""^UPICC\s*/\s*CRADJ\b""")
    private val CARD_NAMED = rx("""CREDIT\s*CARD.{0,30}?(?:XX|X{2,}|\*{2,}|ENDING\s*(?:IN)?\s*)\s*(\d{4})\b""")
    private val CARD_TXN = rx("""^(?:ECOM|POS|ATM)?\s*PUR/([^/]+)/[^/]*/\d{6}/(\d{1,2}:\d{2})""")
    private val UPI_CHANNEL = rx("""\bUPI/P2[AM]/\d+/\d+/[^/]*/CHANNEL/([A-Za-z0-9 ]+)""")
    private val ATM = rx("""\bATM\b|CASH\s*WDL|\bNWD\b|CASH\s*WITHDRAWAL|\bATW\b|\bCWDR\b|CASH\s*WD\b""")

    private val UPI_PATH = rx("""\bUPI[/\-](?:P2[AMP]|DR|CR|IN|OUT|REV|RET|RVSL)?[/\-]?(\d{9,14})[/\-]([^/\-]{2,40})""")
    private val UPI_PATH_NAME_FIRST = rx("""\bUPI[/\-]([A-Za-z][^/\-]{1,40})[/\-]([A-Za-z0-9.\-_]+@[A-Za-z]+)?[/\-]?.*?(\d{12})""")
    private val RAIL_PATH = rx("""\b(?:NEFT|IMPS|RTGS)[/\-:\s]+(?:[A-Z0-9]{6,22}|P2A|P2M)?[/\-:\s]*(?:\d{9,14}[/\-:\s]+)?([A-Za-z][A-Za-z .&]{2,40})""")
    private val REF_12 = Regex("""(?<!\d)(\d{12})(?!\d)""")
    private val UTR = rx("""\b([A-Z]{4}[RHN]\d{9,16}|[A-Z]{4}\d{12,16})\b""")

    fun classify(description: String, direction: Direction, kind: StatementKind): Result {
        val d = StatementText.squash(description)
        val hint = hintFor(d, direction, kind)
        val time = CARD_TXN.find(d)?.groupValues?.get(2)?.let { runCatching { LocalTime.parse(it.padStart(5, '0')) }.getOrNull() }
        return Result(hint?.encode(), merchantOf(d), referenceOf(d), time)
    }

    private fun hintFor(d: String, direction: Direction, kind: StatementKind): KindHint? {
        val debit = direction == Direction.DEBIT
        if (kind == StatementKind.CARD) {
            return when {
                debit && FEES.containsMatchIn(d) && !REFUND.containsMatchIn(d) -> KindHint(TxnKind.EXPENSE, KindTag.CARD_CHARGES)
                debit -> null
                REFUND.containsMatchIn(d) -> KindHint(TxnKind.REFUND)
                REVERSAL.containsMatchIn(d) -> KindHint(TxnKind.REVERSAL)
                // RuPay UPI on a credit card: money back from a merchant ("UPI PAYMENT RECEIVED/<merchant VPA>"), or the
                // issuer's adjustment for a UPI transaction ("UPICC/CRADJ/<ref>/<date>"). Neither is a bill payment.
                CARD_UPI_MERCHANT_CREDIT.containsMatchIn(d) || CARD_UPI_ADJUSTMENT.containsMatchIn(d) -> KindHint(TxnKind.REFUND)
                CASHBACK.containsMatchIn(d) -> KindHint(TxnKind.INCOME)
                CARD_PAYMENT_IN.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT)
                // Unknown card credit: most are refunds from merchants.
                else -> KindHint(TxnKind.REFUND)
            }
        }
        return when {
            debit && CARD_BILL.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER, KindTag.CARD_PAYMENT)
            debit && IPO.containsMatchIn(d) -> KindHint(TxnKind.INVESTMENT, KindTag.IPO)
            !debit && IPO.containsMatchIn(d) -> KindHint(TxnKind.UNBLOCK, KindTag.IPO)
            debit && SIP.containsMatchIn(d) -> KindHint(TxnKind.INVESTMENT, KindTag.SIP)
            DEPOSIT.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER)
            debit && INVEST_DEST.containsMatchIn(d) -> KindHint(TxnKind.INVESTMENT)
            !debit && REDEMPTION.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER)
            debit && LOAN.containsMatchIn(d) -> KindHint(TxnKind.EXPENSE, KindTag.LOAN_EMI)
            debit && UPI_LITE.containsMatchIn(d) -> KindHint(TxnKind.EXPENSE, KindTag.UPI_LITE_TOPUP)
            debit && WALLET.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP)
            debit && ATM.containsMatchIn(d) -> KindHint(TxnKind.TRANSFER, KindTag.CASH_WITHDRAWAL)
            debit && FEES.containsMatchIn(d) && Regex("(?i)charges?|fee|gst").containsMatchIn(d) && !Regex("(?i)upi/").containsMatchIn(d) ->
                KindHint(TxnKind.EXPENSE, KindTag.CARD_CHARGES)
            !debit && REFUND.containsMatchIn(d) -> KindHint(TxnKind.REFUND)
            !debit && REVERSAL.containsMatchIn(d) -> KindHint(TxnKind.REVERSAL)
            !debit && GATEWAY_REFUND.containsMatchIn(d) -> KindHint(TxnKind.REFUND)
            // Money from a merchant over UPI is a refund (a same-reference reversal is found later, see StatementRefine).
            !debit && P2M.containsMatchIn(d) -> KindHint(TxnKind.REFUND)
            else -> null
        }
    }

    /** Last 4 digits of the credit card a bank debit pays ("CreditCard Payment XX 1234"). */
    fun cardNamed(d: String): String? = CARD_NAMED.find(d)?.groupValues?.get(1)

    private val CHANNEL_NAMES = mapOf("GROWSDK" to "Groww", "TEZ" to "Google Pay", "PHONEPE" to "PhonePe", "PAYTM" to "Paytm", "CRED" to "CRED")

    /** Best-effort counterparty name from common Indian narration layouts. */
    fun merchantOf(d: String): String? {
        cardNamed(d)?.let { return "Credit Card XX$it" }
        if (CARD_UPI_ADJUSTMENT.containsMatchIn(d)) return "UPI credit adjustment"
        Regex("""(?i)^UPI\s*PAYMENT\s*RECEIVED\s*/\s*([A-Za-z0-9]+)""").find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        CARD_TXN.find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        UPI_CHANNEL.find(d)?.let { m -> m.groupValues[1].trim().uppercase().let { c -> return CHANNEL_NAMES[c] ?: clean(c) } }
        if (Regex("""(?i)\bInt\.?\s*Pd\b|INTEREST\s*(?:PAID|CREDIT)""").containsMatchIn(d)) return "Interest"
        if (Regex("""(?i)CLOSURE\s*PROCEEDS""").containsMatchIn(d)) return "Deposit closure"
        if (Regex("""(?i)\bCARD\s*CHARGES?\b""").containsMatchIn(d)) return "Card charges"
        // RuPay UPI on a credit card: "UPI/<PAYEE NAME>/<vpa>/…"
        Regex("""(?i)^UPI/(?!(?:P2[AM]|CR|DR|REV|RET|RFND|REFUND|REVERSAL|COLLECT|MANDATE|PAY)/|[0-9])([A-Za-z][^/]{1,60})/""").find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        UPI_PATH.find(d)?.let { m -> clean(m.groupValues[2])?.let { return it } }
        UPI_PATH_NAME_FIRST.find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        RAIL_PATH.find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        Regex("""(?i)(?:N?ACH|ECS)[\s\-/]*(?:DR|D)?[\s\-/]*([A-Za-z][A-Za-z .&]{2,40})""").find(d)?.let { m -> clean(m.groupValues[1])?.let { return it } }
        Regex("""(?i)(?:paid to|received from|money sent to|sent to|transfer(?:red)? to|refund from|cashback from)\s+(.+)""").find(d)
            ?.let { m -> clean(m.groupValues[1])?.let { return it } }
        return clean(d.replace(Regex("""(?i)\b(?:POS|ECOM|ONL|BIL|INB|MB|IB)\b[/\s]*"""), "").replace(Regex("""\d{6,}"""), ""))
    }

    fun referenceOf(d: String): String? = REF_12.find(d)?.groupValues?.get(1) ?: UTR.find(d)?.groupValues?.get(1)

    private fun clean(raw: String?): String? {
        val s = raw?.replace(Regex("""[_*]+"""), " ")?.replace(Regex("""\s+"""), " ")?.trim(' ', '/', '-', ':', '.', ',')
        if (s.isNullOrBlank() || s.length < 2) return null
        if (s.all { it.isDigit() || it == ' ' }) return null
        if (Regex("""(?i)^(UPI|NEFT|IMPS|RTGS|P2A|P2M|DR|CR|NA|PAYMENT|TRANSFER)$""").matches(s)) return null
        return s.take(48)
    }
}
