package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.manager.SmsTransactionProcessor
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.parsing.ForkParsers
import com.ritesh.cashiro.fork.core.parsing.RuleLearner
import com.ritesh.cashiro.fork.core.parsing.SmsSender
import com.ritesh.cashiro.fork.core.parsing.TaughtRule
import com.ritesh.cashiro.fork.core.parsing.UnreadSms
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.SmsRuleEntity
import com.ritesh.cashiro.fork.data.UnreadSmsEntity
import com.ritesh.parser.core.TransactionType
import com.ritesh.parser.core.bank.BankParserFactory
import dagger.Lazy
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import javax.inject.Inject
import javax.inject.Singleton

/**
 * "Couldn't read" + teach by example: money SMS no parser understood are kept in a list; marking the amount (and
 * optionally merchant and account) on one of them creates a rule that reads it and every SMS worded the same way,
 * now and in future.
 */
@Singleton
class ForkSmsLearning @Inject constructor(
    private val forkDb: ForkDatabase,
    private val processor: Lazy<SmsTransactionProcessor>,
    private val ingest: Lazy<ForkIngest>,
) {
    private val dao get() = forkDb.smsDao()

    /** Installs the saved rules into the parser chain (call at start and after every change). */
    suspend fun loadRules() {
        ForkParsers.taught.rules = dao.rules().map { it.toCore() }
    }

    suspend fun onUnparsed(sender: String, body: String, timestamp: Long) {
        if (!UnreadSms.looksFinancial(body)) return
        dao.insertUnread(
            UnreadSmsEntity(
                sender = sender, senderKey = SmsSender.key(sender), body = body, bodyHash = sha(body),
                receivedAt = LocalDateTime.ofInstant(Instant.ofEpochMilli(timestamp), ZoneId.systemDefault()),
            )
        )
    }

    fun defaultBankName(sender: String): String =
        BankParserFactory.getParser(sender)?.getBankName() ?: SmsSender.key(sender).lowercase().replaceFirstChar { it.uppercase() }

    /** Teaches a rule from [unreadId]; returns how many waiting SMS (including this one) it turned into transactions. */
    suspend fun teach(
        unreadId: Long, amount: RuleLearner.Span, merchant: RuleLearner.Span?, account: RuleLearner.Span?,
        type: TransactionType, kind: TxnKind, bankName: String,
    ): Int {
        val sms = dao.unread(unreadId) ?: return 0
        val rule = RuleLearner.learn(0, sms.sender, sms.body, amount, merchant, account, type, kind, bankName.ifBlank { defaultBankName(sms.sender) })
        dao.insertRule(rule.toEntity(sms.body))
        loadRules()
        return applyToWaiting()
    }

    /** "Not a transaction": hides this SMS and every one worded exactly the same way. */
    suspend fun ignore(unreadId: Long, similarToo: Boolean) {
        val sms = dao.unread(unreadId) ?: return
        if (!similarToo) return dao.setStatus(listOf(unreadId), "IGNORED")
        val rule = RuleLearner.ignore(0, sms.sender, sms.body, defaultBankName(sms.sender))
        dao.insertRule(rule.toEntity(sms.body))
        loadRules()
        val waiting = dao.allNew()
        dao.setStatus(waiting.filter { rule.matches(it.sender, it.body) != null }.map { it.id } + unreadId, "IGNORED")
    }

    suspend fun deleteRule(id: Long) {
        dao.deleteRule(id)
        loadRules()
    }

    /** Runs every waiting SMS through the parsers again (taught rules first) and saves what now reads. */
    private suspend fun applyToWaiting(): Int {
        val done = mutableListOf<Long>()
        for (sms in dao.allNew()) {
            if (ForkParsers.taught.rules.none { it.matches(sms.sender, sms.body) != null }) continue
            val ts = sms.receivedAt.atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
            val result = processor.get().processAndSaveTransaction(sms.sender, sms.body, ts)
            // A duplicate means the transaction already exists: also done.
            if (result.success || result.reason?.contains("uplicate") == true) done += sms.id
        }
        if (done.isNotEmpty()) {
            dao.setStatus(done, "TAUGHT")
            ingest.get().onScanCompleted()
        }
        return done.size
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray()).joinToString("") { "%02x".format(it) }
}

fun SmsRuleEntity.toCore() = TaughtRule(id, senderKey, pattern, TransactionType.valueOf(type), TxnKind.valueOf(kind), bankName, ignore)

fun TaughtRule.toEntity(example: String) = SmsRuleEntity(
    senderKey = senderKey, pattern = pattern, type = type.name, kind = kind.name, bankName = bankName, ignore = ignore, example = example,
)
