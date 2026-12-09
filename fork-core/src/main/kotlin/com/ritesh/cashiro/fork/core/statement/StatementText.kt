package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.Year
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.temporal.ChronoField
import java.util.Locale

/** Date / amount / account helpers shared by the statement parsers. */
object StatementText {
    /** Shown when a PDF has no text layer, e.g. one printed or "saved as PDF" from a viewer to drop its password. */
    const val PICTURE_PDF =
        "This PDF is a picture (printed or scanned), so there is no text to read. Use the original PDF from the bank's " +
            "email: Cashiro K opens it with your password."

    /** True when extracted PDF text is (almost) empty: the pages are images. */
    fun looksLikePicture(text: String): Boolean = text.count { it.isLetter() } < 40


    private const val MON = "(?:Jan|Feb|Mar|Apr|May|Jun|Jul|Aug|Sep|Sept|Oct|Nov|Dec)[a-z]*"

    /** Date token at the start of a line (numeric or with month name, optional year). */
    val LEADING_DATE = Regex(
        """^\s*(\d{1,2}[-/.]\d{1,2}[-/.]\d{2,4}|\d{4}-\d{2}-\d{2}|\d{1,2}[-\s]$MON[-\s,']*\d{2,4}|\d{1,2}\s+$MON\b)""",
        RegexOption.IGNORE_CASE,
    )
    val ANY_DATE = Regex(
        """\b(\d{1,2}[-/.]\d{1,2}[-/.]\d{2,4}|\d{4}-\d{2}-\d{2}|\d{1,2}[-\s]$MON[-\s,']*\d{2,4})\b""",
        RegexOption.IGNORE_CASE,
    )
    val TIME = Regex("""\b(\d{1,2}):(\d{2})(?::(\d{2}))?\s*([AaPp][Mm])?\b""")

    /** Money with exactly two decimals, Indian or western grouping (statement columns always print paise). */
    val MONEY = Regex("""(?<![\d.])(\d{1,3}(?:,\d{2,3})*|\d+)\.(\d{2})(?![\d])""")

    private val NUMERIC_PATTERNS = listOf("d-M-yyyy", "d/M/yyyy", "d.M.yyyy", "d-M-yy", "d/M/yy", "d.M.yy", "yyyy-M-d")
        .map { DateTimeFormatter.ofPattern(it, Locale.ENGLISH) }

    private fun named(pattern: String): DateTimeFormatter = DateTimeFormatterBuilder()
        .parseCaseInsensitive().appendPattern(pattern).toFormatter(Locale.ENGLISH)

    private val NAMED_PATTERNS = listOf("d MMM yyyy", "d MMMM yyyy", "d MMM yy", "d MMMM yy").map(::named)

    /**
     * Parses a date token. [defaultYear] fills in dates printed without a year ("05 Apr"); such a date in the
     * future relative to [today] is moved to the previous year.
     */
    fun parseDate(token: String, defaultYear: Int? = null, today: LocalDate = LocalDate.now()): LocalDate? {
        val t = token.trim().trimEnd(',')
        if (t.isEmpty()) return null
        if (t[0].isDigit() && t.none { it.isLetter() }) {
            for (f in NUMERIC_PATTERNS) runCatching { return LocalDate.parse(t, f) }
            return null
        }
        // Month-name forms: normalise separators ("05-Apr-2024", "05 Apr'24", "Apr 5, 2024" not supported).
        val norm = t.replace(Regex("""[-,']+"""), " ").replace(Regex("""\s+"""), " ").trim()
            .replace(Regex("""(?i)\bSept\b"""), "Sep")
        for (f in NAMED_PATTERNS) runCatching { return LocalDate.parse(norm, f) }
        // No year.
        val m = Regex("""^(\d{1,2}) ([A-Za-z]{3})""").find(norm) ?: return null
        val year = defaultYear ?: today.year
        val partial = runCatching {
            DateTimeFormatterBuilder().parseCaseInsensitive().appendPattern("d MMM")
                .parseDefaulting(ChronoField.YEAR, year.toLong()).toFormatter(Locale.ENGLISH)
                .let { LocalDate.parse("${m.groupValues[1]} ${m.groupValues[2]}", it) }
        }.getOrNull() ?: return null
        return if (defaultYear == null && partial.isAfter(today)) partial.minusYears(1) else partial
    }

