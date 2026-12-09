package com.ritesh.cashiro.fork.core.ledger

import com.ritesh.cashiro.fork.core.KindHint
import com.ritesh.cashiro.fork.core.KindTag
import com.ritesh.cashiro.fork.core.TxnKind
import java.math.BigDecimal
import java.time.LocalDateTime

/** Upstream `TransactionType` names, mirrored as strings so fork-core needs no app types. */
object UpstreamType {
    const val INCOME = "INCOME"
    const val EXPENSE = "EXPENSE"
    const val CREDIT = "CREDIT" // credit-card spend
    const val TRANSFER = "TRANSFER"
    const val INVESTMENT = "INVESTMENT"
    const val BALANCE_UPDATE = "BALANCE_UPDATE"
    const val LENT = "LENT"
    const val BORROWED = "BORROWED"
}

enum class Direction { DEBIT, CREDIT }

/** Minimal view of an upstream transaction row that fork logic needs. */
data class LedgerTxn(
    val id: Long,
    val hash: String,
    val amount: BigDecimal,
    val upstreamType: String,
    val dateTime: LocalDateTime,
    val bankName: String?,
    val accountLast4: String?,
    val merchant: String,
    val category: String,
    val reference: String?,
    val isManual: Boolean,
    val fromAccount: String? = null,
    val toAccount: String? = null,
    val smsBody: String? = null,
) {
    val accountKey: String get() = accountKey(bankName, accountLast4)
    /** False for rows that name no account (registrar SMS, some "Your A/c has been debited" alerts). */
    val hasAccount: Boolean get() = !accountLast4.isNullOrBlank()

    /** Money direction for the account the row is booked on. */
    val direction: Direction
        get() = when (upstreamType) {
            UpstreamType.INCOME, UpstreamType.BORROWED -> Direction.CREDIT
            else -> Direction.DEBIT
        }

    companion object {
        fun accountKey(bankName: String?, last4: String?) = "${bankName.orEmpty().trim()}|${last4.orEmpty().trim()}"
    }
}

enum class MatchSource { AUTO, MANUAL }

/** Fork state for one transaction. Stored only when it differs from the derived default. */
data class TxnMeta(
    val txnId: Long,
    val hash: String,
    val kind: TxnKind,
    val tag: KindTag? = null,
    val source: MatchSource = MatchSource.AUTO,
    val status: TxnStatus = TxnStatus.NONE,
    /** Amount a pending reversal/refund is expected to return (partial allowed). */
    val pendingAmount: BigDecimal? = null,
    val statusSince: LocalDateTime? = null,
    /** Other account of a one-sided transfer / card payment (account key), when known. */
    val counterAccount: String? = null,
)

enum class TxnStatus {
    NONE, REVERSAL_PENDING, REFUND_PENDING,
    /** An expense shared with others: [TxnMeta.pendingAmount] is what they still owe you. */
    SPLIT_PENDING,
}

enum class LinkType {
    TRANSFER, REFUND, REVERSAL, CARD_PAYMENT, IPO,
    /** Someone paying you back for (part of) a shared expense: lowers that expense like a refund. */
    REIMBURSEMENT,
}

/** A pair of related transactions. [fromId] is the original / debit leg, [toId] the follow-up / credit leg. */
data class TxnLink(
    val fromId: Long,
    val toId: Long,
    val type: LinkType,
    val amount: BigDecimal,
    val source: MatchSource,
    val confidence: Int = 100,
    val reason: String = "",
)

/** Kind a row has when the fork stored nothing for it. */
fun derivedKind(upstreamType: String, hint: String? = null): TxnKind? =
    KindHint.decode(hint)?.kind ?: when (upstreamType) {
        UpstreamType.INCOME -> TxnKind.INCOME
        UpstreamType.EXPENSE, UpstreamType.CREDIT -> TxnKind.EXPENSE
        UpstreamType.TRANSFER -> TxnKind.TRANSFER
        UpstreamType.INVESTMENT -> TxnKind.INVESTMENT
        UpstreamType.BALANCE_UPDATE -> TxnKind.ADJUSTMENT
        else -> null // LENT / BORROWED keep upstream behaviour
    }
