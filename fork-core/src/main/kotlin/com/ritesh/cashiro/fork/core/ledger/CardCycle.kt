package com.ritesh.cashiro.fork.core.ledger

import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.temporal.ChronoUnit

/** What a card's last statement said (from an imported statement PDF or the issuer's "statement generated" SMS). */
data class CardStatementInfo(
    val statementDate: LocalDate,
    val dueDate: LocalDate?,
    val totalDue: BigDecimal?,
    val minDue: BigDecimal?,
    val creditLimit: BigDecimal? = null,
    val availableCredit: BigDecimal? = null,
)

enum class DueStatus { NO_STATEMENT, NOTHING_DUE, PAID, MIN_PAID, DUE, OVERDUE }

/** One card's billing cycle as of a day: the bill, what has been paid against it, and what is building up next. */
data class CardCycleView(
    val accountKey: String,
    val lastStatement: CardStatementInfo?,
    /** Start of the current (unbilled) cycle: the day after the last statement. */
    val cycleStart: LocalDate?,
    val nextStatementDate: LocalDate?,
    val billed: BigDecimal?,
    val minDue: BigDecimal?,
    val dueDate: LocalDate?,
    val daysToDue: Long?,
    val paidSinceStatement: BigDecimal,
    val remainingDue: BigDecimal?,
    /** Spends minus refunds since the statement: next month's bill so far. */
    val unbilled: BigDecimal,
    val creditLimit: BigDecimal?,
    /** Limit minus what is still owed (remaining bill + unbilled), when the limit is known. */
    val availableEstimate: BigDecimal?,
    val status: DueStatus,
)

/**
 * Card billing cycle from the last statement plus the card's rows after it. Payments count once per payment event
 * (same rule as [SpendPolicy.cardOwed]); refunds lower the unbilled amount.
 */
object CardCycle {

    fun view(
        accountKey: String,
        statements: List<CardStatementInfo>,
        txns: List<LedgerTxn>,
        state: SpendPolicy.State,
        cardAccounts: Set<String>,
        statementDay: Int? = null,
        today: LocalDate = LocalDate.now(),
        policy: SpendPolicy = SpendPolicy(),
    ): CardCycleView {
        val latest = statements.filter { !it.statementDate.isAfter(today) }.maxByOrNull { it.statementDate }
        // A statement older than one cycle is not this cycle's bill: roll forward on the same day of the month.
        val stale = latest != null && ChronoUnit.DAYS.between(latest.statementDate, today) > STALE_AFTER_DAYS
        val last = latest.takeUnless { stale }
        val day = statementDay ?: latest?.statementDate?.dayOfMonth
        val since = last?.statementDate ?: day?.let { previousStatementDate(it, today) }
        val window = if (since == null) txns else txns.filter { it.dateTime.toLocalDate().isAfter(since) }
        val activity = policy.cardActivity(window, state, cardAccounts)[accountKey] ?: SpendPolicy.CardActivity.ZERO
        val paid = activity.payments
        val billed = last?.totalDue
        val remaining = billed?.let { (it - paid).max(BigDecimal.ZERO) }
        val unbilled = (activity.spends - activity.credits).max(BigDecimal.ZERO)
        val next = last?.statementDate?.plusMonths(1) ?: day?.let { nextStatementDate(it, today) }
        val due = last?.dueDate
        val limit = statements.sortedByDescending { it.statementDate }.firstNotNullOfOrNull { it.creditLimit }
        val status = when {
            last == null || billed == null -> DueStatus.NO_STATEMENT
            billed.signum() <= 0 -> DueStatus.NOTHING_DUE
            remaining!!.signum() == 0 -> DueStatus.PAID
            due != null && today.isAfter(due) -> DueStatus.OVERDUE
            last.minDue != null && paid >= last.minDue -> DueStatus.MIN_PAID
            else -> DueStatus.DUE
        }
        return CardCycleView(
            accountKey = accountKey, lastStatement = latest, cycleStart = since?.plusDays(1), nextStatementDate = next,
            billed = billed, minDue = last?.minDue, dueDate = due, daysToDue = due?.let { ChronoUnit.DAYS.between(today, it) },
            paidSinceStatement = paid, remainingDue = remaining, unbilled = unbilled, creditLimit = limit,
            availableEstimate = limit?.let { it - (remaining ?: BigDecimal.ZERO) - unbilled },
            status = status,
        )
    }

