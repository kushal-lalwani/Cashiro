package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.fork.core.ledger.CardCycle
import com.ritesh.cashiro.fork.core.ledger.CardCycleView
import com.ritesh.cashiro.fork.core.ledger.CardNotice
import com.ritesh.cashiro.fork.core.ledger.CardNoticeParser
import com.ritesh.cashiro.fork.core.ledger.CardStatementInfo
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.StatementRecordEntity
import com.ritesh.parser.core.bank.BankParserFactory
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Credit-card billing cycles: the bill from the last statement (imported PDF or the issuer's "statement generated"
 * SMS), payments made against it, and spends building up for the next one.
 */
@Singleton
class ForkCards @Inject constructor(
    private val forkDb: ForkDatabase,
    private val accounts: ForkAccounts,
    private val ledger: ForkLedger,
    private val transactionDao: TransactionDao,
) {
    data class Cycle(val label: String, val view: CardCycleView)

    suspend fun cycles(today: LocalDate = LocalDate.now()): List<Cycle> {
        val cards = accounts.cardAccounts()
        if (cards.isEmpty()) return emptyList()
        val keys = cards.map { it.key }.toSet()
        val rows = transactionDao.getTransactionsBetweenDatesList(today.minusMonths(3).atStartOfDay(), today.plusDays(1).atStartOfDay())
            .filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
        val snap = ledger.snapshot.value
        val records = forkDb.statementDao().all().filter { it.kind == "CARD" }
        return cards.map { card ->
            val mine = records.filter { it.accountKey == card.key }
            val statements = mine.mapNotNull { r ->
                val date = r.statementDate ?: r.periodTo ?: return@mapNotNull null
                if (r.totalDue == null) return@mapNotNull null
                CardStatementInfo(date, r.dueDate, r.totalDue, r.minDue, r.creditLimit)
            }
            // A limit-change notice carries only the limit: newest one wins.
            val limit = mine.filter { it.creditLimit != null }.maxByOrNull { it.importedAt }?.creditLimit
            val withLimit = statements.map { if (limit != null && (it.creditLimit == null)) it.copy(creditLimit = limit) else it }
            Cycle(card.label, CardCycle.view(card.key, withLimit, rows, snap.state, keys, card.profile?.statementDay, today, snap.policy))
        }
    }

    /** An SMS no parser turned into a transaction: keep it if it is a card statement / due / limit notice. */
    suspend fun onUnparsed(sender: String, body: String, timestamp: Long) {
        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneId.systemDefault())
        val notice = CardNoticeParser.parse(body, at) ?: return
        val key = cardKey(sender, notice) ?: return
        val dao = forkDb.statementDao()
        val existing = dao.forAccount(key)
        val due = notice.dueDate
        val record = when {
            notice.creditLimit != null && notice.totalDue == null -> StatementRecordEntity(
                accountKey = key, source = "sms-limit", kind = "CARD", fileName = null, periodFrom = null, periodTo = null,
                statementDate = at.toLocalDate(), dueDate = null, totalDue = null, minDue = null, creditLimit = notice.creditLimit,
                openingBalance = null, closingBalance = null, lineCount = 0, importedCount = 0, duplicateCount = 0, importedAt = at,
            )
            due == null || notice.totalDue == null -> return
            // Same bill already known (from the PDF or an earlier notice): nothing new.
            existing.any { it.dueDate == due && it.totalDue != null } -> return
            else -> StatementRecordEntity(
                accountKey = key, source = if (notice.statementGenerated) "sms-statement" else "sms-due", kind = "CARD",
                fileName = null, periodFrom = null, periodTo = null,
                // A due reminder does not say when the statement was made; issuers give about 20 days to pay.
                statementDate = if (notice.statementGenerated) at.toLocalDate() else due.minusDays(20),
                dueDate = due, totalDue = notice.totalDue, minDue = notice.minDue, creditLimit = null,
                openingBalance = null, closingBalance = null, lineCount = 0, importedCount = 0, duplicateCount = 0, importedAt = at,
            )
        }
        if (existing.any { it.source == record.source && it.statementDate == record.statementDate && it.creditLimit == record.creditLimit }) return
        dao.insert(record)
    }

    /** "Bank|last4" of the card a notice is about; the bank's only card when the SMS gives no number. */
    private suspend fun cardKey(sender: String, notice: CardNotice): String? {
        val bank = BankParserFactory.getParser(sender)?.getBankName() ?: return null
        val cards = accounts.cardAccounts().filter { it.bankName == bank }
        return notice.last4?.let { l4 -> cards.firstOrNull { it.last4 == l4 }?.key ?: "$bank|$l4" }
            ?: cards.singleOrNull()?.key
    }
}
