package com.ritesh.cashiro.fork.core.matching

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.Direction
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.MatchSource
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.core.ledger.TxnLink
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.ledger.TxnStatus
import com.ritesh.cashiro.fork.core.ledger.derivedKind
import java.math.BigDecimal
import java.time.Duration
import java.time.LocalDateTime

/**
 * Pure matching engine: given one transaction and the rows around it, proposes links and kind changes.
 * It never applies anything itself; the app persists [Outcome]s idempotently.
 *
 * Invariants:
 *  - rows with a MANUAL meta are never re-classified, and are only linked by the user;
 *  - a pair recorded in `neverMatch` is never proposed again;
 *  - exactly one confident candidate → link; several → a review item (never a guess).
 */
class MatchingEngine(private val config: Config = Config()) {

    data class Config(
        val transferWindow: Duration = Duration.ofMinutes(30),
        /** Lookback for slow rails (NEFT batches, card credits). */
        val slowTransferWindow: Duration = Duration.ofHours(24),
        val cardPaymentWindow: Duration = Duration.ofHours(72),
        val reversalWindow: Duration = Duration.ofDays(3),
        val refundWindow: Duration = Duration.ofDays(60),
    )

    data class Context(
        val state: SpendPolicy.State,
        /** Accounts that are credit cards (account keys). */
        val cardAccounts: Set<String>,
        /** Unordered pairs of hashes the user unlinked, with the link type. */
        val neverMatch: Set<NeverMatchKey>,
        /** Lower-cased own names / UPI ids / bank names that mark a self-transfer in SMS text. */
        val ownIdentifiers: Set<String> = emptySet(),
    )

    data class NeverMatchKey(val a: String, val b: String, val type: LinkType) {
        companion object {
            fun of(h1: String, h2: String, type: LinkType) = if (h1 <= h2) NeverMatchKey(h1, h2, type) else NeverMatchKey(h2, h1, type)
        }
    }

    sealed class Outcome {
        data class Link(val link: TxnLink, val metas: List<TxnMeta>) : Outcome()
        data class Review(val type: String, val txnId: Long, val candidates: List<Long>, val message: String) : Outcome() {
            val dedupeKey get() = "$type:$txnId"
        }
    }

    /** Proposals for [txn], considering [nearby] rows (any order; the engine filters by time itself). */
    fun match(txn: LedgerTxn, nearby: List<LedgerTxn>, ctx: Context): List<Outcome> {
        val meta = ctx.state.metaById[txn.id]
        if (meta?.source == MatchSource.MANUAL) return emptyList()
        val kind = meta?.kind ?: derivedKind(txn.upstreamType) ?: return emptyList()
        val others = nearby.filter { it.id != txn.id }
        return when {
            meta?.tag == KindTag.CARD_PAYMENT -> cardPayment(txn, others, ctx)
            kind == TxnKind.REVERSAL -> reversal(txn, others, ctx)
            kind == TxnKind.REFUND -> refund(txn, others, ctx)
            kind == TxnKind.EXPENSE || kind == TxnKind.INCOME -> transfer(txn, kind, others, ctx) +
                pendingCredit(txn, kind, others, ctx)
            else -> emptyList()
        }
    }

    // ---------- self-transfers ----------

    private fun transfer(txn: LedgerTxn, kind: TxnKind, others: List<LedgerTxn>, ctx: Context): List<Outcome> {
        if (txn.accountKey in ctx.cardAccounts || isLinked(txn, LinkType.TRANSFER, ctx)) return emptyList()
        val window = if (isSlowRail(txn)) config.slowTransferWindow else config.transferWindow
        val candidates = others.filter { o ->
            o.amount.compareTo(txn.amount) == 0 &&
                o.direction != txn.direction &&
                o.accountKey != txn.accountKey &&
                o.accountKey !in ctx.cardAccounts &&
                o.accountKey.isNotBlank() && txn.accountKey.isNotBlank() &&
                within(o.dateTime, txn.dateTime, if (isSlowRail(o)) config.slowTransferWindow else window) &&
                plainKind(o, ctx) in setOf(TxnKind.EXPENSE, TxnKind.INCOME) &&
                ctx.state.metaById[o.id]?.source != MatchSource.MANUAL &&
                !isLinked(o, LinkType.TRANSFER, ctx) &&
                !never(txn, o, LinkType.TRANSFER, ctx)
        }
        if (candidates.isEmpty()) return emptyList()
        val pick = pickOne(txn, candidates, ctx) ?: return listOf(
            Outcome.Review(
                "POSSIBLE_TRANSFER", txn.id, candidates.map { it.id },
                "${candidates.size} possible transfer legs for ₹${txn.amount.toPlainString()}",
            )
        )
        val (debit, credit) = if (txn.direction == Direction.DEBIT) txn to pick else pick to txn
        val reason = if (sameRef(debit, credit)) "same reference" else "same amount within window"
        return listOf(
            Outcome.Link(
                TxnLink(debit.id, credit.id, LinkType.TRANSFER, txn.amount, MatchSource.AUTO, confidence(debit, credit, ctx), reason),
                listOf(meta(debit, TxnKind.TRANSFER, ctx), meta(credit, TxnKind.TRANSFER, ctx)),
            )
        )
    }

