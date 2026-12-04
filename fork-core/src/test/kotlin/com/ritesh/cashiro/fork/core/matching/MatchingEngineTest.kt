package com.ritesh.cashiro.fork.core.matching

import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import com.ritesh.cashiro.fork.core.ledger.LedgerTxn
import com.ritesh.cashiro.fork.core.ledger.LinkType
import com.ritesh.cashiro.fork.core.ledger.MatchSource
import com.ritesh.cashiro.fork.core.ledger.SpendPolicy
import com.ritesh.cashiro.fork.core.ledger.TxnLink
import com.ritesh.cashiro.fork.core.ledger.TxnMeta
import com.ritesh.cashiro.fork.core.ledger.TxnStatus
import com.ritesh.cashiro.fork.core.ledger.UpstreamType
import com.ritesh.cashiro.fork.core.matching.MatchingEngine.Outcome
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.math.BigDecimal
import java.time.LocalDateTime

class MatchingEngineTest {
    private val engine = MatchingEngine()
    private val t0 = LocalDateTime.of(2026, 11, 1, 10, 0)
    private var nextId = 1L

    private fun txn(amount: Int, type: String, last4: String = "1111", bank: String = "Bank 1", minutes: Long = 0,
                    ref: String? = null, merchant: String = "M", body: String? = "sms") = LedgerTxn(
        id = nextId++, hash = "h$nextId", amount = BigDecimal(amount), upstreamType = type, dateTime = t0.plusMinutes(minutes),
        bankName = bank, accountLast4 = last4, merchant = merchant, category = "C", reference = ref, isManual = body == null,
        smsBody = body,
    )

    private fun ctx(metas: List<TxnMeta> = emptyList(), links: List<TxnLink> = emptyList(), cards: Set<String> = emptySet(),
                    never: Set<MatchingEngine.NeverMatchKey> = emptySet()) =
        MatchingEngine.Context(SpendPolicy.State(metas, links), cards, never)

    private fun links(out: List<Outcome>) = out.filterIsInstance<Outcome.Link>()
    private fun reviews(out: List<Outcome>) = out.filterIsInstance<Outcome.Review>()

    @Test
    fun `single candidate in window links both legs as a transfer`() {
        val debit = txn(5000, UpstreamType.EXPENSE)
        val credit = txn(5000, UpstreamType.INCOME, last4 = "2222", bank = "Bank 2", minutes = 3)
        val out = engine.match(debit, listOf(debit, credit), ctx())
        val link = links(out).single()
        assertEquals(LinkType.TRANSFER, link.link.type)
        assertEquals(debit.id, link.link.fromId)
        assertEquals(credit.id, link.link.toId)
        assertTrue(link.metas.all { it.kind == TxnKind.TRANSFER })
    }

    @Test
    fun `outside window, same account or different amount do not match`() {
        val debit = txn(5000, UpstreamType.EXPENSE)
        val late = txn(5000, UpstreamType.INCOME, last4 = "2222", minutes = 45)
        val sameAcct = txn(5000, UpstreamType.INCOME, minutes = 2)
        val otherAmt = txn(4999, UpstreamType.INCOME, last4 = "3333", minutes = 2)
        assertTrue(engine.match(debit, listOf(late, sameAcct, otherAmt), ctx()).isEmpty())
    }

    @Test
    fun `NEFT legs match within 24 hours`() {
        val debit = txn(20000, UpstreamType.EXPENSE, body = "Rs 20000 debited via NEFT")
        val credit = txn(20000, UpstreamType.INCOME, last4 = "2222", minutes = 6 * 60, body = "NEFT credit Rs 20000")
        assertEquals(1, links(engine.match(credit, listOf(debit, credit), ctx())).size)
    }

    @Test
    fun `several candidates create a review item unless a reference picks one`() {
        val debit = txn(1000, UpstreamType.EXPENSE, ref = "612345678901")
        val c1 = txn(1000, UpstreamType.INCOME, last4 = "2222", minutes = 1)
        val c2 = txn(1000, UpstreamType.INCOME, last4 = "3333", minutes = 2)
        val review = reviews(engine.match(debit, listOf(c1, c2), ctx())).single()
        assertEquals("POSSIBLE_TRANSFER", review.type)
        assertEquals(setOf(c1.id, c2.id), review.candidates.toSet())

        val c3 = txn(1000, UpstreamType.INCOME, last4 = "4444", minutes = 2, ref = "612345678901")
        assertEquals(c3.id, links(engine.match(debit, listOf(c1, c2, c3), ctx())).single().link.toId)
    }