    private const val STALE_AFTER_DAYS = 35L

    /** True on the days a due reminder should go out: 3 days before, the day before and on the due date. */
    fun shouldRemind(v: CardCycleView): Boolean =
        v.status in setOf(DueStatus.DUE, DueStatus.MIN_PAID) && v.daysToDue != null && v.daysToDue in setOf(0L, 1L, 3L)

    private fun dayIn(month: LocalDate, day: Int): LocalDate = month.withDayOfMonth(minOf(day, month.lengthOfMonth()))

    fun previousStatementDate(day: Int, today: LocalDate): LocalDate {
        val thisMonth = dayIn(today, day)
        return if (!thisMonth.isAfter(today)) thisMonth else dayIn(today.minusMonths(1), day)
    }

    fun nextStatementDate(day: Int, today: LocalDate): LocalDate {
        val thisMonth = dayIn(today, day)
        return if (thisMonth.isAfter(today)) thisMonth else dayIn(today.plusMonths(1), day)
    }
}

/** A card notice SMS that is not a transaction but tells us about the billing cycle. */
data class CardNotice(
    val last4: String?,
    val statementGenerated: Boolean,
    val noticeDate: LocalDateTime,
    val dueDate: LocalDate?,
    val totalDue: BigDecimal?,
    val minDue: BigDecimal?,
    val creditLimit: BigDecimal?,
)

/** Issuer notices: "statement … is generated. Due on … Total amt … Min amt due …", "payment … is due on …", limit changes. */
object CardNoticeParser {
    private val CARD = Regex("""(?i)credit\s*card""")
    private val LAST4 = Regex("""(?i)(?:card\s*(?:no\.?|number|ending(?:\s*(?:in|with))?)?\s*[:\-]?\s*)(?:XX|X{2,}|\*{2,})\s*([0-9]{4})""")
    private val GENERATED = Regex("""(?i)statement.{0,60}(?:is\s+)?generated|statement\s+(?:is\s+)?ready""")
    private val DUE_ON = Regex("""(?i)due\s*(?:on|date)\s*:?\s*([0-9]{1,2}[-/][0-9]{1,2}[-/][0-9]{2,4}|[0-9]{1,2}\s*[A-Za-z]{3,9}\s*[0-9]{2,4})""")
    private val TOTAL = Regex("""(?i)(?:total\s*(?:amt|amount)(?:\s*due)?|payment\s+of)\s*:?\s*(?:INR|Rs\.?|₹)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    private val MIN = Regex("""(?i)min(?:imum)?\.?\s*(?:amt|amount)\s*(?:due)?\s*(?:of)?\s*:?\s*(?:INR|Rs\.?|₹)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    private val LIMIT = Regex("""(?i)credit\s+limit.{0,60}?(?:increased|revised|enhanced|changed|updated)\s+to\s+(?:INR|Rs\.?|₹)\s*([0-9][0-9,]*(?:\.[0-9]{1,2})?)""")
    private val REMINDER = Regex("""(?i)\bis\s+due\s+on\b|payment\s+due\s+(?:on|date)""")

    fun parse(body: String, timestamp: LocalDateTime): CardNotice? {
        if (!CARD.containsMatchIn(body)) return null
        val generated = GENERATED.containsMatchIn(body)
        val limit = money(LIMIT, body)
        if (!generated && !REMINDER.containsMatchIn(body) && limit == null) return null
        return CardNotice(
            last4 = LAST4.find(body)?.groupValues?.get(1),
            statementGenerated = generated,
            noticeDate = timestamp,
            dueDate = DUE_ON.find(body)?.groupValues?.get(1)?.let(::date),
            totalDue = money(TOTAL, body),
            minDue = money(MIN, body),
            creditLimit = limit,
        )
    }

    private fun money(rx: Regex, s: String): BigDecimal? = rx.find(s)?.groupValues?.get(1)?.replace(",", "")?.toBigDecimalOrNull()

    private fun date(s: String): LocalDate? {
        val m = Regex("""^([0-9]{1,2})[-/]([0-9]{1,2})[-/]([0-9]{2,4})$""").find(s.trim()) ?: return null
        val y = m.groupValues[3].toInt().let { if (it < 100) 2000 + it else it }
        return runCatching { LocalDate.of(y, m.groupValues[2].toInt(), m.groupValues[1].toInt()) }.getOrNull()
    }
}
