package com.ritesh.cashiro.fork

import com.ritesh.cashiro.fork.core.statement.NarrationClassifier
import com.ritesh.cashiro.data.database.CashiroDatabase
import com.ritesh.cashiro.data.database.dao.TransactionDao
import com.ritesh.cashiro.data.database.entity.TransactionEntity
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.MatchSource
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.core.ledger.TxnLink
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.matching.MatchingEngine
import com.ritesh.cashiro.fork.data.ForkDatabase
import com.ritesh.cashiro.fork.data.ReviewItemEntity
import com.ritesh.cashiro.fork.data.TxnLinkEntity
import com.ritesh.cashiro.fork.data.TxnMetaEntity
import java.time.LocalDateTime
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Runs the pure [MatchingEngine] against the database and persists its outcomes idempotently.
 * Callers hold ForkIngest's mutex, so there is never more than one matching pass at a time.
 */
@Singleton
class ForkMatchers @Inject constructor(
    private val forkDb: ForkDatabase,
    private val cashiroDb: CashiroDatabase,
    private val transactionDao: TransactionDao,
) {
    private val engine = MatchingEngine()

    /**
     * Live insert: match the new row against its neighbourhood. The new row considers older unmatched rows as
     * candidates, so a late leg (NEFT batch, lagging card credit) completes its pair here. Historical rows saved
     * by an inbox scan are skipped and matched by [onBatch] when the scan finishes.
     */
    suspend fun onInserted(row: TransactionEntity) {
        if (row.isDeleted || row.isSample) return
        if (row.smsBody != null && row.dateTime.isBefore(LocalDateTime.now().minus(LIVE_WINDOW))) return
        val nearby = transactionDao.getTransactionsBetweenDatesList(row.dateTime.minus(LOOKBACK), row.dateTime.plus(LOOKAHEAD))
            .filter { !it.isDeleted && !it.isSample }
            .map { it.toLedger() }
        val ctx = context()
        apply(engine.match(row.toLedger(), nearby, ctx), ctx)
    }

    /**
     * A card-payment confirmation with no account of its own (e.g. CRED: "credited towards your HDFC Credit Card")
     * is attributed to the single card account of that bank, so the card's amount owed is cleared.
     */
    suspend fun attributeCardConfirmation(row: TransactionEntity) {
        val meta = forkDb.ledgerDao().meta(row.id) ?: return
        if (meta.tag != "CARD_PAYMENT" || meta.counterAccount != null) return
        val cards = creditCardAccounts() + forkDb.accountDao().allProfiles().filter { it.role == "CREDIT_CARD" }.map { it.accountKey }
        val match = if (!row.accountNumber.isNullOrBlank()) {
            // A bank debit that names the card's last 4 ("CreditCard Payment XX 1234").
            val last4 = NarrationClassifier.cardNamed(row.smsBody.orEmpty()) ?: NarrationClassifier.cardNamed(row.merchantName) ?: return
            cards.filter { it.endsWith("|$last4") && it != LedgerTxn.accountKey(row.bankName, row.accountNumber) }.distinct().singleOrNull() ?: return
        } else {
            val bank = Regex("""(?i)^\s*([A-Za-z]+)""").find(row.merchantName.substringBefore("Credit Card"))?.groupValues?.get(1) ?: return
            cards.filter { it.startsWith(bank, ignoreCase = true) }.distinct().singleOrNull() ?: return
        }
        forkDb.ledgerDao().upsertMeta(meta.copy(counterAccount = match))
    }

    /** After an inbox scan: one chronological pass over everything (order-independent result). */
    suspend fun onBatch() {
        val rows = transactionDao.getTransactionsBetweenDatesList(LocalDateTime.of(2000, 1, 1, 0, 0), LocalDateTime.now().plusDays(1))
            .filter { !it.isDeleted && !it.isSample }
            .map { it.toLedger() }
            .sortedBy { it.dateTime }
        if (rows.isEmpty()) return
        // Confirmations seen before their card account existed (e.g. CRED SMS before the first card SMS).
        forkDb.ledgerDao().allMeta().filter { it.tag == "CARD_PAYMENT" && it.counterAccount == null }.forEach { m ->
            transactionDao.getTransactionById(m.txnId)?.let { attributeCardConfirmation(it) }
        }
        // Load fork state once and keep it current in memory (a first scan can hold thousands of rows).
        val base = context()
        val metas = base.state.metaById.toMutableMap()
        val links = forkDb.ledgerDao().allLinks().map { it.toCore() }.toMutableList()
        var state = base.state
        for ((i, txn) in rows.withIndex()) {
            if (state.linksOf(txn.id).isNotEmpty()) continue
            val ctx = base.copy(state = state)
            val applied = apply(engine.match(txn, neighbourhood(rows, i), ctx), ctx)
            if (applied.isNotEmpty()) {
                applied.forEach { o ->
                    links += o.link
                    o.metas.forEach { m -> if (metas[m.txnId]?.source != MatchSource.MANUAL) metas[m.txnId] = m }
                }
                state = SpendPolicy.State(metas.values, links)
            }
        }
    }

    private fun neighbourhood(sorted: List<LedgerTxn>, index: Int): List<LedgerTxn> {
        val t = sorted[index].dateTime
        val from = t.minus(LOOKBACK)
        val to = t.plus(LOOKAHEAD)
        var lo = index
        while (lo > 0 && sorted[lo - 1].dateTime >= from) lo--
        var hi = index
        while (hi < sorted.lastIndex && sorted[hi + 1].dateTime <= to) hi++
        return sorted.subList(lo, hi + 1)
    }

    private suspend fun context(): MatchingEngine.Context {
        val ledger = forkDb.ledgerDao()
        val metas = ledger.allMeta().map { it.toCore() }
        val links = ledger.allLinks().map { it.toCore() }
        val never = ledger.allNeverMatch().map {
            MatchingEngine.NeverMatchKey.of(it.hashA, it.hashB, LinkType.valueOf(it.type))
        }.toSet()
        val profiles = forkDb.accountDao().allProfiles()
        val cards = profiles.filter { it.role == "CREDIT_CARD" }.map { it.accountKey }.toSet() + creditCardAccounts()
        val own = profiles.flatMap { p -> p.ownIdentifiers.split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() } }.toSet()
        return MatchingEngine.Context(SpendPolicy.State(metas, links), cards, never, own)
    }

    /** Upstream marks credit-card accounts in its balance history. */
    private fun creditCardAccounts(): Set<String> =
        cashiroDb.openHelper.readableDatabase
            .query("SELECT DISTINCT bank_name, account_last4 FROM account_balances WHERE is_credit_card = 1")
            .use { c -> buildSet { while (c.moveToNext()) add(LedgerTxn.accountKey(c.getString(0), c.getString(1))) } }

    /** Persists outcomes; returns the links that were actually inserted. */
    private suspend fun apply(outcomes: List<MatchingEngine.Outcome>, ctx: MatchingEngine.Context): List<MatchingEngine.Outcome.Link> {
        val ledger = forkDb.ledgerDao()
        val reviews = forkDb.reviewDao()
        val inserted = mutableListOf<MatchingEngine.Outcome.Link>()
        for (o in outcomes) when (o) {
            is MatchingEngine.Outcome.Link -> {
                val hashes = o.metas.associate { it.txnId to it.hash }
                val fromHash = hashes[o.link.fromId] ?: transactionDao.getTransactionById(o.link.fromId)?.transactionHash ?: continue
                val toHash = hashes[o.link.toId] ?: transactionDao.getTransactionById(o.link.toId)?.transactionHash ?: continue
                if (ledger.insertLink(o.link.toEntity(fromHash, toHash)) == -1L) continue
                inserted += o
                o.metas.forEach { m ->
                    val existing = ctx.state.metaById[m.txnId]
                    when {
                        existing?.source != MatchSource.MANUAL -> ledger.upsertMeta(m.toEntity())
                        // A manual "reversal/refund pending" is settled by the arriving credit: keep the user's kind.
                        existing.status != m.status -> ledger.upsertMeta(existing.copy(status = m.status, pendingAmount = m.pendingAmount).toEntity())
                    }
                }
                listOf(o.link.fromId, o.link.toId).forEach { id ->
                    REVIEW_TYPES.forEach { type -> reviews.resolveByKey("$type:$id") }
                }
            }
            is MatchingEngine.Outcome.Review -> reviews.insert(
                ReviewItemEntity(
                    type = o.type,
                    txnId = o.txnId,
                    txnHash = transactionDao.getTransactionById(o.txnId)?.transactionHash,
                    candidates = o.candidates.joinToString(","),
                    message = o.message,
                    dedupeKey = o.dedupeKey,
                )
            )
        }
        return inserted
    }

    companion object {
        private val LOOKBACK = java.time.Duration.ofDays(61)
        private val LOOKAHEAD = java.time.Duration.ofDays(3)
        private val LIVE_WINDOW = java.time.Duration.ofDays(2)
        val REVIEW_TYPES = listOf("POSSIBLE_TRANSFER", "LINK_REFUND", "LINK_REVERSAL", "CONFIRM_CARD_PAYMENT")
    }
}

fun TxnLink.toEntity(fromHash: String, toHash: String) = TxnLinkEntity(
    fromId = fromId, toId = toId, fromHash = fromHash, toHash = toHash, type = type.name, amount = amount,
    source = source.name, confidence = confidence, reason = reason,
)

fun TxnMeta.toEntity() = TxnMetaEntity(
    txnId = txnId, txnHash = hash, kind = kind.name, tag = tag?.name, source = source.name, status = status.name,
    pendingAmount = pendingAmount, statusSince = statusSince, counterAccount = counterAccount, updatedAt = LocalDateTime.now(),
)