    fun parseTime(text: String): LocalTime? {
        val m = TIME.find(text) ?: return null
        var h = m.groupValues[1].toInt()
        val min = m.groupValues[2].toInt()
        val ampm = m.groupValues[4].uppercase()
        if (ampm == "PM" && h < 12) h += 12
        if (ampm == "AM" && h == 12) h = 0
        if (h > 23 || min > 59) return null
        return LocalTime.of(h, min)
    }

    fun atNoon(date: LocalDate): LocalDateTime = date.atTime(12, 0)

    /** Parses "1,23,456.78", "Rs. 250", "₹250", "INR 1,000.5", "(250.00)", "-250". Null if no number. */
    fun parseAmount(raw: String?): BigDecimal? {
        if (raw.isNullOrBlank()) return null
        val cleaned = raw.replace(Regex("""(?i)rs\.?|inr|₹|\s"""), "").replace(",", "")
        val m = Regex("""-?\d+(?:\.\d+)?""").find(cleaned) ?: return null
        return m.value.toBigDecimalOrNull()?.abs()
    }

    fun isNegative(raw: String): Boolean {
        val t = raw.trim()
        return t.startsWith("-") || (t.startsWith("(") && t.endsWith(")")) || Regex("""(?i)\bdr\.?$""").containsMatchIn(t)
    }

    fun money(groupWhole: String, groupPaise: String): BigDecimal = BigDecimal("${groupWhole.replace(",", "")}.$groupPaise")

    private val KNOWN_BANKS = listOf(
        "Axis Bank", "HDFC Bank", "ICICI Bank", "State Bank of India", "SBI", "Kotak Mahindra Bank", "Kotak",
        "IDFC First Bank", "IDFC FIRST", "Yes Bank", "IndusInd Bank", "Bank of Baroda", "Punjab National Bank",
        "Canara Bank", "Union Bank of India", "AU Small Finance Bank", "Federal Bank", "RBL Bank",
        "Standard Chartered", "HSBC", "Bank of India", "Indian Bank", "Central Bank of India", "IDBI Bank",
        "Paytm Payments Bank", "Airtel Payments Bank", "Fi", "Jupiter", "OneCard", "Slice",
    )

    /** First known bank name mentioned in [text] (normalised to the names upstream's SMS parsers use). */
    fun detectBank(text: String): String? = bankFromIfsc(text.take(4000)) ?: findBank(text.take(4000))?.first

    private val IFSC_BANKS = mapOf(
        "UTIB" to "Axis Bank", "HDFC" to "HDFC Bank", "ICIC" to "ICICI Bank", "SBIN" to "State Bank of India",
        "KKBK" to "Kotak Bank", "IDFB" to "IDFC First Bank", "YESB" to "Yes Bank", "INDB" to "IndusInd Bank",
        "BARB" to "Bank of Baroda", "PUNB" to "Punjab National Bank", "CNRB" to "Canara Bank", "UBIN" to "Union Bank of India",
        "AUBL" to "AU Small Finance Bank", "FDRL" to "Federal Bank", "RATN" to "RBL Bank", "SCBL" to "Standard Chartered",
        "HSBC" to "HSBC", "BKID" to "Bank of India", "IDIB" to "Indian Bank", "CBIN" to "Central Bank of India",
        "IBKL" to "IDBI Bank", "PYTM" to "Paytm Payments Bank", "AIRP" to "Airtel Payments Bank",
    )

    /** The account's own bank from its IFSC code in the statement header (e.g. "IFSC Code :- UTIB0001234" → Axis). */
    fun bankFromIfsc(header: String): String? =
        Regex("""(?i)\bIFSC(?:\s*code)?\s*[:\-]*\s*([A-Z]{4})0[A-Z0-9]{6}\b""").find(header)
            ?.groupValues?.get(1)?.uppercase()?.let { IFSC_BANKS[it] }

    /** Known bank name in [text] with the range it occupies (earliest mention wins). */
    fun findBank(text: String): Pair<String, IntRange>? {
        val hit = KNOWN_BANKS
            .filter { it.length > 3 || it == "SBI" }
            .mapNotNull { b -> Regex("""\b${Regex.escape(b)}\b""", RegexOption.IGNORE_CASE).find(text)?.let { it.range to b } }
            .minWithOrNull(compareBy<Pair<IntRange, String>> { it.first.first }.thenByDescending { it.second.length }) ?: return null
        val name = when (hit.second) {
            "State Bank of India", "SBI" -> "State Bank of India"
            "Kotak Mahindra Bank", "Kotak" -> "Kotak Bank"
            "IDFC FIRST", "IDFC First Bank" -> "IDFC First Bank"
            else -> hit.second
        }
        return name to hit.first
    }

