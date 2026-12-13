package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParser
import java.math.BigDecimal

/** Shared bits of the Paytm SMS formats (found in the SMS audit; upstream has no Paytm parser). */
internal object PaytmText {
    val AMOUNT = Regex("""(?i)Rs\.?\s?([0-9][0-9,]*(?:\.[0-9]+)?)""")
    val BALANCE = Regex("""(?i)(?:Avl\.?\s*Bal(?:ance)?(?:\s*is)?|Updated\s+Balance(?:\s*is)?)\s*:?\s*(?:Paytm\s+Wallet\s*-\s*)?Rs\.?\s?([0-9][0-9,]*(?:\.[0-9]+)?)""")
    val ACCOUNT = Regex("""(?i)a/c\s*#?\s*[X*0-9]*?([0-9]{4})(?![0-9])""")
    val REF = Regex("""(?i)(?:UPI\s+Ref(?:\s+No)?|IMPS\s+Ref\s+no|Ref(?:\s+No\.?)?|Ref\s+no:)\s*:?\s*([0-9A-Z]{8,})""")
    val NOT_A_TXN = Regex(
        """(?i)requesting payment|requested money|will be debited|has failed|automatic payment of|has been setup|settled to your a/c|with paytm ref|paytm transaction id"""
    )

    fun money(rx: Regex, body: String): BigDecimal? =
        rx.find(body)?.groupValues?.get(1)?.replace(",", "")?.trimEnd('.')?.toBigDecimalOrNull()

    /** Masked/odd characters some phones store instead of '@' in VPAs. */
    fun cleanParty(raw: String): String =
        raw.replace('¡', '@').trim().trimEnd('.', '-', ' ').replace(Regex("""\s+-\s*$"""), "").trim()
}

/**
 * Paytm Payments Bank account SMS (senders like `XX-PAYTMB`, `XX-PYTMBK`). The bank stopped new business in 2024,
 * but old messages still come back on every full inbox scan.
 */
class PaytmPaymentsBankParser : BankParser() {

    override fun getBankName(): String = "Paytm Payments Bank"

    override fun canHandle(sender: String): Boolean {
        val s = sender.uppercase()
        return s.contains("PAYTMB") || s.contains("PYTMBK")
    }

    private val sentTo = Regex("""(?i)sent\s+to\s+(.+?)\s+from\s+""")
    private val sentFromTo = Regex("""(?i)^sent\s+Rs\.?\s?[0-9,.]+\s+from\s+.+?a/c\s*#?\s*[X*0-9]+\s+to\s+(.+?)\s+a/c""")
    private val sentToFrom = Regex("""(?i)^sent\s+Rs\.?\s?[0-9,.]+\s+to\s+(.+?)\s+from\s+""")
    private val paidVia = Regex("""(?i)paid\s+Rs\.?\s?[0-9,.]+\s+via\s+(?:your\s+)?a/c\s*#?\s*[X*0-9]+\s+to\s+(.+?)\s+on\s+[0-9]""")
    private val paidAt = Regex("""(?i)paid\s+at\s+(.+?)\s+on\s+[0-9].{0,20}using\s+debit\s+card""")
    private val receivedFrom = Regex("""(?i)received\s+from\s+(.+?)\s+in\s+(?:your\s+)?(?:paytm\s+payments\s+bank|ppbl)\s+a/c""")
    private val receivedInFrom = Regex("""(?i)received\s+(?:Rs\.?\s?[0-9,.]+\s+)?in\s+(?:your\s+|paytm\s+payments\s+bank\s+)?a/c\s*#?\s*[X*0-9]+\s+from\s+(.+?)(?:\s+UPI\s+Ref|\s+on\s+[0-9]|\.|$)""")
    private val toBankAccount = Regex("""(?i)^(.+?)\s*(?:-\s*|X+)([0-9]{4})$""")
    private val fdRedemption = Regex("""(?i)redemption\s+of\s+fixed\s+deposit""")

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        if (PaytmText.NOT_A_TXN.containsMatchIn(smsBody)) return null
        val amount = PaytmText.money(PaytmText.AMOUNT, smsBody) ?: return null
        val lower = smsBody.lowercase()
        val account = PaytmText.ACCOUNT.find(smsBody)?.groupValues?.get(1)
        val ref = PaytmText.REF.find(smsBody)?.groupValues?.get(1)
        val balance = PaytmText.money(PaytmText.BALANCE, smsBody)

