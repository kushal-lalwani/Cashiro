package com.ritesh.cashiro.fork.core.trackers

import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import java.math.BigDecimal
import java.time.LocalDate
import java.time.YearMonth

/** A recurring SIP inferred from (or confirmed for) investment debits. */
data class SipPlan(
    val groupKey: String,
    val name: String,
    val amount: BigDecimal,
    val debitDay: Int,
    val accountKey: String,
    val debits: List<LedgerTxn>,
) {
    val totalInvested: BigDecimal get() = debits.fold(BigDecimal.ZERO) { a, t -> a + t.amount }
}

data class SipMonthStatus(val plan: SipPlan, val month: YearMonth, val debited: LedgerTxn?, val missed: Boolean)

/**
 * Groups SIP debits into plans and checks each month's debit against the expected date.
 * A plan is missed when its expected day + [graceDays] has passed in the month with no debit.
 */
class SipTracker(private val graceDays: Long = 3) {

    /** Group key: mandate reference (UMRN) when present, otherwise the normalised fund/merchant name. */
    fun groupKey(t: LedgerTxn): String {
        val umrn = UMRN_RX.find(t.smsBody.orEmpty())?.value
        return when {
            umrn != null -> "umrn:${umrn.uppercase()}"
            else -> "name:" + normalise(t.merchant).ifBlank { t.accountKey }
        }
    }

    fun plans(sipDebits: List<LedgerTxn>, names: Map<String, String> = emptyMap()): List<SipPlan> =
        sipDebits.groupBy(::groupKey).map { (key, rows) ->
            val sorted = rows.sortedBy { it.dateTime }
            val last = sorted.last()
            val days = sorted.map { it.dateTime.dayOfMonth }.sorted()
            SipPlan(
                groupKey = key,
                name = names[key] ?: last.merchant.ifBlank { "SIP" },
                amount = last.amount,
                debitDay = days[days.size / 2],
                accountKey = last.accountKey,
                debits = sorted,
            )
        }.sortedBy { it.name }

    fun status(plan: SipPlan, month: YearMonth, today: LocalDate): SipMonthStatus {
        val debit = plan.debits.lastOrNull { YearMonth.from(it.dateTime) == month }
        val expected = month.atDay(minOf(plan.debitDay, month.lengthOfMonth()))
        val started = plan.debits.firstOrNull()?.let { YearMonth.from(it.dateTime) <= month } ?: false
        val missed = started && debit == null && today.isAfter(expected.plusDays(graceDays))
        return SipMonthStatus(plan, month, debit, missed)
    }

    companion object {
        private val UMRN_RX = Regex("(?i)\\b[A-Z]{4}[0-9]{16}\\b")
        private val STOP = setOf("sip", "nach", "ach", "debit", "mutual", "fund", "ltd", "limited", "the", "towards", "bse", "star", "mf")
        fun normalise(s: String) = s.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length > 2 && it !in STOP }.joinToString(" ")
    }
}
