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
            TxnKind.INVESTMENT -> when {
                // An investment payment returned in full (e.g. broker payment reversed) nets to zero.
                links.any { it.type == LinkType.REVERSAL && it.fromId == txn.id && isFullReversal(it, txn) } -> excluded()
                else -> same(UpstreamType.INVESTMENT)
            }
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
                val original = links.firstOrNull { (it.type == LinkType.REFUND || it.type == LinkType.REIMBURSEMENT) && it.toId == txn.id }
                    ?.let { lookup(it.fromId) }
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
     * Amount owed on each credit card: card spends − card refunds/reversals − bill payments.
     *
     * One bill payment can appear as up to three SMS (bank debit, CRED confirmation, card "payment received").
     * Rows linked by CARD_PAYMENT links form one payment event, counted once, against the card identified by a
     * row on the card account or by a row's `counterAccount`. Interest/fees are card EXPENSE rows (included).
     */
    fun cardOwed(txns: List<LedgerTxn>, state: State, cardAccounts: Set<String>): Map<String, BigDecimal> =
        cardActivity(txns, state, cardAccounts).mapValues { (_, a) -> a.spends - a.credits - a.payments }

    /** Per card: spends (incl. charges and debit adjustments), refunds/reversals/credit adjustments, payments. */
    data class CardActivity(val spends: BigDecimal, val credits: BigDecimal, val payments: BigDecimal) {
        companion object { val ZERO = CardActivity(BigDecimal.ZERO, BigDecimal.ZERO, BigDecimal.ZERO) }
    }

    fun cardActivity(txns: List<LedgerTxn>, state: State, cardAccounts: Set<String>): Map<String, CardActivity> {
        val acc = cardAccounts.associateWith { CardActivity.ZERO }.toMutableMap()
        val byId = txns.associateBy { it.id }
        // Spends and refunds booked on the card itself.
        for (t in txns) {
            if (t.accountKey !in cardAccounts) continue
            val a = acc.getValue(t.accountKey)
            acc[t.accountKey] = when (kindOf(t, state)) {
                TxnKind.EXPENSE -> a.copy(spends = a.spends + t.amount)
                TxnKind.REFUND, TxnKind.REVERSAL -> a.copy(credits = a.credits + t.amount)
                // Reconciliation adjustments: a debit raises what is owed, a credit lowers it.
                TxnKind.ADJUSTMENT -> if (t.direction == Direction.DEBIT) a.copy(spends = a.spends + t.amount) else a.copy(credits = a.credits + t.amount)
                else -> a
            }
        }
        // Payment events.
        val paymentIds = txns.filter { isCardPayment(it, state, cardAccounts) }.map { it.id }.toSet()
        val seen = HashSet<Long>()
        for (id in paymentIds) {
            if (!seen.add(id)) continue
            val component = mutableListOf(id)
            var i = 0
            while (i < component.size) {
                state.linksOf(component[i]).filter { it.type == LinkType.CARD_PAYMENT }
                    .flatMap { listOf(it.fromId, it.toId) }
                    .filter { it in byId && seen.add(it) }
                    .forEach { component += it }
                i++
            }
            val rows = component.mapNotNull { byId[it] }
            val card = rows.firstOrNull { it.accountKey in cardAccounts }?.accountKey
                ?: rows.firstNotNullOfOrNull { state.metaById[it.id]?.counterAccount?.takeIf { c -> c in cardAccounts } }
                ?: continue
            val a = acc.getValue(card)
            acc[card] = a.copy(payments = a.payments + rows.maxOf { it.amount })
        }
        return acc
    }

    private fun isCardPayment(t: LedgerTxn, state: State, cardAccounts: Set<String>): Boolean {
        val meta = state.metaById[t.id]
        if (meta?.tag == KindTag.CARD_PAYMENT) return true
        // A credit on a card account classified as a transfer is a payment received.
        return t.accountKey in cardAccounts && kindOf(t, state) == TxnKind.TRANSFER && t.direction == Direction.CREDIT
    }
}
