package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import java.time.Duration

/**
 * Statement-wide rules that need more than one line:
 * - a credit with the same UPI reference as an earlier debit is that payment coming back
 *   (same amount within 3 days = reversal, otherwise a refund);
 * - a bank transfer to or from the account holder's own name is a self transfer (other side may be unknown).
 */
object StatementRefine {

    private val PERSON_TRANSFER = Regex("""(?i)\b(?:P2A|NEFT|IMPS|RTGS|TRANSFER|TRF)\b""")
    private val REVERSAL_WINDOW: Duration = Duration.ofDays(3)

    fun refine(statement: Statement, ownNames: List<String> = emptyList()): Statement {
        if (statement.kind == StatementKind.UPI_APP) return statement
        val names = (ownNames + listOfNotNull(statement.holderName)).mapNotNull(::tokens).filter { it.size >= 2 }
        val lines = statement.lines
        val out = lines.mapIndexed { i, l ->
            when {
                l.direction == Direction.CREDIT && l.reference != null && returnsPayment(l, i, lines) != null ->
                    l.copy(kindHint = returnsPayment(l, i, lines)!!.encode())
                (l.kindHint == null || KindHint.decode(l.kindHint)?.kind in setOf(TxnKind.INCOME, TxnKind.EXPENSE)) &&
                    PERSON_TRANSFER.containsMatchIn(l.description) && names.any { isOwnName(l.merchant, it) } ->
                    l.copy(kindHint = KindHint(TxnKind.TRANSFER).encode())
                else -> l
            }
        }
        return statement.copy(lines = out)
    }

    private fun returnsPayment(credit: StatementLine, index: Int, lines: List<StatementLine>): KindHint? {
        val ref = credit.reference?.filter(Char::isDigit)?.takeIf { it.length >= 9 } ?: return null
        val debit = lines.take(index).lastOrNull { d ->
            d.direction == Direction.DEBIT && d.reference?.filter(Char::isDigit) == ref && d.amount >= credit.amount
        } ?: return null
        val sameAmount = debit.amount.compareTo(credit.amount) == 0
        val soon = Duration.between(debit.dateTime.toLocalDate().atStartOfDay(), credit.dateTime) <= REVERSAL_WINDOW
        return if (sameAmount && soon) KindHint(TxnKind.REVERSAL) else KindHint(TxnKind.REFUND)
    }

    private fun tokens(name: String?): List<String>? =
        name?.uppercase()?.replace(Regex("""[^A-Z ]"""), " ")?.split(Regex("""\s+"""))
            ?.filter { it.isNotBlank() && it !in setOf("MR", "MRS", "MS", "DR", "SHRI", "SMT") }

    /**
     * Narrations truncate names ("FIRSTNAME LASTN"), so: first name must match and the next word must be a
     * prefix (3+ letters) of the surname, in either order. A first name alone is never enough.
     */
    fun isOwnName(counterparty: String?, own: List<String>): Boolean {
        val c = tokens(counterparty)?.takeIf { it.size >= 2 } ?: return false
        if (c[1].length < 3) return false
        val firstThenSurname = c[0] == own.first() && own.drop(1).any { it.startsWith(c[1]) }
        val surnameThenFirst = c[0] == own.last() && own.dropLast(1).any { it.startsWith(c[1]) }
        return firstThenSurname || surnameThenFirst
    }
}