        fun txn(type: TransactionType, merchant: String?, hint: KindHint? = null, toAccount: String? = null, card: Boolean = false) =
            ParsedTransaction(
                amount = amount, type = type, merchant = merchant?.let(PaytmText::cleanParty)?.takeIf { it.isNotBlank() },
                reference = ref, accountLast4 = account, balance = balance, smsBody = smsBody, sender = sender,
                timestamp = timestamp, bankName = getBankName(), isFromCard = card, toAccount = toAccount,
                kindHint = hint?.encode(),
            )

        return when {
            fdRedemption.containsMatchIn(lower) ->
                txn(TransactionType.INCOME, "Fixed deposit redemption", KindHint(TxnKind.TRANSFER))
            lower.startsWith("sent rs") && sentFromTo.containsMatchIn(smsBody) ->
                txn(TransactionType.EXPENSE, sentFromTo.find(smsBody)!!.groupValues[1])
            lower.startsWith("sent rs") && sentToFrom.containsMatchIn(smsBody) ->
                txn(TransactionType.EXPENSE, sentToFrom.find(smsBody)!!.groupValues[1])
            sentTo.containsMatchIn(smsBody) -> {
                val party = PaytmText.cleanParty(sentTo.find(smsBody)!!.groupValues[1])
                // "sent to State Bank Of I - 1234 from your a/c": a transfer to a bank account (maybe your own).
                val bank = toBankAccount.find(party)
                if (bank != null && !party.contains('@')) {
                    txn(TransactionType.EXPENSE, "${bank.groupValues[1].trim()} XX${bank.groupValues[2]}", toAccount = bank.groupValues[2])
                } else txn(TransactionType.EXPENSE, party)
            }
            paidVia.containsMatchIn(smsBody) -> {
                val to = paidVia.find(smsBody)!!.groupValues[1]
                val toWallet = lower.contains("to wallet") || to.contains("add money", ignoreCase = true)
                if (toWallet) txn(TransactionType.EXPENSE, "Paytm Wallet", KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP), toAccount = "Paytm Wallet")
                else txn(TransactionType.EXPENSE, to.removeSuffix(" to Wallet"))
            }
            paidAt.containsMatchIn(smsBody) -> txn(TransactionType.EXPENSE, paidAt.find(smsBody)!!.groupValues[1])
            receivedFrom.containsMatchIn(smsBody) -> txn(TransactionType.INCOME, receivedFrom.find(smsBody)!!.groupValues[1])
            receivedInFrom.containsMatchIn(smsBody) -> {
                val from = receivedInFrom.find(smsBody)!!.groupValues[1]
                // "... from One97 Communications Limited": a Paytm for Business settlement.
                txn(TransactionType.INCOME, if (from.contains("communications limited", ignoreCase = true)) "Paytm settlement" else from)
            }
            else -> null
        }
    }
}

/** Paytm app / wallet SMS (senders like `XX-IPAYTM`). Payments made through Paytm UPI are left to the bank's SMS. */
class PaytmWalletParser : BankParser() {

    override fun getBankName(): String = "Paytm Wallet"

    override fun canHandle(sender: String): Boolean = sender.uppercase().contains("IPAYTM")

    private val paidFromWallet = Regex("""(?i)paid\s+Rs\.?\s?[0-9,.]+\s+to\s+(.+?)\s+from\s+paytm\s+balance""")
    private val loaded = Regex("""(?i)transferred\s+to\s+paytm\s+wallet""")

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        if (PaytmText.NOT_A_TXN.containsMatchIn(smsBody)) return null
        val amount = PaytmText.money(PaytmText.AMOUNT, smsBody) ?: return null
        val balance = PaytmText.money(PaytmText.BALANCE, smsBody)
        fun txn(type: TransactionType, merchant: String, hint: KindHint? = null) = ParsedTransaction(
            amount = amount, type = type, merchant = PaytmText.cleanParty(merchant).removeSuffix("...").trim(),
            reference = null, accountLast4 = null, balance = balance, smsBody = smsBody, sender = sender,
            timestamp = timestamp, bankName = getBankName(), kindHint = hint?.encode(),
        )
        return when {
            paidFromWallet.containsMatchIn(smsBody) -> txn(TransactionType.EXPENSE, paidFromWallet.find(smsBody)!!.groupValues[1])
            loaded.containsMatchIn(smsBody) -> txn(TransactionType.INCOME, "Paytm Wallet top-up", KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP))
            else -> null
        }
    }
}
