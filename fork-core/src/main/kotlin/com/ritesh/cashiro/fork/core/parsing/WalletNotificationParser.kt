package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParser

/** Payment-app notifications the fork can read (sender alias = "NOTIF_<APP>"). Off unless the user turns it on. */
object WalletApps {
    /** Android package → sender alias. */
    val PACKAGES = mapOf(
        "in.amazon.mShop.android.shopping" to "NOTIF_AMAZONPAY",
        "net.one97.paytm" to "NOTIF_PAYTM",
        "com.dreamplug.androidapp" to "NOTIF_CRED",
        "com.phonepe.app" to "NOTIF_PHONEPE",
        "com.google.android.apps.nbu.paisa.user" to "NOTIF_GPAY",
    )
    val NAMES = mapOf(
        "NOTIF_AMAZONPAY" to "Amazon Pay", "NOTIF_PAYTM" to "Paytm", "NOTIF_CRED" to "CRED",
        "NOTIF_PHONEPE" to "PhonePe", "NOTIF_GPAY" to "Google Pay",
    )

    fun isNotification(sender: String?): Boolean = sender?.startsWith("NOTIF_") == true
}

/**
 * Reads "₹250 paid to Tea Stall", "You received ₹500 from Ravi", "Payment of ₹99 using Amazon Pay balance
 * successful" and similar. Money spent from the app's own wallet is booked on that wallet; a payment from a bank
 * account through the app is kept without an account (the bank SMS, when it comes, is the record and the app
 * drops the duplicate).
 */
class WalletNotificationParser : BankParser() {
    override fun getBankName(): String = "Wallet app"
    override fun canHandle(sender: String): Boolean = WalletApps.isNotification(sender)

    private val amount = Regex("""(?:₹|Rs\.?|INR)\s?([0-9][0-9,]*(?:\.[0-9]{1,2})?)""", RegexOption.IGNORE_CASE)
    private val out = Regex("""(?i)\b(?:paid|sent|payment\s+of|debited|spent|purchase\s+of|transferred)\b""")
    private val inn = Regex("""(?i)\b(?:received|credited|got|added\s+to\s+your)\b""")
    private val to = Regex("""(?i)\b(?:to|at)\s+([A-Za-z0-9][A-Za-z0-9 &.'@_-]{1,40}?)(?=\s+(?:using|via|from|on|with|is|was|successful|for)\b|[.!,]|$)""")
    private val from = Regex("""(?i)\bfrom\s+([A-Za-z0-9][A-Za-z0-9 &.'@_-]{1,40}?)(?=\s+(?:on|via|in|to|is|was)\b|[.!,]|$)""")
    private val walletFunded = Regex("""(?i)amazon\s*pay\s*balance|apay\s*balance|paytm\s*wallet|paytm\s*balance|wallet\s*balance|from\s+(?:your\s+)?wallet""")
    private val noise = Regex(
        """(?i)\boffer\b|cashback\s+up\s*to|\bwin\b|requested|request\s+from|remind|\bdue\b|failed|declined|pending|""" +
            """processing|will\s+be|scratch\s*card|reward|coupon|apply|\bloan\b|bill\s+(?:is\s+)?generated|otp"""
    )

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        if (noise.containsMatchIn(smsBody)) return null
        val amt = amount.find(smsBody)?.groupValues?.get(1)?.replace(",", "")?.toBigDecimalOrNull() ?: return null
        val isOut = out.containsMatchIn(smsBody)
        val isIn = inn.containsMatchIn(smsBody) && !isOut
        if (!isOut && !isIn) return null
        val app = WalletApps.NAMES[sender] ?: sender.removePrefix("NOTIF_")
        val wallet = walletFunded.containsMatchIn(smsBody)
        val party = (if (isOut) to.find(smsBody) else from.find(smsBody))?.groupValues?.get(1)?.trim()
            ?.takeUnless { walletFunded.containsMatchIn(it) }
        val topUp = isIn && Regex("""(?i)added\s+to\s+your\s+(?:amazon\s*pay|paytm)?\s*(?:wallet|balance)""").containsMatchIn(smsBody)
        return ParsedTransaction(
            amount = amt,
            type = if (isOut) TransactionType.EXPENSE else TransactionType.INCOME,
            merchant = party,
            reference = GenericExtract.reference(smsBody),
            accountLast4 = null,
            balance = null,
            smsBody = smsBody, sender = sender, timestamp = timestamp,
            bankName = if (wallet || topUp) "$app wallet" else "$app (UPI)",
            kindHint = if (topUp) KindHint(TxnKind.TRANSFER, KindTag.WALLET_TOPUP).encode() else null,
        )
    }
}
