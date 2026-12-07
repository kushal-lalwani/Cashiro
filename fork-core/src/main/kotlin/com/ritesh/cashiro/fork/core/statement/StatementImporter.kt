package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.parser.core.ParsedTransaction
import com.ritesh.parser.core.TransactionType
import java.math.BigDecimal
import java.time.Duration
import java.time.ZoneId
import kotlin.math.abs

/**
 * Pure statement-import pipeline: detect format → parse → match against transactions already in the app
 * (usually from SMS) → build the rows to insert. The app inserts through upstream's normal save path, then runs the
 * fork batch pass, so imported rows get transfers, card payments, refunds, IPO/SIP and review items like SMS rows.
 */
object StatementImporter {

    val PARSERS: List<StatementParser> = listOf(CardTextParser(), GPayTextParser(), PaytmTextParser(), BankTextParser(), TableParser())

    fun parse(input: StatementInput, ownNames: List<String> = emptyList()): Statement {
        val parser = PARSERS.firstOrNull { it.canParse(input) }
            ?: throw StatementParseException("This file doesn't look like a supported statement (bank, credit card, Paytm or GPay)")
        val statement = parser.parse(input) ?: throw StatementParseException("No transactions found in this statement")
        return StatementRefine.refine(statement, ownNames)
    }

    /** Where each statement account should be booked in the app ("bank|last4" → target bank + last4). */
    data class Target(val bankName: String, val last4: String)

    sealed interface Match {
        data object New : Match
        data class Duplicate(val txnId: Long, val byReference: Boolean) : Match
        data class Ambiguous(val txnIds: List<Long>) : Match
    }

    data class PlannedLine(val index: Int, val line: StatementLine, val target: Target?, val match: Match)

    fun sourceKey(statement: Statement, line: StatementLine): String =
        LedgerTxn.accountKey(line.bankName ?: statement.bankName, line.accountLast4 ?: statement.accountLast4)

    /**
     * Matches every line against [existing] rows. One existing row absorbs at most one line, and lines of the same
     * file never absorb each other (two ₹20 teas on one day are two transactions).
     */
    fun plan(statement: Statement, targets: Map<String, Target>, existing: List<LedgerTxn>): List<PlannedLine> {
        val dayTolerance = if (statement.kind == StatementKind.CARD) 4L else 1L
        val used = mutableSetOf<Long>()
        val pool = existing.filter { it.upstreamType != "BALANCE_UPDATE" }
        val indexed = statement.lines.withIndex().sortedBy { it.value.dateTime }
        val out = arrayOfNulls<PlannedLine>(statement.lines.size)
        for ((i, line) in indexed) {
            val target = targets[sourceKey(statement, line)]
            val candidates = pool.filter { t ->
                t.id !in used && t.amount.compareTo(line.amount) == 0 && t.direction == line.direction &&
                    accountCompatible(t, target, line)
            }
            val byRef = line.reference?.let { ref -> candidates.filter { sameRef(it.reference, ref) && days(it, line) <= 7 } }.orEmpty()
            val inWindow = candidates.filter { days(it, line) <= dayTolerance && (it.accountLast4 != null || sameRef(it.reference, line.reference)) }
            val match = when {
                byRef.size == 1 -> Match.Duplicate(byRef[0].id, true)
                inWindow.size == 1 -> Match.Duplicate(inWindow[0].id, false)
                inWindow.size > 1 -> {
                    // Prefer the single closest-in-time row when the statement has a time.
                    val sorted = inWindow.sortedBy { minutes(it, line) }
                    if (!line.dateOnly && minutes(sorted[0], line) <= 30 && minutes(sorted[1], line) > 30) Match.Duplicate(sorted[0].id, false)
                    else Match.Ambiguous(sorted.map { it.id })
                }
                else -> Match.New
            }
            if (match is Match.Duplicate) used += match.txnId
            out[i] = PlannedLine(i, line, target, match)
        }
        return out.filterNotNull()
    }

    private fun accountCompatible(t: LedgerTxn, target: Target?, line: StatementLine): Boolean {
        if (target == null) return t.accountLast4 == null
        val last4 = t.accountLast4 ?: return sameRef(t.reference, line.reference)
        val sameDigits = last4 == target.last4 || (target.last4.length < 4 && last4.endsWith(target.last4)) || (last4.length < 4 && target.last4.endsWith(last4))
        if (!sameDigits) return false
        val a = t.bankName?.firstWord() ?: return true
        val b = target.bankName.firstWord()
        return a.equals(b, true) || a.startsWith(b, true) || b.startsWith(a, true)
    }

