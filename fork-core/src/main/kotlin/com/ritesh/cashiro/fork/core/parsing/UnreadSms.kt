package com.ritesh.cashiro.fork.core.parsing

/**
 * Decides whether an SMS that produced no transaction is worth showing in "Couldn't read": it mentions an amount
 * and money moving, and is not an OTP, a promotion, a collect request or a reminder.
 */
object UnreadSms {
    private val AMOUNT = Regex("""(?i)(?:rs\.?|inr|₹)\s*[0-9]""")
    private val MOVED = Regex("""(?i)\b(?:debited|credited|spent|paid|sent|received|withdrawn|deducted|refund(?:ed)?|reversed|transferred|purchase|txn|transaction)\b""")
    private val NOISE = Regex(
        """(?i)\bOTP\b|one[\s-]?time\s+password|verification\s+code|\bwill\s+be\s+(?:debited|credited)|requested\s+money|requesting\s+payment|""" +
            """collect\s+request|\boffer\b|cashback\s+up\s*to|apply\s+now|\bwin\b|bonus|reward\s+points|\bloan\s+offer|pre-?approved|""" +
            """\bis\s+due\b|txn\.?\s+limit|transaction\s+limit|due\s+date|minimum\s+amount\s+due|statement\s+(?:is\s+)?generated|has\s+failed|unsuccessful"""
    )

    private val NONZERO = Regex("""(?i)(?:rs\.?|inr|₹)\s*0*[1-9]""")

    fun looksFinancial(body: String): Boolean =
        AMOUNT.containsMatchIn(body) && NONZERO.containsMatchIn(body) && MOVED.containsMatchIn(body) && !NOISE.containsMatchIn(body)
}
