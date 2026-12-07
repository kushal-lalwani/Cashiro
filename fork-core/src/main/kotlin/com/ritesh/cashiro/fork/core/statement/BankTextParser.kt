package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal

/**
 * Bank account statement from PDF text (Axis layout first, works for most Indian banks):
 * `Tran Date | Chq No | Particulars | Debit | Credit | Balance | Branch`, one row per line, narration may wrap.
 *
 * PDF text loses column positions, so debit vs credit is decided from the running balance:
 * previous balance − amount = balance ⇒ debit, + amount ⇒ credit. Statements printed newest-first are reversed.
 */
class BankTextParser : StatementParser {
    override val id = "bank-pdf"

    override fun canParse(input: StatementInput): Boolean {
        if (input !is StatementInput.Text) return false
        val t = input.text
        val bankish = Regex("""(?i)statement\s+of\s+(?:account|transactions)|account\s+statement|savings\s+account|current\s+account|opening\s+balance""").containsMatchIn(t)
        val cardish = Regex("""(?i)(?:total|minimum)\s+(?:payment|amount)\s+due""").containsMatchIn(t)
        return bankish && !cardish && Regex("""(?i)balance""").containsMatchIn(t)
    }

    private data class Row(val date: java.time.LocalDate, val text: String, val amount: BigDecimal, val balance: BigDecimal, val marker: Direction?)

    override fun parse(input: StatementInput): Statement? {
        val text = (input as? StatementInput.Text)?.text ?: return null
        val lines = text.lines().map { it.trimEnd() }
        val opening = Regex("""(?i)opening\s+balance\s*[:\-]?\s*(?:rs\.?|inr|₹)?\s*([\d,]+\.\d{2})""").find(text)
            ?.groupValues?.get(1)?.let(StatementText::parseAmount)

        // Group into blocks: a block starts at a line beginning with a date.
        val blocks = mutableListOf<MutableList<String>>()
        var open = false
        for (line in lines) {
            if (line.isBlank() || isNoise(line)) continue
            when {
                isFooter(line) -> open = false
                StatementText.LEADING_DATE.containsMatchIn(line) -> { blocks += mutableListOf(line); open = true }
                open -> blocks.last().takeIf { it.size < 4 }?.add(line)
            }
        }

        var skipped = 0
        val rows = blocks.mapNotNull { block ->
            val joined = block.joinToString(" ")
            val dateTok = StatementText.LEADING_DATE.find(joined)!!.groupValues[1]
            val date = StatementText.parseDate(dateTok) ?: return@mapNotNull null.also { skipped++ }
            val money = StatementText.MONEY.findAll(joined).toList()
            if (money.size < 2) { skipped++; return@mapNotNull null }
            val bal = money.last()
            val amt = money[money.size - 2]
            val marker = Regex("""(?i)\b(Cr|Dr)\b\.?""").findAll(joined.substring(amt.range.last + 1)).firstOrNull()?.groupValues?.get(1)
                ?.let { if (it.equals("Cr", true)) Direction.CREDIT else Direction.DEBIT }
            // Narration = text between the date(s) and the first amount, minus cheque numbers / value date.
            var desc = joined.substring(0, money[money.size - 2].range.first)
            desc = desc.replaceFirst(dateTok, "")
            desc = StatementText.ANY_DATE.replace(desc, " ")
            if (money.size > 2) desc = StatementText.MONEY.replace(desc, " ")
            Row(date, StatementText.squash(desc), StatementText.money(amt.groupValues[1], amt.groupValues[2]),
                StatementText.money(bal.groupValues[1], bal.groupValues[2]), marker)
        }.filter { it.text.isNotBlank() && !Regex("""(?i)opening\s+balance|closing\s+balance|transaction\s+total|b/f|c/f""").containsMatchIn(it.text) }
        if (rows.isEmpty()) return null

        val ordered = if (rows.size > 1 && rows.first().date.isAfter(rows.last().date)) rows.reversed() else rows

        val bankName = StatementText.detectBank(text)
        val kind = StatementKind.BANK
        var prev = opening
        val out = ordered.map { r ->
            val dir = when {
                prev != null && prev!!.subtract(r.amount).compareTo(r.balance) == 0 -> Direction.DEBIT
                prev != null && prev!!.add(r.amount).compareTo(r.balance) == 0 -> Direction.CREDIT
                r.marker != null -> r.marker
                // First row with no opening balance: a row whose amount equals its balance started from zero.
                prev == null && r.amount.compareTo(r.balance) == 0 -> Direction.CREDIT
                else -> guessDirection(r.text)
            }
            prev = r.balance
            val c = NarrationClassifier.classify(r.text, dir, kind)
            StatementLine(
                dateTime = c.time?.let { r.date.atTime(it) } ?: StatementText.atNoon(r.date), description = r.text, amount = r.amount, direction = dir,
                balance = r.balance, reference = c.reference, merchant = c.merchant, kindHint = c.hint, dateOnly = c.time == null,
            )
        }
        val period = StatementText.detectPeriod(text)
        val first = out.first()
        val derivedOpening = opening ?: first.balance?.let { if (first.direction == Direction.DEBIT) it + first.amount else it - first.amount }
        return Statement(
            source = id, kind = kind, bankName = bankName, accountLast4 = StatementText.detectLast4(text, card = false),
            holderName = StatementText.detectHolder(text),
            lines = out, periodFrom = period?.first ?: first.dateTime.toLocalDate(), periodTo = period?.second ?: out.last().dateTime.toLocalDate(),
            openingBalance = derivedOpening, closingBalance = out.last().balance,
            warnings = if (skipped > 0) listOf("$skipped line(s) that start with a date could not be read") else emptyList(),
        )
    }

    private fun guessDirection(d: String): Direction = when {
        Regex("""(?i)^\s*(?:BY|CR)\b|/CR/|(?:NEFT|IMPS|RTGS|UPI)[\s/-]*CR\b|\bCR[\s/-]|\bCREDIT\b|SALARY|INTEREST\s*(?:PAID|CREDIT)|REFUND|REV""").containsMatchIn(d) -> Direction.CREDIT
        else -> Direction.DEBIT
    }

    private fun isNoise(line: String) =
        Regex("""(?i)^\s*(?:tran(?:saction)?\s*date|txn\s*date|date\s+(?:particulars|narration|description))|page\s+\d+\s+of\s+\d+|^\s*value\s+date""").containsMatchIn(line)

    private fun isFooter(line: String) =
        Regex("""(?i)unless\s+the\s+constituent|this\s+is\s+a\s+(?:system|computer)\s+generated|registered\s+office|legends?\s*:|^\s*\*{2,}|transaction\s+total|closing\s+balance|opening\s+balance|^\s*total\b""").containsMatchIn(line)
}
