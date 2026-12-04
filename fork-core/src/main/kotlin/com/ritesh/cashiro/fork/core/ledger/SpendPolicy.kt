package com.ritesh.cashiro.fork.core.ledger

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import java.math.BigDecimal
import java.time.LocalDateTime

/**
 * The single definition of what counts as spend, income and investment.
 *
 * Upstream screens total transactions by `transactionType`. Instead of rewriting every screen, the fork gives
 * each row an *effective* upstream type/amount/category that those screens already total correctly:
 *
 * | fork kind                         | effective type | effective amount          |
 * |-----------------------------------|----------------|---------------------------|
 * | EXPENSE / INCOME / INVESTMENT     | unchanged      | unchanged                 |
 * | TRANSFER, BLOCK, UNBLOCK, ADJUSTMENT | TRANSFER    | unchanged (excluded)      |
 * | REVERSAL linked to its original   | TRANSFER (both)| excluded, nets to zero    |
 * | REFUND (or unlinked REVERSAL)     | EXPENSE        | negative, original's category |
 *
 * Stored rows are never rewritten, so upstream balance maths keeps using the real direction.
 */
class SpendPolicy(
    private val settings: Settings = Settings(),
) {
    data class Settings(
        /** UPI Lite top-ups count as spend (true) or as a transfer to the UPI Lite wallet (false). */
        val upiLiteTopUpIsSpend: Boolean = true,
        /** Amazon Pay top-ups count as spend (true) or as a transfer to the wallet account (false). */
        val walletTopUpIsSpend: Boolean = false,
    )

    data class Effective(
        val type: String,
        /** Positive for normal rows; negative for refunds that reduce spend. */
        val amount: BigDecimal,
        val category: String,
        val dateTime: LocalDateTime,
        val kind: TxnKind?,
    )

    /** Fork state for a whole set of rows, indexed for fast lookups. */
    class State(metas: Collection<TxnMeta>, links: Collection<TxnLink>) {
        val metaById: Map<Long, TxnMeta> = metas.associateBy { it.txnId }
        val linksFrom: Map<Long, List<TxnLink>> = links.groupBy { it.fromId }
        val linksTo: Map<Long, List<TxnLink>> = links.groupBy { it.toId }

        fun linksOf(id: Long): List<TxnLink> = linksFrom[id].orEmpty() + linksTo[id].orEmpty()

        companion object {
            val EMPTY = State(emptyList(), emptyList())
        }
    }

    fun kindOf(txn: LedgerTxn, state: State): TxnKind? = state.metaById[txn.id]?.kind ?: derivedKind(txn.upstreamType)

    /**
     * Effective view of [txn], or null when the fork has nothing to change (the row is used as-is).
     * [lookup] resolves linked originals (for a refund's category / month).
     */
    fun effective(txn: LedgerTxn, state: State, lookup: (Long) -> LedgerTxn?): Effective? {
        val meta = state.metaById[txn.id]
        val kind = meta?.kind ?: return null // no fork state: upstream behaviour unchanged
        val links = state.linksOf(txn.id)

        fun same(type: String = txn.upstreamType) = Effective(type, txn.amount, txn.category, txn.dateTime, kind)
        fun excluded() = Effective(UpstreamType.TRANSFER, txn.amount, txn.category, txn.dateTime, kind)

        return when (kind) {
            TxnKind.EXPENSE -> when {
                meta.tag == KindTag.UPI_LITE_TOPUP && !settings.upiLiteTopUpIsSpend -> excluded()
                // A payment whose reversal is linked: the pair nets to zero and leaves spend.
                links.any { it.type == LinkType.REVERSAL && it.fromId == txn.id && isFullReversal(it, txn) } -> excluded()
                txn.upstreamType == UpstreamType.CREDIT || txn.upstreamType == UpstreamType.EXPENSE -> same()
                else -> same(UpstreamType.EXPENSE)
            }
            TxnKind.INCOME -> if (txn.upstreamType == UpstreamType.INCOME) same() else same(UpstreamType.INCOME)
            TxnKind.INVESTMENT -> same(UpstreamType.INVESTMENT)
            TxnKind.TRANSFER -> when {
                meta.tag == KindTag.WALLET_TOPUP && settings.walletTopUpIsSpend -> same(UpstreamType.EXPENSE)
                else -> excluded()
            }
            TxnKind.BLOCK, TxnKind.UNBLOCK, TxnKind.ADJUSTMENT -> excluded()
            TxnKind.REVERSAL -> {
                val link = links.firstOrNull { it.type == LinkType.REVERSAL && it.toId == txn.id }
                val original = link?.let { lookup(it.fromId) }
                when {
                    original != null && isFullReversal(link, original) -> excluded()
                    else -> reduction(txn, original, kind) // partial or unlinked reversal reduces spend
                }
            }
            TxnKind.REFUND -> {
                val original = links.firstOrNull { it.type == LinkType.REFUND && it.toId == txn.id }?.let { lookup(it.fromId) }
                reduction(txn, original, kind)
            }
        }
    }

    private fun isFullReversal(link: TxnLink, original: LedgerTxn) = link.amount.compareTo(original.amount) >= 0

    private fun reduction(txn: LedgerTxn, original: LedgerTxn?, kind: TxnKind) = Effective(
        type = if (original?.upstreamType == UpstreamType.CREDIT) UpstreamType.CREDIT else UpstreamType.EXPENSE,
        amount = txn.amount.negate(),
        category = original?.category ?: txn.category,
        dateTime = txn.dateTime, // a refund reduces spend in the month it arrives (closed months stay stable)
        kind = kind,
    )

    /** Totals over effective values — what every screen should show. */
    data class Totals(val spend: BigDecimal, val income: BigDecimal, val investment: BigDecimal)

    fun totals(txns: List<LedgerTxn>, state: State): Totals {
        val byId = txns.associateBy { it.id }
        var spend = BigDecimal.ZERO
        var income = BigDecimal.ZERO
        var investment = BigDecimal.ZERO
        for (t in txns) {
            val e = effective(t, state, byId::get)
            val type = e?.type ?: t.upstreamType
            val amount = e?.amount ?: t.amount
            when (type) {
                UpstreamType.EXPENSE, UpstreamType.CREDIT, UpstreamType.LENT -> spend += amount
                UpstreamType.INCOME, UpstreamType.BORROWED -> income += amount
                UpstreamType.INVESTMENT -> investment += amount
            }
        }
        return Totals(spend, income, investment)
    }

    /**
     * Amount owed on each credit card: card spends − card refunds/reversals − bill payments received.
     * Keyed by card account key. Interest/fees are card EXPENSE rows, so they are included.
     */
    fun cardOwed(txns: List<LedgerTxn>, state: State, cardAccounts: Set<String>): Map<String, BigDecimal> {
        val owed = cardAccounts.associateWith { BigDecimal.ZERO }.toMutableMap()
        for (t in txns) {
            val key = t.accountKey
            if (key !in cardAccounts) continue
            val kind = kindOf(t, state)
            val delta = when {
                kind == TxnKind.EXPENSE -> t.amount
                kind == TxnKind.REFUND || kind == TxnKind.REVERSAL -> t.amount.negate()
                kind == TxnKind.TRANSFER && t.direction == Direction.CREDIT -> t.amount.negate() // payment received
                else -> BigDecimal.ZERO
            }
            owed[key] = owed.getValue(key) + delta
        }
        // Bank-side bill payments linked to a card with no card-side SMS.
        for (t in txns) {
            val links = state.linksFrom[t.id].orEmpty().filter { it.type == LinkType.CARD_PAYMENT }
            for (l in links) {
                val cardKey = txns.firstOrNull { it.id == l.toId }?.accountKey ?: continue
                if (cardKey in cardAccounts && txns.none { it.id == l.toId && it.direction == Direction.CREDIT }) {
                    owed[cardKey] = owed.getValue(cardKey) - l.amount
                }
            }
        }
        return owed
    }
}
