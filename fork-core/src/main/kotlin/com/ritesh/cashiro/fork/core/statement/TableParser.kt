package com.ritesh.cashiro.fork.core.statement

import com.ritesh.cashiro.fork.core.ledger.Direction
import java.math.BigDecimal

/**
 * Any statement exported as a table (CSV, .xlsx, or the HTML ".xls" many Indian banks produce):
 * finds the header row by column names, then reads date / narration / debit+credit (or amount+type) / balance / ref.
 * Paytm's Excel export ("Your Account" column) is handled here too, with per-row accounts.
 */
class TableParser : StatementParser {
    override val id = "table"

    override fun canParse(input: StatementInput): Boolean = input is StatementInput.Table && findHeader(input.rows) != null

    private data class Cols(
        val headerRow: Int, val date: Int, val time: Int?, val desc: Int, val debit: Int?, val credit: Int?,
        val amount: Int?, val type: Int?, val balance: Int?, val ref: Int?, val account: Int?, val status: Int?,
    )

    private fun norm(s: String) = s.lowercase().replace(Regex("""[^a-z/ ]"""), " ").replace(Regex("""\s+"""), " ").trim()

    private fun findHeader(rows: List<List<String>>): Cols? {
        for ((i, row) in rows.withIndex().take(40)) {
            val h = row.map(::norm)
            fun col(vararg names: String, exclude: Set<Int> = emptySet()): Int? =
                names.firstNotNullOfOrNull { n -> h.indexOfFirst { it == n }.takeIf { it >= 0 && it !in exclude } }
                    ?: names.firstNotNullOfOrNull { n -> h.indexOfFirst { it.contains(n) }.takeIf { it >= 0 && it !in exclude } }
            val date = col("txn date", "tran date", "transaction date", "date time", "date", "posting date", "value date") ?: continue
            val desc = col("particulars", "narration", "description", "transaction details", "details", "remarks", "transaction remarks") ?: continue
            val debit = col("withdrawal amt", "withdrawal", "debit amount", "debit", "dr amount", "dr")
            val credit = col("deposit amt", "deposit", "credit amount", "credit", "cr amount", "cr", exclude = setOfNotNull(debit))
            val amount = if (debit == null || credit == null) col("transaction amount", "amount") else null
            if ((debit == null || credit == null) && amount == null) continue
            val balance = col("closing balance", "balance", "bal")
            val type = col("dr/cr", "cr/dr", "type", "debit/credit")
            val ref = col("upi ref no", "ref no", "chq/ref", "reference", "utr", "transaction id")
            val account = col("your account", "account")?.takeIf { it != desc }
            val time = h.indexOfFirst { it == "time" }.takeIf { it >= 0 }
            val status = h.indexOfFirst { it == "status" }.takeIf { it >= 0 }
            return Cols(i, date, time, desc, debit, credit, amount, type, balance, ref, account, status)
        }
        return null
    }

