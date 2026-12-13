package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParser
import java.math.BigDecimal

/**
 * A parsing rule the user taught from one example SMS: which part is the amount, which part (optionally) the
 * merchant and the account, and whether money went out or came in. Other SMS with the same wording then parse.
 */
data class TaughtRule(
    val id: Long,
    /** Sender core (e.g. "AXISBK"), matched against the sender with prefixes/suffixes stripped. */
    val senderKey: String,
    /** Regex built from the example with named groups `amount`, optionally `merchant`, `account`, `balance`. */
    val pattern: String,
    val type: TransactionType,
    val kind: TxnKind,
    val bankName: String,
    val ignore: Boolean = false,
) {
    private val regex by lazy { Regex(pattern, setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)) }

    fun matches(sender: String, body: String): MatchResult? =
        if (SmsSender.key(sender) != senderKey) null else regex.find(body.trim())
}

object SmsSender {
    /** "AX-AXISBK-S" / "JD-AXISBK" / "AXISBK" → "AXISBK"; phone numbers stay as they are. */
    fun key(sender: String): String {
        val parts = sender.uppercase().trim().split('-').filter { it.isNotBlank() }
        val core = when {
            parts.size >= 3 -> parts[1]
            parts.size == 2 -> if (parts[0].length == 2) parts[1] else parts[0]
            else -> parts.firstOrNull().orEmpty()
        }
        // Newer DLT headers without a dash: "BZPAYTMB" = 2-letter operator/circle + 6-letter header.
        return if (core.length == 8 && core.all { it.isLetter() } && parts.size == 1) core.substring(2) else core
    }
}

/** Builds a [TaughtRule] from an example and the spans the user marked. */
object RuleLearner {
    data class Span(val start: Int, val end: Int)

    private val NUMBER = Regex("""[0-9][0-9,]*(?:\.[0-9]+)?""")
    private val AMOUNT_PATTERN = """[0-9][0-9,]*(?:\.[0-9]{1,2})?"""

    /** Amounts in the text, as spans (for the "which one is the amount" chips). */
    fun amountSpans(body: String): List<Span> =
        Regex("""(?i)(?:rs\.?|inr|₹)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)|([0-9][0-9,]*\.[0-9]{2})""").findAll(body).map { m ->
            val g = m.groups[1] ?: m.groups[2]!!
            Span(g.range.first, g.range.last + 1)
        }.distinct().toList()

    /** Likely account / card numbers ("XX1234", "A/c *1234", "card ending 1234"). */
    fun accountSpans(body: String): List<Span> =
        Regex("""(?i)(?:a/c|acct|account|card)[^0-9]{0,15}?[x*]*([0-9]{4})(?![0-9])|[xX*]{2,}([0-9]{4})(?![0-9])""").findAll(body).map { m ->
            val g = m.groups[1] ?: m.groups[2]!!
            Span(g.range.first, g.range.last + 1)
        }.distinct().toList()

    fun learn(
        id: Long, sender: String, body: String, amount: Span, merchant: Span?, account: Span?,
        type: TransactionType, kind: TxnKind, bankName: String,
    ): TaughtRule {
        val text = body.trim()
        val offset = body.indexOf(text)
        val marks = listOfNotNull(
            amount.shift(-offset) to "amount",
            merchant?.shift(-offset)?.let { it to "merchant" },
            account?.shift(-offset)?.let { it to "account" },
        ).sortedBy { it.first.start }
        require(marks.zipWithNext().all { (a, b) -> a.first.end <= b.first.start }) { "marked parts overlap" }
        val sb = StringBuilder("^")
        var pos = 0
        for ((span, name) in marks) {
            sb.append(literal(text.substring(pos, span.start)))
            sb.append(
                when (name) {
                    "amount" -> "(?<amount>$AMOUNT_PATTERN)"
                    "account" -> "(?<account>[0-9]{4})"
                    else -> "(?<merchant>.+?)"
                }
            )
            pos = span.end
        }
        sb.append(literal(text.substring(pos)))
        sb.append("$")
        return TaughtRule(id, SmsSender.key(sender), sb.toString(), type, kind, bankName)
    }

    /** A rule that marks matching SMS as "not a transaction". */
    fun ignore(id: Long, sender: String, body: String, bankName: String): TaughtRule =
        TaughtRule(id, SmsSender.key(sender), "^" + literal(body.trim()) + "$", TransactionType.EXPENSE, TxnKind.EXPENSE, bankName, ignore = true)

    /**
     * Literal text between marked parts, generalised: numbers become "any number", runs of whitespace match any
     * whitespace, and everything else must match as written (case-insensitive).
     */
    private fun literal(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val num = NUMBER.matchAt(s, i)
            when {
                s[i].isWhitespace() -> {
                    while (i < s.length && s[i].isWhitespace()) i++
                    out.append("\\s+")
                }
                num != null -> { out.append("[0-9X*,.:/-]+"); i = num.range.last + 1 }
                // Masked digits ("XX1234", "XXXXXX") vary in count between messages.
                s[i] == 'X' && i + 1 < s.length && (s[i + 1] == 'X' || s[i + 1].isDigit()) -> {
                    while (i < s.length && s[i] == 'X') i++
                    out.append("X*")
                }
                else -> { val c = s[i]; out.append(if (c in SPECIAL) "\\$c" else c.toString()); i++ }
            }
        }
        return out.toString()
    }

    private const val SPECIAL = "\\^$.|?*+()[]{}/-#&~"

    private fun Span.shift(by: Int) = Span(start + by, end + by)
}

/**
 * Parser for the user's taught rules; installed first in the pre-parser list so a taught rule wins.
 * [rules] is replaced by the app whenever rules change.
 */
class TaughtRulesParser : BankParser() {
    @Volatile var rules: List<TaughtRule> = emptyList()

    override fun getBankName(): String = "Taught rule"

    override fun canHandle(sender: String): Boolean {
        val key = SmsSender.key(sender)
        return rules.any { it.senderKey == key }
    }

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        for (rule in rules) {
            val m = rule.matches(sender, smsBody) ?: continue
            val amount = m.groups["amount"]?.value?.replace(",", "")?.toBigDecimalOrNull() ?: continue
            val base = ParsedTransaction(
                amount = amount, type = rule.type,
                merchant = runCatching { m.groups["merchant"]?.value?.trim() }.getOrNull(),
                reference = GenericExtract.reference(smsBody),
                accountLast4 = runCatching { m.groups["account"]?.value }.getOrNull(),
                balance = null, smsBody = smsBody, sender = sender, timestamp = timestamp, bankName = rule.bankName,
                kindHint = if (rule.ignore) KindHint.IGNORE else KindHint(rule.kind).encode(),
            )
            if (rule.ignore || amount > BigDecimal.ZERO) return base
        }
        return null
    }
}