    /** Several candidates: a single one sharing the reference (or naming own accounts) wins; else ambiguous. */
    private fun pickOne(txn: LedgerTxn, candidates: List<LedgerTxn>, ctx: Context): LedgerTxn? {
        if (candidates.size == 1) return candidates.single()
        candidates.filter { sameRef(txn, it) }.singleOrNull()?.let { return it }
        candidates.filter { mentionsOwn(txn, it, ctx) }.singleOrNull()?.let { return it }
        return null
    }

    private fun confidence(a: LedgerTxn, b: LedgerTxn, ctx: Context): Int = when {
        sameRef(a, b) -> 100
        mentionsOwn(a, b, ctx) -> 90
        else -> 75
    }

    // ---------- reversals ----------

    private fun reversal(txn: LedgerTxn, others: List<LedgerTxn>, ctx: Context): List<Outcome> {
        if (isLinked(txn, LinkType.REVERSAL, ctx)) return emptyList()
        val originals = others.filter { o ->
            o.direction == Direction.DEBIT &&
                o.dateTime <= txn.dateTime &&
                Duration.between(o.dateTime, txn.dateTime) <= config.reversalWindow &&
                o.amount >= txn.amount &&
                plainKind(o, ctx).let { it == TxnKind.EXPENSE || it == TxnKind.INVESTMENT } &&
                remaining(o, LinkType.REVERSAL, ctx) >= txn.amount &&
                !never(txn, o, LinkType.REVERSAL, ctx)
        }
        val byRef = originals.filter { sameRef(it, txn) }
        val pending = originals.filter { ctx.state.metaById[it.id]?.status == TxnStatus.REVERSAL_PENDING }
        val exact = originals.filter { it.accountKey == txn.accountKey && it.amount.compareTo(txn.amount) == 0 }
        val pick = byRef.singleOrNull() ?: pending.singleOrNull() ?: exact.singleOrNull()
        return when {
            pick != null -> listOf(link(pick, txn, LinkType.REVERSAL, txn.amount, "reversal", ctx, TxnKind.REVERSAL))
            originals.isNotEmpty() -> listOf(Outcome.Review("LINK_REVERSAL", txn.id, originals.map { it.id }, "Which payment was reversed?"))
            else -> emptyList()
        }
    }

    // ---------- refunds ----------

    private fun refund(txn: LedgerTxn, others: List<LedgerTxn>, ctx: Context): List<Outcome> {
        if (isLinked(txn, LinkType.REFUND, ctx)) return emptyList()
        val originals = others.filter { o ->
            o.direction == Direction.DEBIT &&
                o.accountKey == txn.accountKey &&
                o.dateTime <= txn.dateTime &&
                Duration.between(o.dateTime, txn.dateTime) <= config.refundWindow &&
                plainKind(o, ctx) == TxnKind.EXPENSE &&
                remaining(o, LinkType.REFUND, ctx) >= txn.amount &&
                !never(txn, o, LinkType.REFUND, ctx)
        }
        val pending = originals.filter { ctx.state.metaById[it.id]?.status == TxnStatus.REFUND_PENDING }
        val byRef = originals.filter { sameRef(it, txn) }
        val similar = originals.filter { merchantSimilar(it.merchant, txn.merchant) || merchantSimilar(it.merchant, txn.smsBody.orEmpty()) }
        val pick = pending.singleOrNull() ?: byRef.singleOrNull() ?: similar.singleOrNull()
        return when {
            pick != null -> listOf(link(pick, txn, LinkType.REFUND, txn.amount, "refund", ctx, TxnKind.REFUND))
            originals.isNotEmpty() -> listOf(Outcome.Review("LINK_REFUND", txn.id, (similar.ifEmpty { originals }).map { it.id }.take(10), "Which purchase was refunded?"))
            else -> emptyList()
        }
    }

    // ---------- reversal/refund arriving for a payment marked pending ----------

