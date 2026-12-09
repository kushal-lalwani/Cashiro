package com.ritesh.cashiro.fork

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.AccountBalanceEntity
import com.ritesh.cashiro.data.manager.SmsTransactionProcessor
import com.ritesh.cashiro.data.repository.AccountBalanceRepository
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.statement.Statement
import com.ritesh.cashiro.fork.core.statement.StatementImporter
import com.ritesh.cashiro.fork.core.statement.StatementImporter.Match
import com.ritesh.cashiro.fork.core.statement.StatementImporter.Target
import com.ritesh.cashiro.fork.core.statement.StatementInput
import com.ritesh.cashiro.fork.core.statement.StatementKind
import com.ritesh.cashiro.fork.core.statement.StatementParseException
import com.ritesh.cashiro.fork.core.statement.TableReader
import com.ritesh.cashiro.fork.core.statement.UpiApp
import com.ritesh.cashiro.fork.data.AccountProfileEntity
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.StatementRecordEntity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.ritesh.cashiro.fork.core.statement.StatementText
import com.tom_roush.pdfbox.text.PDFTextStripper
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.math.BigDecimal
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Statement import: read a file (PDF with optional password, CSV, Excel), parse it, show what is new vs already
 * captured from SMS, then insert the new lines through upstream's normal save path (rules, categories,
 * subscriptions, fork kind hints) and run the fork batch pass (transfers, card payments, refunds, IPO, SIP).
 */
