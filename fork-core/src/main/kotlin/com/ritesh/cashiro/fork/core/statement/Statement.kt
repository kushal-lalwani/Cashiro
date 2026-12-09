package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime

/** What a statement describes: one bank account, one credit card, or a payments app spanning several accounts. */
enum class StatementKind { BANK, CARD, UPI_APP }

/** Raw input handed to the parsers: extracted PDF text, or a table read from CSV / Excel. */
sealed interface StatementInput {
    data class Text(val text: String) : StatementInput
    data class Table(val rows: List<List<String>>) : StatementInput

    /** Flattened text view of any input (used for detection and metadata). */
    val asText: String
        get() = when (this) {
            is Text -> text
            is Table -> rows.joinToString("\n") { it.joinToString("  ") }
        }
}

/** One transaction line of a statement. Account fields are per line because UPI apps mix several bank accounts. */
data class StatementLine(
    val dateTime: LocalDateTime,
    val description: String,
    val amount: BigDecimal,
    val direction: Direction,
    val balance: BigDecimal? = null,
    val reference: String? = null,
    val merchant: String? = null,
    val bankName: String? = null,
    val accountLast4: String? = null,
    /** Fork kind hint ("KIND" / "KIND:TAG"), from [NarrationClassifier]. */
    val kindHint: String? = null,
    /** True when the statement only gave a date (no time); matching then uses a whole-day window. */
    val dateOnly: Boolean = true,
)

data class Statement(
    /** Parser id, e.g. "axis-bank", "card", "paytm", "gpay", "table". */
    val source: String,
    val kind: StatementKind,
    val bankName: String?,
    val accountLast4: String?,
    val lines: List<StatementLine>,
    val periodFrom: LocalDate? = null,
    val periodTo: LocalDate? = null,
    val openingBalance: BigDecimal? = null,
    val closingBalance: BigDecimal? = null,
    /** Card statements. */
    val totalDue: BigDecimal? = null,
    val minDue: BigDecimal? = null,
    val statementDate: LocalDate? = null,
    val dueDate: LocalDate? = null,
    val creditLimit: BigDecimal? = null,
    /** Card statements: available credit limit on the statement date. */
    val availableCredit: BigDecimal? = null,
    /** Account holder's name from the header (in memory only; used to spot transfers to the holder's other accounts). */
    val holderName: String? = null,
    /** Non-fatal parser notes shown in the preview (e.g. "3 lines could not be read"). */
    val warnings: List<String> = emptyList(),
) {
    /** Distinct (bank, last4) pairs the lines belong to. */
    val accounts: List<Pair<String?, String?>>
        get() = lines.map { (it.bankName ?: bankName) to (it.accountLast4 ?: accountLast4) }.distinct()
}

interface StatementParser {
    val id: String
    fun canParse(input: StatementInput): Boolean
    fun parse(input: StatementInput): Statement?
}

class StatementParseException(message: String) : Exception(message)