    /** A plain credit that settles a payment the user marked "reversal/refund pending". */
    private fun pendingCredit(txn: LedgerTxn, kind: TxnKind, others: List<LedgerTxn>, ctx: Context): List<Outcome> {
        if (kind != TxnKind.INCOME || isLinked(txn, LinkType.TRANSFER, ctx)) return emptyList()
        val pending = others.filter { o ->
            val m = ctx.state.metaById[o.id] ?: return@filter false
            (m.status == TxnStatus.REVERSAL_PENDING || m.status == TxnStatus.REFUND_PENDING) &&
                o.accountKey == txn.accountKey && o.dateTime <= txn.dateTime &&
                (m.pendingAmount ?: o.amount).compareTo(txn.amount) == 0 &&
                !never(txn, o, if (m.status == TxnStatus.REVERSAL_PENDING) LinkType.REVERSAL else LinkType.REFUND, ctx)
        }
        val o = pending.singleOrNull() ?: return emptyList()
        val type = if (ctx.state.metaById.getValue(o.id).status == TxnStatus.REVERSAL_PENDING) LinkType.REVERSAL else LinkType.REFUND
        val newKind = if (type == LinkType.REVERSAL) TxnKind.REVERSAL else TxnKind.REFUND
        return listOf(link(o, txn, type, txn.amount, "settles pending ${type.name.lowercase()}", ctx, newKind))
    }

    // ---------- credit-card bill payments ----------

    private fun cardPayment(txn: LedgerTxn, others: List<LedgerTxn>, ctx: Context): List<Outcome> {
        if (isLinked(txn, LinkType.CARD_PAYMENT, ctx)) return emptyList()
        val namesCard = bankDebitNamingCard(txn, ctx)
        val isCardSide = cardEvidence(txn, ctx) && !namesCard
        val candidates = others.filter { o ->
            o.amount.compareTo(txn.amount) == 0 &&
                within(o.dateTime, txn.dateTime, config.cardPaymentWindow) &&
                !isLinked(o, LinkType.CARD_PAYMENT, ctx) &&
                !never(txn, o, LinkType.CARD_PAYMENT, ctx) &&
                if (isCardSide) (!cardEvidence(o, ctx) || bankDebitNamingCard(o, ctx)) && o.direction == Direction.DEBIT &&
                    ctx.state.metaById[o.id]?.tag == KindTag.CARD_PAYMENT && sameCard(o, txn, ctx)
                // Card side = a payment received on the card (credit) or a confirmation naming the card; never a card spend.
                else cardEvidence(o, ctx) && !bankDebitNamingCard(o, ctx) &&
                    (o.direction == Direction.CREDIT || ctx.state.metaById[o.id]?.counterAccount != null) && sameCard(txn, o, ctx)
        }
        val pick = candidates.filter { ctx.state.metaById[it.id]?.tag == KindTag.CARD_PAYMENT }.singleOrNull()
            ?: candidates.singleOrNull()
        return when {
            pick != null -> {
                val (bank, card) = if (isCardSide) pick to txn else txn to pick
                listOf(Outcome.Link(
                    TxnLink(bank.id, card.id, LinkType.CARD_PAYMENT, txn.amount, MatchSource.AUTO, 90, "card bill payment"),
                    listOf(meta(bank, TxnKind.TRANSFER, ctx, KindTag.CARD_PAYMENT), meta(card, TxnKind.TRANSFER, ctx, KindTag.CARD_PAYMENT)),
                ))
            }
            candidates.size > 1 -> listOf(Outcome.Review("CONFIRM_CARD_PAYMENT", txn.id, candidates.map { it.id }, "Which card payment is this?"))
            // Bank debit naming a card / CRED with no card-side SMS yet: stays a TRANSFER; ask the user to confirm the card.
            !isCardSide && !namesCard -> listOf(Outcome.Review("CONFIRM_CARD_PAYMENT", txn.id, emptyList(), "Confirm which card this ₹${txn.amount.toPlainString()} payment was for"))
            else -> emptyList()
        }
    }

    /**
     * Card-side evidence of a bill payment: a row on the card account, or a confirmation that names the card
     * (e.g. CRED's "credited towards your X Credit Card", recorded as `counterAccount`).
     */
    /** A debit on a bank account whose card is already known (e.g. "CreditCard Payment XX 1234" → counterAccount). */
    private fun bankDebitNamingCard(t: LedgerTxn, ctx: Context): Boolean =
        t.direction == Direction.DEBIT && t.accountKey !in ctx.cardAccounts && !t.accountLast4.isNullOrBlank() &&
            ctx.state.metaById[t.id]?.let { it.tag == KindTag.CARD_PAYMENT && it.counterAccount != null } == true