@Singleton
class ForkStatementImport @Inject constructor(
    @ApplicationContext private val context: Context,
    private val transactionDao: TransactionDao,
    private val processor: SmsTransactionProcessor,
    private val balances: AccountBalanceRepository,
    private val accounts: ForkAccounts,
    private val forkDb: ForkDatabase,
    private val cashiroDb: CashiroDatabase,
    private val ingest: ForkIngest,
    private val ledger: ForkLedger,
    val passwords: StatementPasswords,
) {
    sealed interface ReadResult {
        data class Ok(val statement: Statement, val usedSavedPassword: Boolean) : ReadResult
        data object NeedsPassword : ReadResult
        data object WrongPassword : ReadResult
        data class Error(val message: String) : ReadResult
    }

    suspend fun read(uri: Uri, password: String?): ReadResult = withContext(Dispatchers.IO) {
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@withContext ReadResult.Error("Can't open the file")
        read(bytes, fileName(uri), password)
    }

    suspend fun read(bytes: ByteArray, fileName: String?, password: String?): ReadResult = withContext(Dispatchers.IO) {
        try {
            when (val format = TableReader.sniff(bytes, fileName)) {
                TableReader.Format.PDF -> readPdf(bytes, password)
                TableReader.Format.UNKNOWN -> ReadResult.Error("Unsupported file. Use the PDF, CSV or Excel statement from your bank or app")
                else -> ReadResult.Ok(StatementImporter.parse(StatementInput.Table(TableReader.read(bytes, format)), ownNames()), false)
            }
        } catch (e: StatementParseException) {
            ReadResult.Error(e.message ?: "Couldn't read this statement")
        } catch (e: Exception) {
            Log.e(TAG, "statement read failed", e)
            ReadResult.Error("Couldn't read this statement (${e.javaClass.simpleName})")
        }
    }

    /** Names the user listed as their own on account profiles (used to spot self transfers in narrations). */
    private suspend fun ownNames(): List<String> = forkDb.accountDao().allProfiles()
        .flatMap { it.ownIdentifiers.split(',') }.map { it.trim() }.filter { ' ' in it && '@' !in it }.distinct()

    private suspend fun readPdf(bytes: ByteArray, password: String?): ReadResult {
        PDFBoxResourceLoader.init(context)
        val attempts = buildList {
            if (password != null) add(password to false) else {
                add("" to false)
                passwords.all().forEach { add(it to true) }
            }
        }
        for ((pw, saved) in attempts) {
            val doc = try {
                PDDocument.load(bytes, pw)
            } catch (e: InvalidPasswordException) {
                continue
            }
            val text = doc.use { d ->
                d.isAllSecurityToBeRemoved = true
                PDFTextStripper().apply { sortByPosition = true }.getText(d)
            }
            if (StatementText.looksLikePicture(text)) return ReadResult.Error(StatementText.PICTURE_PDF)
            return ReadResult.Ok(StatementImporter.parse(StatementInput.Text(text), ownNames()), saved)
        }
        return if (password != null) ReadResult.WrongPassword else ReadResult.NeedsPassword
    }

    /** Statement PDF text for the debug receiver and the masking workflow (same extraction as the import). */
    fun pdfText(bytes: ByteArray, password: String?): String {
        PDFBoxResourceLoader.init(context)
        return PDDocument.load(bytes, password.orEmpty()).use { PDFTextStripper().apply { sortByPosition = true }.getText(it) }
    }

    data class AccountChoice(val key: String, val label: String, val bankName: String, val last4: String, val exists: Boolean)

    data class Preview(
        val statement: Statement,
        val fileName: String?,
        /** Statement account key → proposed target. Null target = the user must pick (row didn't name an account). */
        val targets: Map<String, Target?>,
        val choices: List<AccountChoice>,
        val plan: List<StatementImporter.PlannedLine>,
        val summary: StatementImporter.Summary,
    )

    suspend fun preview(statement: Statement, fileName: String?, overrides: Map<String, Target?> = emptyMap()): Preview = withContext(Dispatchers.IO) {
        val known = accounts.all()
        val choices = known.map { AccountChoice(it.key, it.label, it.bankName, it.last4, true) }
        val keys = statement.lines.map { StatementImporter.sourceKey(statement, it) }.distinct()
        val targets = keys.associateWith { key -> if (key in overrides) overrides[key] else defaultTarget(statement, key, known) }
        Preview(statement, fileName, targets, choices, plan(statement, targets), StatementImporter.summarize(plan(statement, targets)))
    }

    private suspend fun plan(statement: Statement, targets: Map<String, Target?>): List<StatementImporter.PlannedLine> {
        val from = statement.lines.minOf { it.dateTime }.minusDays(6)
        val to = statement.lines.maxOf { it.dateTime }.plusDays(6)
        val existing = transactionDao.getTransactionsBetweenDatesList(from, to).filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
        @Suppress("UNCHECKED_CAST")
        return StatementImporter.plan(statement, targets.filterValues { it != null } as Map<String, Target>, existing)
    }

    private fun defaultTarget(statement: Statement, key: String, known: List<ForkAccounts.Account>): Target? {
        val bank = key.substringBefore('|').ifBlank { null }
        val last4 = key.substringAfter('|').ifBlank { null }
        if (last4 == null) return known.singleOrNull()?.let { Target(it.bankName, it.last4) }.takeIf { statement.kind != StatementKind.UPI_APP }
        val sameDigits = known.filter { a -> a.last4 == last4 || (last4.length < 4 && a.last4.endsWith(last4)) }
        val wantCard = statement.kind == StatementKind.CARD
        val match = sameDigits.filter { a -> bank == null || a.bankName.firstWord().equals(bank.firstWord(), true) }
            .sortedByDescending { it.isCreditCard == wantCard }.firstOrNull()
            ?: sameDigits.singleOrNull()?.takeIf { bank == null }
        return match?.let { Target(it.bankName, it.last4) } ?: Target(bank ?: "Imported", last4)
    }

    private fun String.firstWord() = trim().split(Regex("""\s+""")).first()

    data class CommitResult(
        val imported: Int,
        val duplicates: Int,
        val enriched: Int,
        val skipped: Int,
        val failed: Int,
        /** Reconciliation hint: account key, statement figure, app figure as of the statement date. */
        val reconcile: Triple<String, BigDecimal, BigDecimal?>?,
    )

    /**
     * Inserts the chosen lines. [include] lists line indexes to import (new lines by default; ambiguous lines only if
     * the user ticked them). Duplicates enrich the existing SMS row with the statement's merchant name / reference
     * when the SMS one is a raw rail string and the user hasn't edited the row.
     */
    suspend fun commit(preview: Preview, include: Set<Int>): CommitResult = withContext(Dispatchers.IO) {
        val st = preview.statement
        val occ = StatementImporter.occurrences(st.lines)
        ensureAccounts(preview)
        var imported = 0; var failed = 0; var skipped = 0; var enriched = 0
        for (p in preview.plan) {
            val target = p.target
            when {
                target == null -> skipped++
                p.match is Match.Duplicate -> if (enrich((p.match as Match.Duplicate).txnId, p.line.merchant, p.line.reference, st.kind)) enriched++
                p.index !in include -> skipped++
                else -> {
                    val parsed = StatementImporter.toParsed(st, p.line, target, occ[p.index])
                    val r = processor.saveParsedTransaction(parsed, parsed.smsBody)
                    if (r.success) imported++ else if (r.reason?.contains("uplicate") == true) skipped++ else failed++.also { Log.w(TAG, "line ${p.index}: ${r.reason}") }
                }
            }
        }
        val ownKey = st.accountLast4?.let { preview.targets[StatementImporter.sourceKey(st, st.lines.first())] }?.let { LedgerTxn.accountKey(it.bankName, it.last4) }.orEmpty()
        forkDb.statementDao().insert(
            StatementRecordEntity(
                accountKey = ownKey, source = st.source, kind = st.kind.name, fileName = preview.fileName,
                periodFrom = st.periodFrom, periodTo = st.periodTo, statementDate = st.statementDate, dueDate = st.dueDate,
                totalDue = st.totalDue, minDue = st.minDue, creditLimit = st.creditLimit,
                openingBalance = st.openingBalance, closingBalance = st.closingBalance,
                lineCount = st.lines.size, importedCount = imported, duplicateCount = preview.summary.duplicates,
                importedAt = LocalDateTime.now(),
            )
        )
        updateBalance(preview, ownKey)
        ingest.onScanCompleted()
        CommitResult(imported, preview.summary.duplicates, enriched, skipped, failed, reconcileHint(preview, ownKey))
    }

    /** Card statements make their account a credit card; Paytm wallet rows a wallet. New accounts get a balance row. */
    private suspend fun ensureAccounts(preview: Preview) {
        val st = preview.statement
        val dao = forkDb.accountDao()
        for ((key, target) in preview.targets) {
            target ?: continue
            val tKey = LedgerTxn.accountKey(target.bankName, target.last4)
            val role = when {
                st.kind == StatementKind.CARD -> "CREDIT_CARD"
                target.bankName == UpiApp.WALLET || target.bankName == "UPI Lite" -> "WALLET"
                else -> null
            }
            if (role != null && dao.profile(tKey)?.role != role) {
                dao.upsertProfile((dao.profile(tKey) ?: AccountProfileEntity(tKey, role)).copy(role = role))
            }
            if (balances.getLatestBalance(target.bankName, target.last4) == null) {
                val lastLine = st.lines.filter { StatementImporter.sourceKey(st, it) == key }.maxOfOrNull { it.dateTime } ?: LocalDateTime.now()
                balances.insertBalance(
                    AccountBalanceEntity(
                        bankName = target.bankName, accountLast4 = target.last4,
                        balance = when (st.kind) { StatementKind.BANK -> st.closingBalance ?: BigDecimal.ZERO; StatementKind.CARD -> st.totalDue ?: BigDecimal.ZERO; else -> BigDecimal.ZERO },
                        timestamp = lastLine, sourceType = "STATEMENT_IMPORT",
                        isCreditCard = st.kind == StatementKind.CARD, creditLimit = st.creditLimit,
                        isWallet = role == "WALLET",
                        iconName = if (st.kind == StatementKind.CARD) "type_finance_credit_card" else "type_finance_bank",
                    )
                )
            }
        }
    }

    /** A bank statement's closing balance is authoritative as of its last day: record it if newer than what we have. */
    private suspend fun updateBalance(preview: Preview, ownKey: String) {
        val st = preview.statement
        if (st.kind != StatementKind.BANK || ownKey.isEmpty()) return
        val closing = st.closingBalance ?: return
        val bank = ownKey.substringBefore('|'); val last4 = ownKey.substringAfter('|')
        val asOf = (st.lines.maxOf { it.dateTime }.toLocalDate()).atTime(23, 59)
        val latest = balances.getLatestBalance(bank, last4)
        if (latest == null || latest.timestamp.isBefore(asOf)) {
            if (latest?.sourceType == "STATEMENT_IMPORT" && latest.timestamp == asOf) return
            balances.insertBalance(AccountBalanceEntity(bankName = bank, accountLast4 = last4, balance = closing, timestamp = asOf, sourceType = "STATEMENT_IMPORT"))
        }
    }

    private suspend fun enrich(txnId: Long, merchant: String?, reference: String?, kind: StatementKind): Boolean {
        val row = transactionDao.getTransactionById(txnId) ?: return false
        if (row.updatedAt.isAfter(row.createdAt)) return false // user-edited: never touch
        val newMerchant = merchant?.takeIf { kind == StatementKind.UPI_APP && StatementImporter.looksRaw(row.merchantName) && !StatementImporter.looksRaw(it) }
        val newRef = reference?.takeIf { row.reference.isNullOrBlank() }
        if (newMerchant == null && newRef == null) return false
        // Keep updated_at as is: this is not a user edit, and a later Full Resync may re-create the SMS row anyway.
        cashiroDb.openHelper.writableDatabase.execSQL(
            "UPDATE transactions SET merchant_name = COALESCE(?, merchant_name), reference = COALESCE(?, reference) WHERE id = ?",
            arrayOf<Any?>(newMerchant, newRef, txnId),
        )
        return true
    }

    private suspend fun reconcileHint(preview: Preview, ownKey: String): Triple<String, BigDecimal, BigDecimal?>? {
        val st = preview.statement
        if (ownKey.isEmpty()) return null
        return when (st.kind) {
            StatementKind.CARD -> {
                val due = st.totalDue ?: return null
                val asOf = (st.statementDate ?: st.periodTo ?: return null).atTime(23, 59, 59)
                val rows = transactionDao.getTransactionsBetweenDatesList(LocalDateTime.of(2000, 1, 1, 0, 0), asOf)
                    .filter { !it.isDeleted && !it.isSample }.map { it.toLedger() }
                // Read links straight from the DB: the batch pass has just written them, the live snapshot may lag.
                val dao = forkDb.ledgerDao()
                val state = com.ritesh.cashiro.fork.core.ledger.SpendPolicy.State(dao.allMeta().map { it.toCore() }, dao.allLinks().map { it.toCore() })
                Triple(ownKey, due, ledger.snapshot.value.policy.cardOwed(rows, state, setOf(ownKey))[ownKey])
            }
            StatementKind.BANK -> st.closingBalance?.let { Triple(ownKey, it, null) }
            else -> null
        }
    }

    private fun fileName(uri: Uri): String? = runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    }.getOrNull()

    companion object {
        private const val TAG = "ForkStatementImport"
    }
}
