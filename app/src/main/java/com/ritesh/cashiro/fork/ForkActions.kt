package com.ritesh.cashiro.fork

import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.data.database.entity.TransactionType
import com.ritesh.cashiro.domain.usecase.AddTransactionUseCase
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.TxnStatus
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.NeverMatchEntity
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Every manual money-flow decision. All of them are recorded with source = MANUAL, which automatic matching and
 * re-parsing never overwrite; unlinking records a never-match pair so the same link is never proposed again.
 */
@Singleton
class ForkActions @Inject constructor(
    private val forkDb: ForkDatabase,
    private val transactionDao: TransactionDao,
    private val addTransaction: AddTransactionUseCase,
) {
    private val mutex = Mutex()
    private val ledger get() = forkDb.ledgerDao()

    data class TxnView(
        val txn: TransactionEntity,
        val kind: TxnKind?,
        val meta: TxnMetaEntity?,
        val links: List<Pair<TxnLinkEntity, TransactionEntity?>>,
    )

    suspend fun view(txnId: Long): TxnView? {
        val txn = transactionDao.getTransactionById(txnId) ?: return null
        val meta = ledger.meta(txnId)
        val links = ledger.linksOf(txnId).map { l ->
            l to transactionDao.getTransactionById(if (l.fromId == txnId) l.toId else l.fromId)
        }
        val kind = meta?.let { TxnKind.valueOf(it.kind) } ?: com.ritesh.cashiro.fork.core.ledger.derivedKind(txn.transactionType.name)
        return TxnView(txn, kind, meta, links)
    }

    /** Override the kind of one transaction (e.g. "this is an investment", "this is a transfer"). */
    suspend fun setKind(txnId: Long, kind: TxnKind, tag: KindTag? = null, counterAccount: String? = null) = mutex.withLock {
        val txn = transactionDao.getTransactionById(txnId) ?: return@withLock
        val existing = ledger.meta(txnId)
        ledger.upsertMeta(
            (existing ?: TxnMetaEntity(txnId, txn.transactionHash, kind.name)).copy(
                kind = kind.name, tag = tag?.name, source = MANUAL, counterAccount = counterAccount ?: existing?.counterAccount,
                updatedAt = LocalDateTime.now(),
            )
        )
        resolveReviews(txnId)
    }

    /** Undo a manual kind: the row goes back to automatic classification. */
    suspend fun resetKind(txnId: Long) = mutex.withLock { ledger.deleteMeta(txnId) }

    /** Link two transactions by hand. */
    suspend fun link(fromId: Long, toId: Long, type: LinkType, amount: BigDecimal? = null) = mutex.withLock {
        val from = transactionDao.getTransactionById(fromId) ?: return@withLock
        val to = transactionDao.getTransactionById(toId) ?: return@withLock
        val linkAmount = amount ?: minOf(from.amount, to.amount)
        ledger.insertLink(
            TxnLinkEntity(fromId = fromId, toId = toId, fromHash = from.transactionHash, toHash = to.transactionHash,
                type = type.name, amount = linkAmount, source = MANUAL, reason = "manual")
        )
        when (type) {
            LinkType.TRANSFER -> { manualMeta(from, TxnKind.TRANSFER); manualMeta(to, TxnKind.TRANSFER) }
            LinkType.CARD_PAYMENT -> { manualMeta(from, TxnKind.TRANSFER, KindTag.CARD_PAYMENT); manualMeta(to, TxnKind.TRANSFER, KindTag.CARD_PAYMENT) }
            LinkType.REFUND -> { manualMeta(to, TxnKind.REFUND); settle(from) }
            LinkType.REVERSAL -> { manualMeta(to, TxnKind.REVERSAL); settle(from) }
            LinkType.IPO -> {}
            LinkType.REIMBURSEMENT -> manualMeta(to, TxnKind.REFUND)
        }
        resolveReviews(fromId); resolveReviews(toId)
    }

    /**
     * Break a link. Both rows go back to plain expense/income (MANUAL, so matching leaves them alone) and the pair
     * is remembered so it is never auto-linked again.
     */
    suspend fun unlink(link: TxnLinkEntity) = mutex.withLock {
        ledger.deleteLink(link)
        val (a, b) = if (link.fromHash <= link.toHash) link.fromHash to link.toHash else link.toHash to link.fromHash
        ledger.insertNeverMatch(NeverMatchEntity(a, b, link.type))
        listOf(link.fromId, link.toId).forEach { id ->
            val txn = transactionDao.getTransactionById(id) ?: return@forEach
            val plain = if (txn.toLedger().direction == Direction.CREDIT) TxnKind.INCOME else TxnKind.EXPENSE
            manualMeta(txn, plain)
        }
    }

    /**
     * "Mark as self-transfer": link with the matching leg in [otherAccountKey] if one exists (same amount, opposite
     * direction, within 3 days); otherwise create the missing leg there when [createMissingLeg] is set.
     * Returns the id of the other leg, or null when nothing was linked.
     */
    suspend fun markSelfTransfer(txnId: Long, otherBank: String, otherLast4: String, createMissingLeg: Boolean): Long? {
        val txn = transactionDao.getTransactionById(txnId) ?: return null
        val lt = txn.toLedger()
        val candidate = transactionDao.getTransactionsBetweenDatesList(txn.dateTime.minusDays(3), txn.dateTime.plusDays(3))
            .filter { !it.isDeleted && it.id != txnId && it.bankName == otherBank && it.accountNumber == otherLast4 }
            .filter { it.amount.compareTo(txn.amount) == 0 && it.toLedger().direction != lt.direction }
            .minByOrNull { Duration.between(it.dateTime, txn.dateTime).abs() }
        val otherId = candidate?.id ?: if (createMissingLeg) {
            addTransaction.execute(
                amount = txn.amount,
                merchant = "Self transfer",
                category = TRANSFER_CATEGORY,
                type = if (lt.direction == Direction.DEBIT) TransactionType.INCOME else TransactionType.EXPENSE,
                date = txn.dateTime,
                notes = "Created by Cashiro K for a self-transfer with no SMS",
                bankName = otherBank,
                accountLast4 = otherLast4,
                createSubscription = false,
            )
        } else null
        otherId ?: run { setKind(txnId, TxnKind.TRANSFER, counterAccount = "$otherBank|$otherLast4"); return null }
        val (from, to) = if (lt.direction == Direction.DEBIT) txnId to otherId else otherId to txnId
        link(from, to, LinkType.TRANSFER)
        return otherId
    }

    /** "Mark as card bill payment" for a bank debit, optionally naming the card. */
    suspend fun markCardPayment(txnId: Long, cardAccountKey: String?) =
        setKind(txnId, TxnKind.TRANSFER, KindTag.CARD_PAYMENT, counterAccount = cardAccountKey)

    /**
     * "Mark reversed" / "Mark refunded". With [creditTxnId] the credit is linked now; without it the payment is
     * marked pending and auto-links when the credit SMS arrives (a reminder fires if it never does).
     */
    suspend fun markReturned(txnId: Long, type: LinkType, amount: BigDecimal?, creditTxnId: Long?) {
        require(type == LinkType.REVERSAL || type == LinkType.REFUND)
        if (creditTxnId != null) return link(txnId, creditTxnId, type, amount)
        mutex.withLock {
            val txn = transactionDao.getTransactionById(txnId) ?: return@withLock
            val existing = ledger.meta(txnId)
            ledger.upsertMeta(
                (existing ?: TxnMetaEntity(txnId, txn.transactionHash, TxnKind.EXPENSE.name)).copy(
                    source = MANUAL,
                    status = if (type == LinkType.REVERSAL) TxnStatus.REVERSAL_PENDING.name else TxnStatus.REFUND_PENDING.name,
                    pendingAmount = amount ?: txn.amount,
                    statusSince = LocalDateTime.now(),
                    updatedAt = LocalDateTime.now(),
                )
            )
        }
    }

    /** "Split with friends": you paid [othersOwe] on their behalf; paybacks will be linked to this expense. */
    suspend fun markSplit(txnId: Long, othersOwe: BigDecimal) = mutex.withLock {
        val txn = transactionDao.getTransactionById(txnId) ?: return@withLock
        val existing = ledger.meta(txnId)
        ledger.upsertMeta(
            (existing ?: TxnMetaEntity(txnId, txn.transactionHash, TxnKind.EXPENSE.name)).copy(
                source = MANUAL, status = TxnStatus.SPLIT_PENDING.name, pendingAmount = othersOwe.min(txn.amount),
                statusSince = LocalDateTime.now(), updatedAt = LocalDateTime.now(),
            )
        )
    }

    /** "Someone paying me back": [creditId] repays (part of) the shared expense [expenseId]. */
    suspend fun linkPayback(creditId: Long, expenseId: Long) = mutex.withLock {
        val credit = transactionDao.getTransactionById(creditId) ?: return@withLock
        val expense = transactionDao.getTransactionById(expenseId) ?: return@withLock
        val meta = ledger.meta(expenseId)
        val received = ledger.linksOf(expenseId).filter { it.type == LinkType.REIMBURSEMENT.name && it.fromId == expenseId }
            .fold(BigDecimal.ZERO) { a, l -> a + l.amount }
        val owed = meta?.pendingAmount ?: expense.amount
        val amount = credit.amount.min((owed - received).max(BigDecimal.ZERO)).takeIf { it.signum() > 0 } ?: credit.amount
        manualMeta(credit, TxnKind.REFUND)
        ledger.insertLink(
            TxnLinkEntity(fromId = expense.id, toId = credit.id, fromHash = expense.transactionHash, toHash = credit.transactionHash,
                type = LinkType.REIMBURSEMENT.name, amount = amount, source = MANUAL, reason = "Paid back")
        )
        if (meta != null && received + amount >= owed) {
            // Everyone has paid: keep the split amount for display, close the open status.
            ledger.upsertMeta(meta.copy(status = TxnStatus.NONE.name, updatedAt = LocalDateTime.now()))
        }
        forkDb.reviewDao().resolveByKey("SPLIT_PAYBACK:$creditId")
    }

    /** Open shared expenses that [creditId] could be paying back (newest first). */
    suspend fun paybackCandidates(creditId: Long): List<Pair<TransactionEntity, BigDecimal>> {
        val credit = transactionDao.getTransactionById(creditId) ?: return emptyList()
        val metas = ledger.allMeta().filter { it.status == TxnStatus.SPLIT_PENDING.name }
        if (metas.isEmpty()) return emptyList()
        val rows = metas.mapNotNull { transactionDao.getTransactionById(it.txnId) }.filter { !it.isDeleted }
        val state = com.ritesh.cashiro.fork.core.ledger.SpendPolicy.State(
            metas.map { it.toCore() }, ledger.allLinks().filter { it.type == LinkType.REIMBURSEMENT.name }.map { it.toCore() },
        )
        return com.ritesh.cashiro.fork.core.ledger.Splits.candidates(credit.toLedger(), rows.map { it.toLedger() }, state, java.time.Duration.ofDays(120))
            .mapNotNull { o -> rows.firstOrNull { it.id == o.expense.id }?.let { it to o.remaining } }
    }

    suspend fun clearPending(txnId: Long) = mutex.withLock {
        ledger.meta(txnId)?.let { ledger.upsertMeta(it.copy(status = TxnStatus.NONE.name, pendingAmount = null, statusSince = null)) }
    }

    /** Credits that could be the reversal/refund of [txnId] (same account, after it, amount ≤ original). */
    suspend fun returnCandidates(txnId: Long, type: LinkType): List<TransactionEntity> {
        val txn = transactionDao.getTransactionById(txnId) ?: return emptyList()
        val days = if (type == LinkType.REVERSAL) 7L else 90L
        return transactionDao.getTransactionsBetweenDatesList(txn.dateTime, txn.dateTime.plusDays(days))
            .filter { !it.isDeleted && it.id != txnId && it.accountNumber == txn.accountNumber && it.bankName == txn.bankName }
            .filter { it.toLedger().direction == Direction.CREDIT && it.amount <= txn.amount }
            .sortedBy { it.dateTime }
            .take(20)
    }

    private suspend fun manualMeta(txn: TransactionEntity, kind: TxnKind, tag: KindTag? = null) {
        val existing = ledger.meta(txn.id)
        ledger.upsertMeta(
            (existing ?: TxnMetaEntity(txn.id, txn.transactionHash, kind.name)).copy(
                kind = kind.name, tag = tag?.name ?: existing?.tag?.takeIf { kind == TxnKind.TRANSFER }, source = MANUAL,
                updatedAt = LocalDateTime.now(),
            )
        )
    }

    /** The original of a reversal/refund: clears any pending status and pins it as a plain expense. */
    private suspend fun settle(original: TransactionEntity) {
        val existing = ledger.meta(original.id)
        ledger.upsertMeta(
            (existing ?: TxnMetaEntity(original.id, original.transactionHash, TxnKind.EXPENSE.name)).copy(
                status = TxnStatus.NONE.name, pendingAmount = null, statusSince = null, updatedAt = LocalDateTime.now(),
            )
        )
    }

    private suspend fun resolveReviews(txnId: Long) {
        val reviews = forkDb.reviewDao()
        (ForkMatchers.REVIEW_TYPES + listOf("REVERSAL_OVERDUE", "REFUND_OVERDUE")).forEach { reviews.resolveByKey("$it:$txnId") }
    }

    companion object {
        const val MANUAL = "MANUAL"
        const val TRANSFER_CATEGORY = "Transfer"
    }
}