    /** The bank side's named card (if any) must be the card-side row's account. */
    private fun sameCard(bankSide: LedgerTxn, cardSide: LedgerTxn, ctx: Context): Boolean {
        val named = ctx.state.metaById[bankSide.id]?.counterAccount ?: return true
        return cardSide.accountKey !in ctx.cardAccounts || cardSide.accountKey == named
    }

    private fun cardEvidence(t: LedgerTxn, ctx: Context): Boolean =
        t.accountKey in ctx.cardAccounts || ctx.state.metaById[t.id]?.counterAccount != null

    // ---------- helpers ----------

    private fun link(original: LedgerTxn, follow: LedgerTxn, type: LinkType, amount: BigDecimal, reason: String, ctx: Context, followKind: TxnKind): Outcome.Link {
        val originalMeta = ctx.state.metaById[original.id]
        val metas = buildList {
            add(meta(follow, followKind, ctx))
            // A settled pending status goes back to NONE; the original keeps its kind (EXPENSE).
            if (originalMeta != null && originalMeta.status != TxnStatus.NONE) add(originalMeta.copy(status = TxnStatus.NONE, pendingAmount = null))
            else if (originalMeta == null) add(TxnMeta(original.id, original.hash, plainKind(original, ctx) ?: TxnKind.EXPENSE))
        }
        return Outcome.Link(TxnLink(original.id, follow.id, type, amount, MatchSource.AUTO, 90, reason), metas)
    }

    private fun meta(t: LedgerTxn, kind: TxnKind, ctx: Context, tag: KindTag? = null): TxnMeta {
        val existing = ctx.state.metaById[t.id]
        return (existing ?: TxnMeta(t.id, t.hash, kind)).copy(kind = kind, tag = tag ?: existing?.tag, source = MatchSource.AUTO)
    }

    private fun plainKind(t: LedgerTxn, ctx: Context): TxnKind? = ctx.state.metaById[t.id]?.kind ?: derivedKind(t.upstreamType)

    private fun isLinked(t: LedgerTxn, type: LinkType, ctx: Context) = ctx.state.linksOf(t.id).any { it.type == type }

    /** Original amount minus what is already linked to it as refund/reversal. */
    private fun remaining(original: LedgerTxn, type: LinkType, ctx: Context): BigDecimal =
        original.amount - ctx.state.linksFrom[original.id].orEmpty().filter { it.type == type }.fold(BigDecimal.ZERO) { a, l -> a + l.amount }

    private fun never(a: LedgerTxn, b: LedgerTxn, type: LinkType, ctx: Context) =
        NeverMatchKey.of(a.hash, b.hash, type) in ctx.neverMatch

    private fun within(a: LocalDateTime, b: LocalDateTime, window: Duration) = Duration.between(a, b).abs() <= window

    private fun sameRef(a: LedgerTxn, b: LedgerTxn): Boolean {
        val ra = a.reference?.filter(Char::isDigit).orEmpty()
        val rb = b.reference?.filter(Char::isDigit).orEmpty()
        return ra.length >= 8 && ra == rb
    }

    private fun isSlowRail(t: LedgerTxn) = t.smsBody?.lowercase()?.let { "neft" in it || "rtgs" in it } == true

    private fun mentionsOwn(a: LedgerTxn, b: LedgerTxn, ctx: Context): Boolean {
        val text = (a.smsBody.orEmpty() + " " + b.smsBody.orEmpty()).lowercase()
        val names = ctx.ownIdentifiers + listOfNotNull(a.bankName, b.bankName).map { it.lowercase() }
        return names.any { it.length >= 3 && text.contains(it) } ||
            listOfNotNull(a.accountLast4, b.accountLast4).any { last4 -> (if (a.accountLast4 == last4) b else a).smsBody.orEmpty().contains(last4) }
    }

    companion object {
        private val STOP = setOf("upi", "pvt", "ltd", "private", "limited", "india", "the", "payment", "payments", "refund", "online", "services")

        /** Loose merchant comparison: a shared meaningful token (≥4 letters) after normalisation. */
        fun merchantSimilar(a: String, b: String): Boolean {
            fun tokens(s: String) = s.lowercase().split(Regex("[^a-z0-9]+")).filter { it.length >= 4 && it !in STOP }.toSet()
            val ta = tokens(a)
            return ta.isNotEmpty() && ta.intersect(tokens(b)).isNotEmpty()
        }
    }
}
