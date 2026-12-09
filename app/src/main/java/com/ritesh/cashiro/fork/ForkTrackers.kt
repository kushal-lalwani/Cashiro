package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.domain.usecase.AddTransactionUseCase
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.trackers.Ipo
import com.ritesh.cashiro.fork.core.trackers.IpoStatus
import com.ritesh.cashiro.fork.core.trackers.IpoNames
import com.ritesh.cashiro.fork.core.trackers.IpoTracker
import com.ritesh.cashiro.fork.core.trackers.SipPlan
import com.ritesh.cashiro.fork.core.trackers.SipTracker
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.IpoApplicationEntity
import com.ritesh.cashiro.fork.data.ReviewItemEntity
import com.ritesh.cashiro.fork.data.SipPlanEntity
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import java.math.BigDecimal
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.YearMonth
import javax.inject.Inject
import javax.inject.Singleton

/** IPO applications and SIP plans: automatic tracking from SMS plus the manual buttons. */
@Singleton
class ForkTrackers @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val addTransaction: AddTransactionUseCase,
    private val accounts: ForkAccountInference,
) {
    private val ipoTracker = IpoTracker()
    private val sipTracker = SipTracker()
    private val tracker get() = forkDb.trackerDao()

    // ------------------------------------------------------------------ IPO

    /** Called for every inserted/matched row (live and batch). */
    suspend fun onRow(row: TransactionEntity) {
        val meta = forkDb.ledgerDao().meta(row.id)
        val kind = meta?.kind
        val lt = row.toLedger()
        val existing = tracker.allIpos().map { it.toCore() }
        val name = row.merchantName.takeIf { it.isNotBlank() && !it.startsWith("your", true) }
        val decision = when {
            kind == TxnKind.BLOCK.name -> ipoTracker.onBlock(lt, name.takeIf { meta.tag == KindTag.IPO.name }, existing)
            kind == TxnKind.UNBLOCK.name -> ipoTracker.onUnblock(lt, existing, name)
            lt.direction == com.ritesh.cashiro.fork.core.ledger.Direction.DEBIT && meta?.source != "MANUAL" &&
                (kind == null || kind == TxnKind.EXPENSE.name || kind == TxnKind.INVESTMENT.name) -> {
                val named = ipoTracker.onNamedDebit(lt, existing, name)
                when {
                    named != IpoTracker.Decision.None -> {
                        // "Your A/c has been debited towards <company>": the allotment, an investment.
                        forkDb.ledgerDao().upsertMeta(TxnMetaEntity(row.id, row.transactionHash, TxnKind.INVESTMENT.name, KindTag.IPO.name, source = "AUTO"))
                        named
                    }
                    (kind == TxnKind.INVESTMENT.name || row.transactionType == TransactionType.INVESTMENT) && IpoTracker.looksLikeAllotment(row.smsBody) ->
                        ipoTracker.onAllotmentDebit(lt, existing)
                    else -> IpoTracker.Decision.None
                }
            }
            else -> IpoTracker.Decision.None
        }
        apply(decision, sourceRow = row)
    }

    private suspend fun apply(decision: IpoTracker.Decision, sourceRow: TransactionEntity?) {
        when (decision) {
            is IpoTracker.Decision.Create -> tracker.upsertIpo(decision.ipo.toEntity())
            is IpoTracker.Decision.Replace -> {
                release(decision.released, sourceRow?.dateTime ?: LocalDateTime.now(), "IPO release (mandate re-created)")
                tracker.upsertIpo(decision.created.toEntity())
            }
            is IpoTracker.Decision.Update -> {
                val adoptTo = decision.adoptAccount
                if (sourceRow != null && adoptTo != null) accounts.adopt(sourceRow, adoptTo)
                if (decision.needsSyntheticUnblock) {
                    release(decision.ipo, sourceRow?.dateTime ?: LocalDateTime.now(), "IPO release")
                } else tracker.upsertIpo(decision.ipo.toEntity())
                if (sourceRow != null) linkToBlock(decision.ipo, sourceRow)
            }
            is IpoTracker.Decision.Ambiguous -> forkDb.reviewDao().insert(
                ReviewItemEntity(
                    type = "IPO_STATUS", txnId = decision.txnId, txnHash = sourceRow?.transactionHash,
                    message = "Several blocked IPOs match this amount — open IPO applications to choose.",
                    dedupeKey = "IPO_STATUS:${decision.txnId}",
                )
            )
            IpoTracker.Decision.None -> {}
        }
    }

    /** Books the release of the full blocked amount on the block's account and saves the settled IPO. */
    private suspend fun release(ipo: Ipo, date: LocalDateTime, label: String) {
        if (ipo.accountKey.substringAfter('|').isBlank()) {
            // The block named no account, so it never lowered a balance: nothing to book back.
            tracker.upsertIpo(ipo.toEntity())
            return
        }
        val unblockId = synthetic(ipo, ipo.amountBlocked, TransactionType.INCOME, TxnKind.UNBLOCK, label, date)
        val hash = transactionDao.getTransactionById(unblockId)?.transactionHash
        tracker.upsertIpo(ipo.copy(unblockHash = hash).toEntity())
        forkDb.reviewDao().resolveByKey("IPO_OVERDUE:${ipo.id}")
    }

    /**
     * Applications still blocked [IpoTracker]'s release window after the block, as of [asOf]: no allotment debit
     * and no release SMS (Axis sends neither for a non-allotment), so the money is back. "Mark allotted" undoes it.
     */
    suspend fun releaseStale(asOf: LocalDateTime = LocalDateTime.now()) {
        val existing = tracker.allIpos().map { it.toCore() }
        for (ipo in ipoTracker.assumeReleased(existing, asOf)) {
            release(ipo, ipoTracker.assumedReleaseDate(ipo, asOf), "IPO release (no allotment)")
        }
    }

    private suspend fun linkToBlock(ipo: Ipo, row: TransactionEntity) {
        val blockHash = ipo.blockHash ?: return
        val block = transactionDao.getTransactionByHash(blockHash) ?: return
        forkDb.ledgerDao().insertLink(
            TxnLinkEntity(fromId = block.id, toId = row.id, fromHash = block.transactionHash, toHash = row.transactionHash,
                type = LinkType.IPO.name, amount = row.amount, source = "AUTO", reason = "IPO ${ipo.displayName}")
        )
    }

    /** After an inbox scan: replay IPO events chronologically (idempotent by transaction hash). */
    suspend fun onBatch() {
        val rows = transactionDao.getTransactionsBetweenDatesList(LocalDateTime.now().minusYears(3), LocalDateTime.now().plusDays(1))
            .filter { !it.isDeleted && !it.isSample }
        val metas = forkDb.ledgerDao().allMeta().associateBy { it.txnId }
        val blockNames = rows.filter { metas[it.id]?.kind == TxnKind.BLOCK.name }.map { it.merchantName }.distinct()
        rows.filter { r ->
            val k = metas[r.id]?.kind
            k == TxnKind.BLOCK.name || k == TxnKind.UNBLOCK.name || IpoTracker.looksLikeAllotment(r.smsBody) ||
                (r.transactionType != TransactionType.INCOME && blockNames.any { IpoNames.matches(it, r.merchantName) })
        }.sortedBy { it.dateTime }.forEach {
            releaseStale(asOf = it.dateTime)
            onRow(it)
        }
        releaseStale()
    }

    /** "Add IPO" for an application with no SMS: books the block on the account. */
    suspend fun addIpo(name: String?, bankName: String, last4: String, amount: BigDecimal, date: LocalDateTime) {
        val draft = Ipo(0, name, LedgerTxn.accountKey(bankName, last4), amount, date, IpoStatus.BLOCKED, source = "MANUAL")
        val blockId = synthetic(draft, amount, TransactionType.EXPENSE, TxnKind.BLOCK, "IPO block", date)
        tracker.upsertIpo(draft.copy(blockHash = transactionDao.getTransactionById(blockId)?.transactionHash).toEntity())
    }

    suspend fun markUnblocked(ipo: Ipo) {
        if (ipo.status != IpoStatus.BLOCKED) return
        val id = synthetic(ipo, ipo.amountBlocked, TransactionType.INCOME, TxnKind.UNBLOCK, "IPO release")
        tracker.upsertIpo(ipo.copy(status = IpoStatus.UNBLOCKED, unblockHash = transactionDao.getTransactionById(id)?.transactionHash, source = "MANUAL").toEntity())
        forkDb.reviewDao().resolveByKey("IPO_OVERDUE:${ipo.id}")
    }

    /** "Mark allotted": INVESTMENT for the allotted amount + release of the block (net balance change − allotted). */
    suspend fun markAllotted(ipo: Ipo, amount: BigDecimal) {
        if (ipo.status == IpoStatus.UNBLOCKED && ipo.source == "ASSUMED") {
            // The block was already released automatically: only the investment is missing.
            val investId = synthetic(ipo, amount, TransactionType.INVESTMENT, TxnKind.INVESTMENT, "IPO allotment")
            tracker.upsertIpo(ipoTracker.allot(ipo, amount).copy(allotHash = transactionDao.getTransactionById(investId)?.transactionHash, source = "MANUAL").toEntity())
            return
        }
        if (ipo.status != IpoStatus.BLOCKED) return
        val investId = synthetic(ipo, amount, TransactionType.INVESTMENT, TxnKind.INVESTMENT, "IPO allotment")
        val releaseId = synthetic(ipo, ipo.amountBlocked, TransactionType.INCOME, TxnKind.UNBLOCK, "IPO release")
        tracker.upsertIpo(
            ipoTracker.allot(ipo, amount).copy(
                allotHash = transactionDao.getTransactionById(investId)?.transactionHash,
                unblockHash = transactionDao.getTransactionById(releaseId)?.transactionHash,
                source = "MANUAL",
            ).toEntity()
        )
        forkDb.reviewDao().resolveByKey("IPO_OVERDUE:${ipo.id}")
    }

    suspend fun rename(ipo: Ipo, name: String) = tracker.upsertIpo(ipo.copy(name = name.trim()).toEntity())
    suspend fun delete(ipo: Ipo) = tracker.deleteIpo(ipo.id)
    suspend fun ipos(): List<Ipo> = tracker.allIpos().map { it.toCore() }
    fun overdue(all: List<Ipo>, now: LocalDateTime) = ipoTracker.overdue(all, now)

    private suspend fun synthetic(
        ipo: Ipo, amount: BigDecimal, type: TransactionType, kind: TxnKind, label: String, date: LocalDateTime = LocalDateTime.now(),
    ): Long {
        val (bank, last4) = ipo.accountKey.split('|', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        val id = addTransaction.execute(
            amount = amount,
            merchant = "$label: ${ipo.displayName}",
            category = "Investments",
            type = type,
            date = date,
            notes = "Created by Cashiro K IPO tracker",
            bankName = bank,
            accountLast4 = last4,
            createSubscription = false,
        )
        val hash = transactionDao.getTransactionById(id)?.transactionHash ?: return id
        forkDb.ledgerDao().upsertMeta(TxnMetaEntity(id, hash, kind.name, KindTag.IPO.name, source = "MANUAL"))
        return id
    }

    // ------------------------------------------------------------------ SIP

    /** SIP plans from investment debits tagged SIP (automatic or "Mark as SIP"). */
    suspend fun sipPlans(): List<SipPlan> {
        val metas = forkDb.ledgerDao().allMeta().filter { it.tag == KindTag.SIP.name && it.kind == TxnKind.INVESTMENT.name }
        val rows = metas.mapNotNull { transactionDao.getTransactionById(it.txnId) }.filter { !it.isDeleted }.map { it.toLedger() }
        val names = tracker.allSips().associate { it.groupKey to it.name }
        return sipTracker.plans(rows, names)
    }

    fun sipStatus(plan: SipPlan, month: YearMonth, today: LocalDate = LocalDate.now()) = sipTracker.status(plan, month, today)

    suspend fun renameSip(plan: SipPlan, name: String) {
        val existing = tracker.allSips().firstOrNull { it.groupKey == plan.groupKey }
        tracker.upsertSip(
            (existing ?: SipPlanEntity(name = name, groupKey = plan.groupKey, amount = plan.amount, debitDay = plan.debitDay,
                accountKey = plan.accountKey, startDate = plan.debits.first().dateTime.toLocalDate())).copy(name = name.trim())
        )
    }
}

fun IpoApplicationEntity.toCore() = Ipo(
    id = id, name = name, accountKey = accountKey, amountBlocked = amountBlocked, blockDate = blockDate,
    status = IpoStatus.valueOf(status), allotted = allottedAmount, mandateRef = mandateRef,
    blockHash = blockTxnHash, unblockHash = unblockTxnHash, allotHash = allotTxnHash, source = source,
)

fun Ipo.toEntity() = IpoApplicationEntity(
    id = id, name = name, accountKey = accountKey, amountBlocked = amountBlocked, blockDate = blockDate, status = status.name,
    allottedAmount = allotted, mandateRef = mandateRef, blockTxnHash = blockHash, unblockTxnHash = unblockHash,
    allotTxnHash = allotHash, source = source, updatedAt = LocalDateTime.now(),
)