    @Test
    fun `never-match pairs and manual rows are left alone`() {
        val debit = txn(5000, UpstreamType.EXPENSE)
        val credit = txn(5000, UpstreamType.INCOME, last4 = "2222", minutes = 3)
        val never = setOf(MatchingEngine.NeverMatchKey.of(debit.hash, credit.hash, LinkType.TRANSFER))
        assertTrue(engine.match(debit, listOf(credit), ctx(never = never)).isEmpty())
        val manual = TxnMeta(credit.id, credit.hash, TxnKind.INCOME, source = MatchSource.MANUAL)
        assertTrue(engine.match(debit, listOf(credit), ctx(metas = listOf(manual))).isEmpty())
        assertTrue(engine.match(credit, listOf(debit), ctx(metas = listOf(manual))).isEmpty())
    }

    @Test
    fun `matching is idempotent once linked`() {
        val debit = txn(5000, UpstreamType.EXPENSE)
        val credit = txn(5000, UpstreamType.INCOME, last4 = "2222", minutes = 3)
        val first = links(engine.match(debit, listOf(credit), ctx())).single()
        val after = ctx(first.metas, listOf(first.link))
        assertTrue(engine.match(debit, listOf(credit), after).isEmpty())
        assertTrue(engine.match(credit, listOf(debit), after).isEmpty())
    }

    @Test
    fun `reversal links to the original by reference`() {
        val pay = txn(499, UpstreamType.EXPENSE, ref = "612345678901")
        val other = txn(499, UpstreamType.EXPENSE, minutes = 5)
        val back = txn(499, UpstreamType.INCOME, minutes = 60, ref = "612345678901")
        val out = engine.match(back, listOf(pay, other, back), ctx(listOf(TxnMeta(back.id, back.hash, TxnKind.REVERSAL))))
        val link = links(out).single()
        assertEquals(LinkType.REVERSAL, link.link.type)
        assertEquals(pay.id, link.link.fromId)
    }

    @Test
    fun `partial refund links to the purchase with a similar merchant`() {
        val order = txn(1000, UpstreamType.EXPENSE, merchant = "Amazon Seller Services")
        val unrelated = txn(1000, UpstreamType.EXPENSE, merchant = "Tea Stall")
        val refund = txn(300, UpstreamType.INCOME, minutes = 7 * 24 * 60, merchant = "AMAZON refund")
        val out = engine.match(refund, listOf(order, unrelated), ctx(listOf(TxnMeta(refund.id, refund.hash, TxnKind.REFUND))))
        val link = links(out).single()
        assertEquals(order.id, link.link.fromId)
        assertEquals(0, BigDecimal(300).compareTo(link.link.amount))
    }

    @Test
    fun `refunds stop once their total reaches the original`() {
        val order = txn(1000, UpstreamType.EXPENSE, merchant = "Amazon")
        val firstRefund = txn(800, UpstreamType.INCOME, minutes = 60, merchant = "Amazon")
        val second = txn(300, UpstreamType.INCOME, minutes = 120, merchant = "Amazon")
        val state = ctx(
            listOf(TxnMeta(firstRefund.id, firstRefund.hash, TxnKind.REFUND), TxnMeta(second.id, second.hash, TxnKind.REFUND)),
            listOf(TxnLink(order.id, firstRefund.id, LinkType.REFUND, BigDecimal(800), MatchSource.AUTO)),
        )
        assertTrue(links(engine.match(second, listOf(order, firstRefund), state)).isEmpty())
    }

    @Test
    fun `a payment marked reversal-pending is settled by the matching credit`() {
        val pay = txn(750, UpstreamType.EXPENSE)
        val credit = txn(750, UpstreamType.INCOME, minutes = 3 * 24 * 60)
        val pending = TxnMeta(pay.id, pay.hash, TxnKind.EXPENSE, source = MatchSource.MANUAL, status = TxnStatus.REVERSAL_PENDING)
        val link = links(engine.match(credit, listOf(pay, credit), ctx(listOf(pending)))).single()
        assertEquals(LinkType.REVERSAL, link.link.type)
        assertTrue(link.metas.any { it.txnId == credit.id && it.kind == TxnKind.REVERSAL })
        assertTrue(link.metas.any { it.txnId == pay.id && it.status == TxnStatus.NONE })
    }