    override fun parse(input: StatementInput): Statement? {
        val rows = (input as? StatementInput.Table)?.rows ?: return null
        val c = findHeader(rows) ?: return null
        val preamble = rows.take(c.headerRow).joinToString("\n") { it.joinToString(" ") }
        val bank = StatementText.detectBank(preamble)
        val isPaytm = c.account != null && Regex("""(?i)paytm""").containsMatchIn(rows.take(c.headerRow + 5).flatten().joinToString(" ") + preamble) ||
            (c.account != null && rows.drop(c.headerRow + 1).take(20).any { r -> r.getOrNull(c.account)?.let { UpiApp.account(it) } != null })
        val isCard = Regex("""(?i)credit\s*card""").containsMatchIn(preamble)
        val kind = when { isPaytm -> StatementKind.UPI_APP; isCard -> StatementKind.CARD; else -> StatementKind.BANK }

        var skipped = 0
        val raw = rows.drop(c.headerRow + 1).mapNotNull { r ->
            fun cell(i: Int?) = i?.let { r.getOrNull(it)?.trim() }.orEmpty()
            val dateCell = cell(c.date)
            if (dateCell.isBlank()) return@mapNotNull null
            if (c.status != null && Regex("""(?i)fail|pending|declin""").containsMatchIn(cell(c.status))) return@mapNotNull null
            val dateTok = StatementText.ANY_DATE.find(dateCell)?.value ?: StatementText.LEADING_DATE.find(dateCell)?.groupValues?.get(1)
                ?: excelSerialDate(dateCell)
                ?: return@mapNotNull null.also { if (dateCell.firstOrNull()?.isDigit() == true && r.size > 3) skipped++ }
            val date = StatementText.parseDate(dateTok) ?: return@mapNotNull null.also { skipped++ }
            val time = StatementText.parseTime(dateCell.substringAfter(dateTok, "")) ?: c.time?.let { StatementText.parseTime(cell(it)) }
            val (amount, dir) = amountAndDirection(r, c) ?: return@mapNotNull null.also { skipped++ }
            if (amount.signum() == 0) return@mapNotNull null
            val desc = StatementText.squash(cell(c.desc))
            val acct = if (kind == StatementKind.UPI_APP) UpiApp.account(cell(c.account)) else null
            StatementLine(
                dateTime = time?.let { date.atTime(it) } ?: StatementText.atNoon(date),
                description = desc, amount = amount, direction = dir,
                balance = StatementText.parseAmount(cell(c.balance)),
                reference = cell(c.ref).filter(Char::isLetterOrDigit).takeIf { it.length >= 9 },
                bankName = acct?.first, accountLast4 = acct?.second,
                dateOnly = time == null,
            )
        }
        if (raw.isEmpty()) return null
        val chrono = if (raw.first().dateTime.isAfter(raw.last().dateTime)) raw.reversed() else raw
        val ordered = StatementText.directionsFromBalance(chrono).map { l ->
            if (kind == StatementKind.UPI_APP) {
                l.copy(merchant = UpiApp.merchant(l.description) ?: l.description.take(48), kindHint = UpiApp.hintFor(l.description, l.direction, l.bankName))
            } else {
                val cls = NarrationClassifier.classify(l.description, l.direction, kind)
                l.copy(
                    reference = l.reference ?: cls.reference, merchant = cls.merchant, kindHint = cls.hint,
                    dateTime = if (l.dateOnly && cls.time != null) l.dateTime.toLocalDate().atTime(cls.time) else l.dateTime,
                    dateOnly = l.dateOnly && cls.time == null,
                )
            }
        }
        val period = StatementText.detectPeriod(preamble)
        val first = ordered.first()
        return Statement(
            source = if (isPaytm) "paytm" else id, kind = kind,
            holderName = if (kind == StatementKind.UPI_APP) null else StatementText.detectHolder(preamble),
            bankName = if (kind == StatementKind.UPI_APP) null else bank,
            accountLast4 = if (kind == StatementKind.UPI_APP) null else StatementText.detectLast4(preamble, card = isCard),
            lines = if (isPaytm) UpiApp.addWalletLegs(ordered) else ordered,
            periodFrom = period?.first ?: first.dateTime.toLocalDate(), periodTo = period?.second ?: ordered.last().dateTime.toLocalDate(),
            openingBalance = first.balance?.let { if (first.direction == Direction.DEBIT) it + first.amount else it - first.amount },
            closingBalance = ordered.last().balance,
            warnings = if (skipped > 0) listOf("$skipped row(s) could not be read") else emptyList(),
        )
    }

    private fun amountAndDirection(r: List<String>, c: Cols): Pair<BigDecimal, Direction>? {
        fun cell(i: Int?) = i?.let { r.getOrNull(it)?.trim() }.orEmpty()
        if (c.debit != null && c.credit != null) {
            val dr = StatementText.parseAmount(cell(c.debit))?.takeIf { it.signum() != 0 }
            val cr = StatementText.parseAmount(cell(c.credit))?.takeIf { it.signum() != 0 }
            return when {
                dr != null -> dr to Direction.DEBIT
                cr != null -> cr to Direction.CREDIT
                else -> null
            }
        }
        val raw = cell(c.amount)
        val amt = StatementText.parseAmount(raw) ?: return null
        val type = cell(c.type)
        val dir = when {
            Regex("""(?i)^\s*(cr|credit|c)\b""").containsMatchIn(type) -> Direction.CREDIT
            Regex("""(?i)^\s*(dr|debit|d)\b""").containsMatchIn(type) -> Direction.DEBIT
            raw.trim().startsWith("+") || Regex("""(?i)\bcr\.?$""").containsMatchIn(raw.trim()) -> Direction.CREDIT
            StatementText.isNegative(raw) -> Direction.DEBIT
            Regex("""(?i)received|refund|cashback|credited""").containsMatchIn(cell(c.desc)) -> Direction.CREDIT
            else -> Direction.DEBIT
        }
        return amt to dir
    }

    /** Excel stores dates as day serials (1 = 1900-01-01, with the 1900 leap-year bug). */
    private fun excelSerialDate(cell: String): String? {
        val v = cell.toDoubleOrNull() ?: return null
        if (v < 20000 || v > 80000) return null
        return java.time.LocalDate.of(1899, 12, 30).plusDays(v.toLong()).toString()
    }
}