    private fun String.firstWord() = trim().split(Regex("""\s+""")).first()

    private fun sameRef(a: String?, b: String?): Boolean {
        if (a.isNullOrBlank() || b.isNullOrBlank()) return false
        val x = a.filter(Char::isLetterOrDigit); val y = b.filter(Char::isLetterOrDigit)
        return x.length >= 6 && (x == y || (x.length >= 10 && y.endsWith(x)) || (y.length >= 10 && x.endsWith(y)))
    }

    private fun days(t: LedgerTxn, l: StatementLine) = abs(Duration.between(t.dateTime.toLocalDate().atStartOfDay(), l.dateTime.toLocalDate().atStartOfDay()).toDays())
    private fun minutes(t: LedgerTxn, l: StatementLine) = abs(Duration.between(t.dateTime, l.dateTime).toMinutes())

    const val SENDER_PREFIX = "STATEMENT"

    /**
     * Upstream row for a new line. The text body is stable for the same statement line, so importing the same file
     * twice is a no-op (upstream dedupes by hash). [occurrence] separates identical lines in one file.
     */
    fun toParsed(statement: Statement, line: StatementLine, target: Target, occurrence: Int, zone: ZoneId = ZoneId.systemDefault()): ParsedTransaction {
        val card = statement.kind == StatementKind.CARD
        val type = when {
            card && line.direction == Direction.DEBIT -> TransactionType.CREDIT
            line.direction == Direction.CREDIT -> TransactionType.INCOME
            else -> TransactionType.EXPENSE
        }
        val body = buildString {
            append("Statement import (").append(statement.source).append(")\n")
            append(line.dateTime.toLocalDate()).append("  ").append(line.description).append('\n')
            append(if (line.direction == Direction.DEBIT) "Debit " else "Credit ").append("Rs.").append(line.amount.toPlainString())
            append("  ").append(target.bankName).append(" ").append(target.last4)
            line.reference?.let { append("\nRef ").append(it) }
            if (occurrence > 0) append("\n#").append(occurrence + 1)
        }
        return ParsedTransaction(
            amount = line.amount,
            type = type,
            merchant = line.merchant ?: line.description.take(48),
            reference = line.reference,
            accountLast4 = target.last4,
            balance = null,
            smsBody = body,
            sender = "$SENDER_PREFIX-${statement.source.uppercase()}",
            timestamp = line.dateTime.atZone(zone).toInstant().toEpochMilli(),
            bankName = target.bankName,
            isFromCard = card,
            kindHint = line.kindHint,
        )
    }

    /** Occurrence index of each line among identical (date, description, amount, direction) lines of the file. */
    fun occurrences(lines: List<StatementLine>): IntArray {
        val seen = mutableMapOf<String, Int>()
        return IntArray(lines.size) { i ->
            val l = lines[i]
            val k = "${l.dateTime}|${l.description}|${l.amount}|${l.direction}"
            val n = seen.getOrDefault(k, 0); seen[k] = n + 1; n
        }
    }

    /** True when a merchant name from SMS is a raw rail string worth replacing with the statement's clean name. */
    fun looksRaw(merchant: String?): Boolean {
        if (merchant.isNullOrBlank()) return true
        val m = merchant.trim()
        return m.startsWith("Unknown", true) || m.contains('@') || Regex("""\d{6,}""").containsMatchIn(m) ||
            Regex("""(?i)^(?:upi|neft|imps|rtgs|transfer|vpa)\b""").containsMatchIn(m) || m.length <= 2
    }

    data class Summary(val new: Int, val duplicates: Int, val ambiguous: Int, val debit: BigDecimal, val credit: BigDecimal)

    fun summarize(plan: List<PlannedLine>) = Summary(
        new = plan.count { it.match is Match.New },
        duplicates = plan.count { it.match is Match.Duplicate },
        ambiguous = plan.count { it.match is Match.Ambiguous },
        debit = plan.filter { it.line.direction == Direction.DEBIT }.fold(BigDecimal.ZERO) { a, p -> a + p.line.amount },
        credit = plan.filter { it.line.direction == Direction.CREDIT }.fold(BigDecimal.ZERO) { a, p -> a + p.line.amount },
    )
}
