package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal
import java.time.LocalDate

/**
 * Credit-card statement from PDF text (Axis layout first; HDFC/ICICI/SBI Card use the same idea):
 * rows `DD/MM/YYYY  DESCRIPTION  [category]  AMOUNT Dr|Cr`, plus a summary block with total due, minimum due,
 * statement period and payment due date (labels on one line, values on the next, or label: value).
 */
class CardTextParser : StatementParser {
    override val id = "card-pdf"

    override fun canParse(input: StatementInput): Boolean {
        val t = (input as? StatementInput.Text)?.text ?: return false
        return Regex("""(?i)(?:total|minimum)\s+(?:payment|amount)\s+due""").containsMatchIn(t) &&
            Regex("""(?i)credit\s*card|card\s*(?:no|number)""").containsMatchIn(t)
    }

    private val AMOUNT_AT_END = Regex("""(?:(?:₹|Rs\.?|INR)\s*)?([+-])?\s*(\d{1,3}(?:,\d{2,3})*|\d+)\.(\d{2})\s*(Dr|Cr|CR|DR|C|D)?\.?\s*$""")

    override fun parse(input: StatementInput): Statement? {
        val text = (input as? StatementInput.Text)?.text ?: return null
        val lines = text.lines().map { it.trim() }.filter { it.isNotBlank() }
        val summary = summary(lines)

        val rows = mutableListOf<StatementLine>()
        var skipped = 0
        var pending: String? = null   // dated line whose amount sits on a following line
        fun emit(line: String) {
            val dateTok = StatementText.LEADING_DATE.find(line)?.groupValues?.get(1) ?: return
            val date = StatementText.parseDate(dateTok, defaultYear = summary.statementDate?.year) ?: run { skipped++; return }
            // Rows can carry a second amount column (cashback / reward); the first suffixed amount is the transaction.
            val suffixed = Regex("""([+-])?\s*(\d{1,3}(?:,\d{2,3})*|\d+)\.(\d{2})\s*(Dr|Cr|CR|DR)\b""").findAll(line).toList()
            val m = (if (suffixed.size >= 2) suffixed.first() else null) ?: AMOUNT_AT_END.find(line) ?: run { skipped++; return }
            val amount = StatementText.money(m.groupValues[2], m.groupValues[3])
            val credit = m.groupValues[4].startsWith("C", ignoreCase = true) || m.groupValues[1] == "+" ||
                (m.groupValues[4].isEmpty() && m.groupValues[1].isEmpty() && Regex("""(?i)payment\s*received|thank\s*you|refund|reversal""").containsMatchIn(line))
            val dir = if (credit) Direction.CREDIT else Direction.DEBIT
            var desc = line.substring(0, m.range.first).replaceFirst(dateTok, "")
            desc = StatementText.ANY_DATE.replace(desc, " ")
            desc = desc.replace(Regex("""\s\d{1,6}\s*$"""), " ") // reward-points column
            desc = StatementText.squash(desc).replace(CATEGORY_AT_END, "").trim()
            if (desc.isBlank() || isSummaryRow(desc)) return
            val c = NarrationClassifier.classify(desc, dir, StatementKind.CARD)
            rows += StatementLine(
                dateTime = StatementText.atNoon(date), description = desc, amount = amount, direction = dir,
                reference = c.reference, merchant = c.merchant, kindHint = c.hint,
            )
        }
        for (line in lines) {
            val dated = StatementText.LEADING_DATE.containsMatchIn(line) && !Regex("""(?i)due\s*date|statement\s*(?:date|period)""").containsMatchIn(line)
            when {
                dated && AMOUNT_AT_END.containsMatchIn(line) -> { pending = null; emit(line) }
                dated -> pending = line
                pending != null && AMOUNT_AT_END.containsMatchIn(line) -> { emit("$pending $line"); pending = null }
                pending != null -> pending = "$pending $line".takeIf { it.length < 300 }
            }
        }
        if (rows.isEmpty()) return null
        val warnings = buildList {
            if (skipped > 0) add("$skipped dated line(s) had no readable amount")
            balanceCheck(lines, rows)?.let { add(it) }
        }
        return Statement(
            source = id, kind = StatementKind.CARD,
            bankName = StatementText.detectBank(text), accountLast4 = StatementText.detectLast4(text, card = true),
            lines = rows, periodFrom = summary.period?.first, periodTo = summary.period?.second,
            totalDue = summary.totalDue, minDue = summary.minDue, statementDate = summary.statementDate ?: summary.period?.second,
            dueDate = summary.dueDate, creditLimit = summary.creditLimit,
            availableCredit = summary.availableCredit,
            warnings = warnings,
        )
    }