    /** Account holder's name from a "Name :- …" / "Customer Name: …" header line. */
    fun detectHolder(header: String): String? =
        Regex("""(?im)^\s*(?:customer\s*name|account\s*holder(?:\s*name)?|account\s*name|name)\s*[:\-]+\s*([A-Za-z][A-Za-z .]{2,59})\s*$""")
            .find(header.take(4000))?.groupValues?.get(1)?.trim()?.takeIf { it.split(Regex("""\s+""")).size >= 2 }

    /**
     * Fixes debit/credit using the running balance: a row whose balance moved by exactly its amount gets the
     * direction of that move (some banks, e.g. Axis CSV exports, label the DR/CR columns the other way round).
     * The first row has no previous balance; it follows the majority of the rows that could be checked.
     */
    fun directionsFromBalance(lines: List<StatementLine>): List<StatementLine> {
        if (lines.count { it.balance != null } < 2) return lines
        val decided = arrayOfNulls<Direction>(lines.size)
        var agree = 0; var flipped = 0
        for (i in 1 until lines.size) {
            val prev = lines[i - 1].balance ?: continue
            val cur = lines[i].balance ?: continue
            val l = lines[i]
            val dir = when {
                (prev - l.amount).compareTo(cur) == 0 -> Direction.DEBIT
                (prev + l.amount).compareTo(cur) == 0 -> Direction.CREDIT
                else -> continue
            }
            decided[i] = dir
            if (dir == l.direction) agree++ else flipped++
        }
        if (flipped == 0) return lines
        val majorityFlipped = flipped > agree
        return lines.mapIndexed { i, l ->
            val d = decided[i] ?: if (majorityFlipped) l.direction.opposite() else l.direction
            if (d == l.direction) l else l.copy(direction = d)
        }
    }

    private fun Direction.opposite() =
        if (this == Direction.DEBIT) Direction.CREDIT
        else Direction.DEBIT

    /** Last 4 digits of the account / card number printed in the header (masked or not). */
    fun detectLast4(text: String, card: Boolean): String? {
        val head = text.take(4000)
        val patterns = if (card) listOf(
            Regex("""(?i)card\s*(?:no|number|num)?\.?\s*[:\-]?\s*[0-9Xx*•\s]{6,}?([0-9]{4})\b"""),
            Regex("""\b[0-9Xx*•]{4}[\s-]?[Xx*•]{4}[\s-]?[Xx*•]{4}[\s-]?([0-9]{4})\b"""),
            Regex("""\b\d{4,6}[Xx*•]{4,8}(\d{4})\b"""),
        ) else listOf(
            Regex("""(?i)(?:a/?c|account)\s*(?:no|number|num)?\.?\s*[:\-]?\s*[0-9Xx*•]*?([0-9]{4})\b"""),
            Regex("""\b[Xx*•]{4,}([0-9]{4})\b"""),
        )
        for (p in patterns) p.find(head)?.let { return it.groupValues[1] }
        return null
    }

    /** "From 01-04-2024 to 30-04-2024" / "Statement Period: 13/02/2024 - 12/03/2024" / "for the period ...". */
    fun detectPeriod(text: String): Pair<LocalDate, LocalDate>? {
        val d = ANY_DATE.pattern
        val rx = Regex("""(?i)(?:period|from)[^0-9A-Za-z]{0,20}(?:of\s*)?(?:from\s*)?[:\s]*($d)\s*(?:to|-|–|till)\s*[:\s]*($d)""")
        val m = rx.find(text.take(6000)) ?: return null
        // ANY_DATE has its own group, so the two outer dates are groups 1 and 3.
        val a = parseDate(m.groupValues[1]) ?: return null
        val b = parseDate(m.groupValues[3]) ?: return null
        return if (a <= b) a to b else b to a
    }

    fun currentYear(): Int = Year.now().value

    fun squash(s: String): String = s.replace(Regex("""\s+"""), " ").trim()
}
