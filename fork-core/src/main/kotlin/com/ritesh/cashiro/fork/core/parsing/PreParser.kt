package com.ritesh.cashiro.fork.core.parsing

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParser
import com.ritesh.parser.core.bank.BankParserFactory
import java.math.BigDecimal

/**
 * A fork parser consulted before the upstream parsers (via `BankParserFactory.preParsers`).
 *
 * It either returns a [ParsedTransaction] carrying a `kindHint`, or `null` to pass the message through
 * to the upstream parsers unchanged. When an upstream parser already understands the message, the
 * pre-parser starts from that result and only refines kind/type; otherwise it extracts the basics itself.
 */
abstract class PreParser : BankParser() {

    /** Ordered rules; the first rule that matches wins. */
    protected abstract val rules: List<KindRule>

    /** Cheap gate: senders this pre-parser looks at. */
    abstract override fun canHandle(sender: String): Boolean

    override fun parse(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? =
        safely { parseUnsafe(smsBody, sender, timestamp) }

    private fun parseUnsafe(smsBody: String, sender: String, timestamp: Long): ParsedTransaction? {
        val lower = smsBody.lowercase()
        val rule = rules.firstOrNull { it.matches(sender, lower) } ?: return null

        val builtIn = BankParserFactory.getBuiltInParsers(sender)
            .firstNotNullOfOrNull { runCatching { it.parse(smsBody, sender, timestamp) }.getOrNull() }

        if (builtIn != null) return rule.apply(builtIn, parsedUpstream = true)
        if (rule.ignore) return null // nothing upstream would save, nothing to suppress
        val base = fallbackParse(smsBody, sender, timestamp, rule) ?: return null
        return rule.apply(base, parsedUpstream = false)
    }

    /** Name of the institution, taken from the upstream parser for this sender when there is one. */
    override fun getBankName(): String = "Fork"

    private fun fallbackParse(smsBody: String, sender: String, timestamp: Long, rule: KindRule): ParsedTransaction? {
        val amount = GenericExtract.amount(smsBody) ?: return null
        val bankName = BankParserFactory.getParser(sender)?.getBankName() ?: GenericExtract.senderName(sender)
        return ParsedTransaction(
            amount = amount,
            type = rule.type ?: TransactionType.EXPENSE,
            merchant = rule.merchant?.invoke(smsBody),
            reference = GenericExtract.reference(smsBody),
            accountLast4 = GenericExtract.accountLast4(smsBody),
            balance = null,
            smsBody = smsBody,
            sender = sender,
            timestamp = timestamp,
            bankName = bankName,
            isFromCard = rule.isCard,
        )
    }
}

/**
 * One classification rule: sender + body patterns → kind hint and (optionally) an upstream type override.
 */
data class KindRule(
    val id: String,
    /** Null only for [ignore] rules. */
    val hint: KindHint?,
    /** All of these must be found in the lower-cased body. */
    val all: List<Regex>,
    /** At least one of these must be found (ignored when empty). */
    val any: List<Regex> = emptyList(),
    /** None of these may be found. */
    val none: List<Regex> = emptyList(),
    val senders: Regex? = null,
    /** Upstream direction/type to store; null keeps what the upstream parser decided. */
    val type: TransactionType? = null,
    /** Upstream types left untouched even when [type] is set (e.g. CRED's own TRANSFER). */
    val keepUpstreamTypes: Set<TransactionType> = emptySet(),
    /** Marks the SMS as not-a-transaction: the app drops it before insert. */
    val ignore: Boolean = false,
    val isCard: Boolean = false,
    val merchant: ((String) -> String?)? = null,
) {
    fun matches(sender: String, lowerBody: String): Boolean {
        if (senders != null && !senders.containsMatchIn(sender.uppercase())) return false
        if (!all.all { it.containsMatchIn(lowerBody) }) return false
        if (any.isNotEmpty() && any.none { it.containsMatchIn(lowerBody) }) return false
        return none.none { it.containsMatchIn(lowerBody) }
    }

    init {
        require(ignore || hint != null) { "rule $id needs a hint" }
    }

    @Suppress("UNUSED_PARAMETER")
    fun apply(base: ParsedTransaction, parsedUpstream: Boolean): ParsedTransaction {
        if (ignore) return base.copy(kindHint = KindHint.IGNORE)
        return base.copy(
            type = if (type == null || base.type in keepUpstreamTypes) base.type else type,
            merchant = merchant?.invoke(base.smsBody) ?: base.merchant,
            accountLast4 = base.accountLast4 ?: GenericExtract.accountLast4(base.smsBody),
            isFromCard = base.isFromCard || isCard,
            kindHint = hint!!.encode(),
        )
    }
}

/** Whole-word, case-insensitive pattern on an already lower-cased body. */
internal fun word(vararg alternatives: String): Regex =
    Regex("(?<![a-z0-9])(?:" + alternatives.joinToString("|") { alt ->
        alt.trim().split(Regex("\\s+")).joinToString("\\s+") { Regex.escape(it) }
    } + ")(?![a-z0-9])")

/** Raw regex on the lower-cased body. */
internal fun rx(pattern: String): Regex = Regex(pattern)

/** Minimal extraction used only when no upstream parser accepted the message. */
internal object GenericExtract {
    private val amountRx = Regex("""(?i)(?:rs\.?|inr|₹)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    private val acctRx = Regex("""(?i)(?:a/c|acct|account|card)\s*(?:no\.?\s*)?(?:ending\s*(?:with|in)?\s*)?[x*\s]*[0-9]*([0-9]{4})(?![0-9])""")
    private val refRx = Regex("""(?i)(?:utr|rrn|ref(?:erence)?(?:\s*no)?|upi\s*ref)\s*[:.\-#]?\s*([0-9]{8,22})""")

    fun amount(body: String): BigDecimal? =
        amountRx.find(body)?.groupValues?.get(1)?.replace(",", "")?.toBigDecimalOrNull()

    fun accountLast4(body: String): String? = acctRx.find(body)?.groupValues?.get(1)

    fun reference(body: String): String? = refRx.find(body)?.groupValues?.get(1)

    fun senderName(sender: String): String =
        sender.uppercase().split('-').let { if (it.size >= 2) it[1] else it[0] }
}

/**
 * Runs a fork parser so that one odd message can never crash an inbox scan: any error (including a regex
 * StackOverflowError on a very long body) means "not parsed". Real out-of-memory errors still propagate.
 */
internal inline fun safely(block: () -> ParsedTransaction?): ParsedTransaction? =
    try {
        block()
    } catch (e: OutOfMemoryError) {
        throw e
    } catch (t: Throwable) {
        System.err.println("Cashiro K parser skipped a message: ${t.javaClass.simpleName}")
        null
    }