    @Test
    fun `card bill payment pairs bank debit with card-side credit within 72h`() {
        val card = "HDFC Card|4321"
        val bank = txn(5000, UpstreamType.EXPENSE)
        val cardCredit = txn(5000, UpstreamType.INCOME, bank = "HDFC Card", last4 = "4321", minutes = 40 * 60)
        val metas = listOf(
            TxnMeta(bank.id, bank.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
            TxnMeta(cardCredit.id, cardCredit.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
        )
        val link = links(engine.match(cardCredit, listOf(bank, cardCredit), ctx(metas, cards = setOf(card)))).single()
        assertEquals(LinkType.CARD_PAYMENT, link.link.type)
        assertEquals(bank.id, link.link.fromId)
        assertEquals(cardCredit.id, link.link.toId)
    }

    @Test
    fun `bank-side card payment without card SMS asks to confirm the card`() {
        val bank = txn(5000, UpstreamType.EXPENSE)
        val out = engine.match(bank, listOf(bank), ctx(listOf(TxnMeta(bank.id, bank.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT))))
        assertEquals("CONFIRM_CARD_PAYMENT", reviews(out).single().type)
    }

    @Test
    fun `card accounts are not used for self-transfer matching`() {
        val debit = txn(1000, UpstreamType.EXPENSE)
        val cardCredit = txn(1000, UpstreamType.INCOME, bank = "HDFC Card", last4 = "4321", minutes = 1)
        assertTrue(engine.match(debit, listOf(cardCredit), ctx(cards = setOf("HDFC Card|4321"))).isEmpty())
    }

    @Test
    fun `a card spend of the same amount is never taken for the bill payment`() {
        val card = "Axis Card|4321"
        val swipe = txn(1500, UpstreamType.CREDIT, bank = "Axis Card", last4 = "4321", minutes = -71 * 60)
        val bank = txn(1500, UpstreamType.EXPENSE)
        val metas = listOf(TxnMeta(bank.id, bank.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT))
        val out = engine.match(bank, listOf(swipe, bank), ctx(metas, cards = setOf(card)))
        assertTrue(links(out).isEmpty(), "card spend must not be linked as a payment: $out")
    }

    /** Replays rows in [order], applying each outcome like the app does, and returns the final state. */
    private fun replay(order: List<LedgerTxn>, initial: List<TxnMeta>, cards: Set<String>): SpendPolicy.State {
        val metas = initial.associateBy { it.txnId }.toMutableMap()
        val linksAcc = mutableListOf<TxnLink>()
        val seen = mutableListOf<LedgerTxn>()
        for (t in order) {
            seen += t
            val c = ctx(metas.values.toList(), linksAcc.toList(), cards)
            for (o in engine.match(t, seen, c)) if (o is Outcome.Link) {
                linksAcc += o.link
                o.metas.forEach { m -> if (metas[m.txnId]?.source != MatchSource.MANUAL) metas[m.txnId] = m }
            }
        }
        return SpendPolicy.State(metas.values, linksAcc)
    }

    @Test
    fun `card payment result does not depend on SMS arrival order`() {
        val cardKey = "Axis Card|4321"
        val swipe = txn(1500, UpstreamType.CREDIT, bank = "Axis Card", last4 = "4321", minutes = -71 * 60)
        val bank = txn(1500, UpstreamType.EXPENSE)
        val cred = txn(1500, UpstreamType.TRANSFER, bank = "CRED", last4 = "", minutes = 1)
        val initial = listOf(
            TxnMeta(bank.id, bank.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT),
            TxnMeta(cred.id, cred.hash, TxnKind.TRANSFER, KindTag.CARD_PAYMENT, counterAccount = cardKey),
        )
        val rows = listOf(swipe, bank, cred)
        val policy = SpendPolicy()
        fun perms(l: List<LedgerTxn>): List<List<LedgerTxn>> = if (l.size <= 1) listOf(l) else l.flatMap { x -> perms(l - x).map { listOf(x) + it } }
        for (order in perms(rows)) {
            val state = replay(order, initial, setOf(cardKey))
            assertTrue(state.linksOf(swipe.id).isEmpty(), "swipe linked for order ${order.map { it.id }}")
            assertEquals(0, BigDecimal(1500).compareTo(policy.totals(rows, state).spend), "order ${order.map { it.id }}")
            assertEquals(0, BigDecimal.ZERO.compareTo(policy.cardOwed(rows, state, setOf(cardKey)).getValue(cardKey)), "order ${order.map { it.id }}")
        }
    }

    @Test
    fun `self-transfer result does not depend on SMS arrival order`() {
        val debit = txn(5000, UpstreamType.EXPENSE)
        val credit = txn(5000, UpstreamType.INCOME, last4 = "2222", bank = "Bank 2", minutes = 3)
        val noise = txn(5000, UpstreamType.EXPENSE, last4 = "3333", minutes = 600)
        fun perms(l: List<LedgerTxn>): List<List<LedgerTxn>> = if (l.size <= 1) listOf(l) else l.flatMap { x -> perms(l - x).map { listOf(x) + it } }
        for (order in perms(listOf(debit, credit, noise))) {
            val state = replay(order, emptyList(), emptySet())
            val transfer = state.linksOf(debit.id).singleOrNull { it.type == LinkType.TRANSFER }
            assertEquals(credit.id, transfer?.toId, "order ${order.map { it.id }}")
            assertTrue(state.linksOf(noise.id).isEmpty(), "order ${order.map { it.id }}")
        }
    }
}