    /** Merchant-category column some issuers print before the amount (Axis: RESTAURANTS, DEPT STORES, MISC STORE…). */
    private val CATEGORY_AT_END = Regex(
        """\s+(?:RESTAURANTS?|DEPT\.?\s*STORES?|MISC\.?\s*STORES?|GROCERY(?:\s*STORES?)?|FOOD|FUEL|TRAVEL|AIRLINES?|HOTELS?|""" +
            """ENTERTAINMENT|UTILITIES|APPAREL|ELECTRONICS|MEDICAL|HEALTH(?:CARE)?|EDUCATION|JEWELL?ERY|TELECOM|INSURANCE|""" +
            """GOVERNMENT|AUTO\s*SERVICES?|RAILWAYS?|SERVICES|SHOPPING|LIFESTYLE|BILL\s*PAYMENTS?|OTHERS?)$""",
        RegexOption.IGNORE_CASE,
    )

    private fun isSummaryRow(desc: String) =
        Regex("""(?i)^(?:opening|previous)\s+balance|^total\b|^closing\s+balance|^(?:minimum|total)\s+(?:amount|payment)\s+due""").containsMatchIn(desc)

    data class Summary(
        val totalDue: BigDecimal?, val minDue: BigDecimal?, val dueDate: LocalDate?, val statementDate: LocalDate?,
        val period: Pair<LocalDate, LocalDate>?, val creditLimit: BigDecimal?, val availableCredit: BigDecimal? = null,
    )

    /**
     * "Previous Balance - Payments - Credits + Purchase + Cash Advance + Other Debit&Charges = Total Payment Due" and its
     * value row: the statement's own totals. Returns a warning when the parsed lines do not add up to them (a missed
     * or misread line), null when they match or the row is absent.
     */
    fun balanceCheck(lines: List<String>, rows: List<StatementLine>): String? {
        val i = lines.indexOfFirst { Regex("""(?i)previous\s+balance.{0,40}payments.{0,40}credits.{0,40}purchase""").containsMatchIn(it) }
        if (i < 0) return null
        val vals = MONEY_TOKEN.findAll(lines.getOrNull(i + 1).orEmpty()).map { StatementText.money(it.groupValues[1], it.groupValues[2]) }.toList()
        if (vals.size < 7) return null
        val (payments, credits) = vals[1] to vals[2]
        val debitsExpected = vals[3] + vals[4] + vals[5]
        val creditsExpected = payments + credits
        val debits = rows.filter { it.direction == Direction.DEBIT }.fold(BigDecimal.ZERO) { a, l -> a + l.amount }
        val creditsSeen = rows.filter { it.direction == Direction.CREDIT }.fold(BigDecimal.ZERO) { a, l -> a + l.amount }
        val problems = buildList {
            if (debits.compareTo(debitsExpected) != 0) add("purchases and charges add up to $debits, the statement says $debitsExpected")
            if (creditsSeen.compareTo(creditsExpected) != 0) add("payments and credits add up to $creditsSeen, the statement says $creditsExpected")
        }
        return if (problems.isEmpty()) null else "Lines don't match the statement totals: " + problems.joinToString("; ") + ". A line may be missing."
    }

    private val MONEY_TOKEN = Regex("""(?:₹|Rs\.?|INR)?\s*(\d{1,3}(?:,\d{2,3})*|\d+)\.(\d{2})""")

    private val LABELS = listOf(
        "total" to Regex("""(?i)total\s+(?:payment|amount)\s+due"""),
        "min" to Regex("""(?i)min(?:imum)?\.?\s+(?:payment|amount)\s+due"""),
        "limit" to Regex("""(?i)(?<!available\s)(?<!cash\s)credit\s+limit"""),
        "avail" to Regex("""(?i)available\s+credit\s+limit"""),
        "due" to Regex("""(?i)(?:payment\s+)?due\s+date"""),
        "stmt" to Regex("""(?i)statement\s+(?:generation\s+)?date"""),
        "period" to Regex("""(?i)statement\s+period|billing\s+period"""),
    )

    /** Summary values: "Label: value" on the same line, or a header line of labels with values in the next lines. */
    fun summary(lines: List<String>): Summary {
        val found = mutableMapOf<String, String>()
        for ((i, line) in lines.withIndex()) {
            val hits = LABELS.mapNotNull { (k, r) -> r.find(line)?.let { Triple(k, it.range.first, it.range.last) } }
                .filter { (k, _, _) -> k !in found }.sortedBy { it.second }
            if (hits.isEmpty()) continue
            // Same line: value right after the label.
            for ((k, _, end) in hits) {
                val after = line.substring(end + 1).let { rest -> hits.firstOrNull { it.second > end }?.let { rest.substring(0, (it.second - end - 1).coerceAtMost(rest.length)) } ?: rest }
                valueFor(k, after)?.let { found[k] = it }
            }
            // Value row(s) below a header of labels.
            val missing = hits.filter { it.first !in found }
            if (missing.isEmpty()) continue
            val below = lines.drop(i + 1).take(2).joinToString("  ")
            val moneyVals = MONEY_TOKEN.findAll(below).map { it.value }.toList()
            val periodVal = Regex("""(${StatementText.ANY_DATE.pattern})\s*(?:-|to|–)\s*(${StatementText.ANY_DATE.pattern})""", RegexOption.IGNORE_CASE).find(below)
            val belowNoPeriod = periodVal?.let { below.replace(it.value, " ") } ?: below
            val dateVals = StatementText.ANY_DATE.findAll(belowNoPeriod).map { it.value }.toList()
            var mi = 0; var di = 0
            for ((k, _, _) in hits) {
                when (k) {
                    "total", "min", "limit", "avail" -> moneyVals.getOrNull(mi++)?.let { if (k in missing.map { m -> m.first }) found[k] = it }
                    "period" -> periodVal?.let { if (k in missing.map { m -> m.first }) found[k] = it.value }
                    else -> dateVals.getOrNull(di++)?.let { if (k in missing.map { m -> m.first }) found[k] = it }
                }
            }
        }
        val period = found["period"]?.let { v ->
            val ds = StatementText.ANY_DATE.findAll(v).mapNotNull { StatementText.parseDate(it.value) }.toList()
            if (ds.size >= 2) ds[0] to ds[1] else null
        } ?: StatementText.detectPeriod(lines.joinToString("\n"))
        return Summary(
            totalDue = found["total"]?.let(StatementText::parseAmount),
            minDue = found["min"]?.let(StatementText::parseAmount),
            dueDate = found["due"]?.let { StatementText.parseDate(it) },
            statementDate = found["stmt"]?.let { StatementText.parseDate(it) },
            period = period,
            creditLimit = found["limit"]?.let(StatementText::parseAmount),
            availableCredit = found["avail"]?.let(StatementText::parseAmount),
        )
    }

    private fun valueFor(key: String, s: String): String? = when (key) {
        "total", "min", "limit", "avail" -> MONEY_TOKEN.find(s)?.value
        "period" -> Regex("""(${StatementText.ANY_DATE.pattern})\s*(?:-|to|–)\s*(${StatementText.ANY_DATE.pattern})""", RegexOption.IGNORE_CASE).find(s)?.value
        else -> StatementText.ANY_DATE.find(s)?.value
    }
}
